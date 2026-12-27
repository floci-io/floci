package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplify.AmplifyDomainService;
import io.floci.aws.services.amplify.AmplifyService;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplify.model.Webhook;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Provisions {@code AWS::Amplify::App}, {@code Branch}, {@code Domain} and {@code Webhook}, whose {@code Ref} is the
 * ARN of each.
 *
 * <p>It follows the resource handlers AWS published for the first three
 * (github.com/aws-cloudformation/aws-cloudformation-resource-providers-amplify). An update sends the properties the
 * template has and leaves the others alone, so one that the template drops keeps its value; the tags alone are driven
 * to the template's set. An update of an {@code AppId}, a {@code BranchName} or a {@code DomainName} makes a new
 * entity, and the dispatcher records the displaced one.
 *
 * <p>An update of a domain does not wait until the domain is {@code AVAILABLE}, as AWS's handler does.
 */
@ApplicationScoped
public class AmplifyCfnProvisioner implements CfnResourceProvisioner {

    private static final String APP = "AWS::Amplify::App";
    private static final String BRANCH = "AWS::Amplify::Branch";
    private static final String DOMAIN = "AWS::Amplify::Domain";
    private static final String WEBHOOK = "AWS::Amplify::Webhook";

    /** The registry schemas' {@code readOnlyProperties}. */
    private static final Map<String, List<String>> READ_ONLY = Map.of(
            APP, List.of("AppId", "AppName", "Arn", "DefaultDomain"),
            BRANCH, List.of("Arn"),
            DOMAIN, List.of("Arn", "DomainStatus", "StatusReason", "CertificateRecord", "Certificate", "UpdateStatus"),
            WEBHOOK, List.of("Arn", "WebhookId", "WebhookUrl"));

    private static final String SNAPSHOT = CfnRollback.AMPLIFY_UPDATE_SNAPSHOT_ATTR;
    private static final String NOT_FOUND = "NotFoundException";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ApiShapeConverter.Rules API_SHAPE = new ApiShapeConverter.Rules(
            Map.of("IAMServiceRole", "iamServiceRoleArn", "CertificateType", "type"), Set.of(), Set.of(), true);

    private final AmplifyService amplify;
    private final AmplifyDomainService domains;
    private final EmulatorConfig config;

    @Inject
    public AmplifyCfnProvisioner(AmplifyService amplify, AmplifyDomainService domains, EmulatorConfig config) {
        this.amplify = amplify;
        this.domains = domains;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(APP, BRANCH, DOMAIN, WEBHOOK);
    }

    @Override
    public boolean serviceDisabled() {
        return !config.services().amplify().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.amplify.enabled";
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(DOMAIN, Set.of("Certificate"));
    }

