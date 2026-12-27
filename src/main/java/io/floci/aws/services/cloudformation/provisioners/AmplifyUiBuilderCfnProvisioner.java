package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService.Kind;
import io.floci.aws.services.amplifyuibuilder.model.UiEntity;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Provisions {@code AWS::AmplifyUIBuilder::Component}, {@code Form} and {@code Theme}, whose {@code Ref} is
 * {@code <AppId>|<EnvironmentName>|<Id>}.
 *
 * <p>It follows the resource handlers AWS published
 * (github.com/aws-cloudformation/aws-cloudformation-resource-providers-amplifyuibuilder): an update sends all the
 * template has, and drives the tags to the template's.
 */
@ApplicationScoped
public class AmplifyUiBuilderCfnProvisioner implements CfnResourceProvisioner {

    private static final String COMPONENT = "AWS::AmplifyUIBuilder::Component";
    private static final String FORM = "AWS::AmplifyUIBuilder::Form";
    private static final String THEME = "AWS::AmplifyUIBuilder::Theme";
    private static final Map<String, Kind> KINDS =
            Map.of(COMPONENT, Kind.COMPONENT, FORM, Kind.FORM, THEME, Kind.THEME);

    /** The registry schemas' {@code readOnlyProperties}. */
    private static final Map<String, List<String>> READ_ONLY = Map.of(
            COMPONENT, List.of("CreatedAt", "Id", "ModifiedAt"),
            FORM, List.of("Id"),
            THEME, List.of("CreatedAt", "Id", "ModifiedAt"));

    private static final String SNAPSHOT = CfnRollback.AMPLIFY_UI_BUILDER_UPDATE_SNAPSHOT_ATTR;
    private static final String NOT_FOUND = "NotFound";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AmplifyUiBuilderService uiBuilder;
    private final EmulatorConfig config;

    @Inject
    public AmplifyUiBuilderCfnProvisioner(AmplifyUiBuilderService uiBuilder, EmulatorConfig config) {
        this.uiBuilder = uiBuilder;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(COMPONENT, FORM, THEME);
    }

    @Override
    public boolean serviceDisabled() {
        return !config.services().amplifyuibuilder().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.amplifyuibuilder.enabled";
    }

    /** Creates the entity, or updates the one the resource has, and leaves its identifier as the physical id. */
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
        String appId = takePathValue(body, "appId");
        String environment = takePathValue(body, "environmentName");
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement()) {
            updateInPlace(r, ctx, body);
            return;
        }
        ObjectNode created = handled(type, null, () -> uiBuilder.create(KINDS.get(type), appId, environment, body,
                ctx.region()));
        r.setPhysicalId(new Identifier(appId, environment, created.path("id").stringValue()).text());
        CfnRollback.guarded(r, ctx, true, () -> delete(type, r.getPhysicalId(), ctx.region()), () -> { },
                () -> describe(r, ctx.region()));
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, ObjectNode body) {
        String type = r.getResourceType();
        String region = ctx.region();
        UiEntity before = stored(type, ctx.priorPhysicalId(), region);
        String arn = uiBuilder.arnOf(before);
        Map<String, String> tags = new HashMap<>();
        JsonNode sent = body.remove("tags");
        if (sent != null) {
            sent.properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().stringValue()));
        }
        r.setPhysicalId(ctx.priorPhysicalId());
        r.getAttributes().put(SNAPSHOT, MAPPER.valueToTree(before).toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r),
                () -> handled(type, before.appId(), () -> {
                    uiBuilder.update(KINDS.get(type), before.appId(), before.environmentName(), before.id(), body,
                            region);
                    CfnRollback.reconcileTags(before.tags().keySet(), tags,
                            dropped -> uiBuilder.untagResource(region, arn, dropped),
                            wanted -> uiBuilder.tagResource(region, arn, wanted));
                    describe(r, region);
                    return arn;
                }));
    }

    /** Writes the attributes of the entity the resource has. */
    private void describe(StackResource r, String region) {
        UiEntity entity = stored(r.getResourceType(), r.getPhysicalId(), region);
        r.getAttributes().put("Id", entity.id());
        if (!FORM.equals(r.getResourceType())) {
            r.getAttributes().put("CreatedAt", entity.createdAt());
            r.getAttributes().put("ModifiedAt", entity.modifiedAt());
        }
    }

    /** The properties of the template as the members of the API's request. */
    private static ObjectNode request(String type, JsonNode props, ProvisionContext ctx) {
        return (ObjectNode) CfnPropertyTypes.withApiNames(type,
                CfnPropertyTypes.readValidated(type, props, ctx.engine()));
    }

    /** The schemas require neither member; without one AWS's handlers fail in the SDK, which puts it in the path. */
    private static String takePathValue(ObjectNode body, String member) {
        JsonNode value = body.remove(member);
        if (value == null) {
            throw new AwsException("InternalFailure", "Parameter '" + member + "' must not be null", 500);
        }
        String text = JsonNodes.asText(value, "");
        if (text.isEmpty()) {
            throw new AwsException("InternalFailure", member + " cannot be empty.", 500);
        }
        return text;
    }

    private UiEntity stored(String type, String physicalId, String region) {
        Identifier named = Identifier.of(physicalId);
        return handled(type, named.id(), () -> uiBuilder.stored(KINDS.get(type), named.appId(), named.environment(),
                named.id(), region));
    }

    /**
     * What {@code call} answers, with its refusal told as AWS's handlers tell it: a 404 as an entity that is not found,
     * and another refusal without an error type as an internal failure. A 404 without a type puts the service's message
     * where the identifier goes; {@code ResourceNotFoundException}, which only the tag calls answer, puts
     * {@code identifier} there, the app's id for them.
     */
    private static <T> T handled(String type, String identifier, Supplier<T> call) {
        try {
            return call.get();
        } catch (AwsException e) {
            if (e.getHttpStatus() == 404) {
                throw CfnExceptions.notFound(type,
                        "ResourceNotFoundException".equals(e.getErrorCode()) ? identifier : e.getMessage());
            }
            throw String.valueOf(e.getHttpStatus()).equals(e.getErrorCode())
                    ? new AwsException("InternalFailure", e.getMessage(), e.getHttpStatus()) : e;
        }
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
        Identifier named = Identifier.of(physicalId);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> handled(resourceType, named.id(), () -> uiBuilder.delete(
                KINDS.get(resourceType), named.appId(), named.environment(), named.id(), region)), NOT_FOUND);
    }

    // -------------------------------------------------------------- rollback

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
        try {
            uiBuilder.restore(MAPPER.treeToValue(snapshot, UiEntity.class));
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Amplify UI Builder update snapshot for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(SNAPSHOT);
    }

    /** The primary identifier of the three resource schemas. */
    private record Identifier(String appId, String environment, String id) {

        private static Identifier of(String physicalId) {
            String[] parts = physicalId.split("\\|", -1);
            if (parts.length != 3) {
                throw new AwsException("InvalidRequest", "Invalid identifier " + physicalId, 400);
            }
            return new Identifier(parts[0], parts[1], parts[2]);
        }

        private String text() {
            return String.join("|", appId, environment, id);
        }
    }
}