    /** Creates the entity, or updates the one the resource has, and leaves its ARN as the physical id. */
    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String type = r.getResourceType();
        CfnExceptions.refuseReadOnly(props, READ_ONLY.get(type));
        ObjectNode body = request(type, props, ctx);
        Map<String, String> tags = named(body, "tags", "key");
        body.remove("tags");
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement()) {
            updateInPlace(r, ctx, body, tags);
            return;
        }
        if (!tags.isEmpty() && !WEBHOOK.equals(type)) {
            body.set("tags", MAPPER.valueToTree(tags));
        }
        // AWS names no ARN here, as there is none yet.
        String arn = found(type, null, () -> create(type, body, ctx.region()));
        r.setPhysicalId(arn);
        CfnRollback.guarded(r, ctx, true, () -> delete(type, arn, ctx.region()), () -> { }, () -> {
            if (WEBHOOK.equals(type) && !tags.isEmpty()) {
                amplify.tagResource(ctx.region(), arn, tags);
            }
            describe(r);
        });
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, ObjectNode body, Map<String, String> tags) {
        String type = r.getResourceType();
        String arn = ctx.priorPhysicalId();
        Named prior = Named.of(arn);
        JsonNode before = MAPPER.valueToTree(found(type, arn, () -> stored(type, prior)));
        r.setPhysicalId(arn);
        r.getAttributes().put(SNAPSHOT, before.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> found(type, arn, () -> {
            update(type, prior, body);
            if (!DOMAIN.equals(type)) {
                CfnRollback.reconcileTags(amplify.listTags(prior.region(), arn).keySet(), tags,
                        dropped -> amplify.untagResource(prior.region(), arn, dropped),
                        kept -> amplify.tagResource(prior.region(), arn, kept));
            }
            describe(r);
            return arn;
        }));
    }

    // -------------------------------------------------------------- requests

    private String create(String type, ObjectNode body, String region) {
        String appId = JsonNodes.asText(body.path("appId"), null);
        body.remove("appId");
        return switch (type) {
            case APP -> amplify.createApp(body, region).getAppArn();
            case BRANCH -> amplify.createBranch(appId, body, region).getBranchArn();
            case DOMAIN -> {
                String name = JsonNodes.asText(body.path("domainName"));
                if (domains.find(appId, name, region).isPresent()) {
                    throw CfnExceptions.alreadyExists(DOMAIN, name);
                }
                yield JsonNodes.asText(domains.create(appId, body, region).path("domainAssociationArn"));
            }
            case WEBHOOK -> amplify.createWebhook(appId, body, region).getWebhookArn();
            default -> throw unsupported(type);
        };
    }

    private void update(String type, Named named, ObjectNode body) {
        body.remove(List.of("appId", "domainName"));
        switch (type) {
            case APP -> amplify.updateApp(named.appId(), body, named.region());
            case BRANCH -> amplify.updateBranch(named.appId(), named.name(), body, named.region());
            case DOMAIN -> domains.update(named.appId(), named.name(), body, named.region());
            case WEBHOOK -> amplify.updateWebhook(named.name(), body, named.region());
            default -> throw unsupported(type);
        }
    }

    /** The properties of the template as the members of the API's request, but for the tags, still a list. */
    private static ObjectNode request(String type, JsonNode props, ProvisionContext ctx) {
        ObjectNode body = (ObjectNode) ApiShapeConverter.convert(
                CfnPropertyTypes.readValidated(type, props, ctx.engine()), API_SHAPE);
        flatten(body, APP.equals(type));
        return body;
    }

    /** Turns the lists and nested settings of the resource schema into the members of the API. */
    private static void flatten(ObjectNode body, boolean app) {
        flattenSettings(body, app);
        if (body.get("autoBranchCreationConfig") instanceof ObjectNode config) {
            flattenSettings(config, app);
            move(config, "enableAutoBranchCreation", body);
            move(config, "autoBranchCreationPatterns", body);
        }
    }

    private static void flattenSettings(ObjectNode body, boolean app) {
        if (body.has("environmentVariables")) {
            body.set("environmentVariables", MAPPER.valueToTree(named(body, "environmentVariables", "name")));
        }
        JsonNode auth = body.remove("basicAuthConfig");
        if (auth == null) {
            return;
        }
        boolean enabled = auth.path("enableBasicAuth").booleanValue(false);
        if (auth.has("enableBasicAuth")) {
            body.put("enableBasicAuth", enabled);
        }
        String username = JsonNodes.asText(auth.path("username"), "");
        String password = JsonNodes.asText(auth.path("password"), "");
        if (app && !enabled) {
            return;
        }
        if (app && (username.isEmpty() || password.isEmpty())) {
            throw new AwsException("InvalidRequest", "Username or Password cannot be empty", 400);
        }
        body.put("basicAuthCredentials", Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8)));
    }

    private static void move(ObjectNode from, String member, ObjectNode to) {
        JsonNode value = from.remove(member);
        if (value != null) {
            to.set(member, value);
        }
    }

    /** The list {@code member} of names and values as a map, empty when there is none. */
    private static Map<String, String> named(ObjectNode body, String member, String name) {
        Map<String, String> values = new HashMap<>();
        for (JsonNode entry : body.path(member)) {
            values.put(JsonNodes.asText(entry.path(name)), JsonNodes.asText(entry.path("value")));
        }
        return values;
    }

    /** What {@code call} answers, with Amplify's "not found" told as AWS's handlers tell it. */
    private static <T> T found(String type, String arn, Supplier<T> call) {
        try {
            return call.get();
        } catch (AwsException e) {
            throw NOT_FOUND.equals(e.getErrorCode()) ? CfnExceptions.notFound(type, arn) : e;
        }
    }

    // --------------------------------------------------------------- answers

    /** Writes the attributes of the entity the resource has. */
    private void describe(StackResource r) {
        Named named = Named.of(r.getPhysicalId());
        r.getAttributes().put("Arn", named.arn());
        switch (r.getResourceType()) {
            case APP -> describeApp(r, named);
            case BRANCH -> {
                // Its ARN is all it has.
            }
            case DOMAIN -> describeDomain(r, named);
            case WEBHOOK -> describeWebhook(r, named);
            default -> throw unsupported(r.getResourceType());
        }
    }

    private void describeApp(StackResource r, Named named) {
        App app = amplify.getApp(named.appId(), named.region());
        r.getAttributes().put("AppId", app.getAppId());
        r.getAttributes().put("AppName", app.getName());
        r.getAttributes().put("DefaultDomain", app.getDefaultDomain());
    }

    private void describeWebhook(StackResource r, Named named) {
        Webhook webhook = amplify.getWebhook(named.name(), named.region());
        r.getAttributes().put("WebhookId", webhook.getWebhookId());
        r.getAttributes().put("WebhookUrl", webhook.getWebhookUrl());
    }

    private void describeDomain(StackResource r, Named named) {
        ObjectNode domain = domains.get(named.appId(), named.name(), named.region());
        ObjectNode certificate = MAPPER.createObjectNode();
        certificate.set("CertificateType", domain.at("/certificate/type"));
        r.getAttributes().put("DomainStatus", JsonNodes.asText(domain.path("domainStatus")));
        r.getAttributes().put("StatusReason", JsonNodes.asText(domain.path("statusReason"), "No reason found"));
        r.getAttributes().remove("CertificateRecord");
        r.getAttributes().remove("UpdateStatus");
        JsonNode record = domain.path("certificateVerificationDNSRecord");
        if (record.isString()) {
            r.getAttributes().put("CertificateRecord", record.stringValue());
            certificate.set("CertificateVerificationDNSRecord", record);
        }
        JsonNode customArn = domain.at("/certificate/customCertificateArn");
        if (customArn.isString()) {
            certificate.set("CertificateArn", customArn);
        }
        if (domain.path("updateStatus").isString()) {
            r.getAttributes().put("UpdateStatus", domain.path("updateStatus").stringValue());
        }
        r.getAttributes().put("Certificate", certificate.toString());
    }

    // --------------------------------------------------------------- delete

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        Named named = Named.of(physicalId);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case APP -> amplify.deleteApp(named.appId(), named.region());
                case BRANCH -> amplify.deleteBranch(named.appId(), named.name(), named.region());
                case DOMAIN -> domains.delete(named.appId(), named.name(), named.region());
                case WEBHOOK -> amplify.deleteWebhook(named.name(), named.region());
                default -> throw unsupported(resourceType);
            }
        }, NOT_FOUND);
    }

    // -------------------------------------------------------------- rollback

    private Object stored(String type, Named named) {
        return switch (type) {
            case APP -> amplify.getApp(named.appId(), named.region());
            case BRANCH -> amplify.getBranch(named.appId(), named.name(), named.region());
            case DOMAIN -> domains.find(named.appId(), named.name(), named.region())
                    .orElseThrow(() -> new AwsException(NOT_FOUND, "Domain " + named.name() + " not found.", 404));
            case WEBHOOK -> amplify.getWebhook(named.name(), named.region());
            default -> throw unsupported(type);
        };
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT);
    }

    /** With neither a replacement nor a snapshot the update failed before it changed anything. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            restoreSnapshot(resource);
        }
        return true;
    }

    /** The snapshot is spent only once it was written back, so that a restore that fails can be tried again. */
    private void restoreSnapshot(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        Named named = Named.of(resource.getPhysicalId());
        String region = named.region();
        try {
            switch (resource.getResourceType()) {
                case APP -> amplify.restore(MAPPER.treeToValue(snapshot, App.class), region);
                case BRANCH -> amplify.restore(named.appId(), MAPPER.treeToValue(snapshot, Branch.class), region);
                case DOMAIN -> domains.restore(MAPPER.treeToValue(snapshot, DomainAssociation.class));
                case WEBHOOK -> amplify.restore(MAPPER.treeToValue(snapshot, Webhook.class), region);
                default -> throw unsupported(resource.getResourceType());
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Amplify update snapshot for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(SNAPSHOT);
    }

    private static IllegalArgumentException unsupported(String type) {
        return new IllegalArgumentException("Unsupported Amplify resource type " + type);
    }

    /**
     * What an ARN names: {@code apps/<appId>}, followed for the other types by {@code /branches/},
     * {@code /domains/} or {@code /webhooks/} and the {@code name}, in which a branch can have slashes.
     */
    private record Named(String arn, String region, String appId, String name) {

        private static Named of(String arn) {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String[] parts = parsed.resource().split("/", 4);
            return new Named(arn, parsed.region(), parts[1], parts.length < 4 ? null : parts[3]);
        }
    }
}
