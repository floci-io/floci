package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codebuild.CodeBuildJsonHandler;
import io.floci.aws.services.codebuild.CodeBuildService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for CodeBuild: {@code AWS::CodeBuild::Project}.
 *
 * <p>CloudFormation properties are PascalCase while the CodeBuild API is camelCase; the
 * recursive first-letter-lowercase transform maps them, with one irregular field —
 * {@code BuildSpec} is {@code buildspec} (all lowercase) on the wire.</p>
 */
@ApplicationScoped
public class CodeBuildCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(CodeBuildCfnProvisioner.class);
    private static final ApiShapeConverter.Rules API_SHAPE =
            new ApiShapeConverter.Rules(Map.of("BuildSpec", "buildspec"), Set.of(), Set.of(), false);

    /** What UpdateWebhook is sent for a setting the template dropped, since it keeps what a request leaves out. */
    private static final Map<String, JsonNode> WEBHOOK_DEFAULTS = Map.of(
            "filterGroups", JsonNodeFactory.instance.arrayNode(),
            "branchFilter", JsonNodeFactory.instance.stringNode(""),
            "buildType", JsonNodeFactory.instance.stringNode("BUILD"),
            "pullRequestBuildPolicy", JsonNodeFactory.instance.objectNode()
                    .put("requiresCommentApproval", "ALL_PULL_REQUESTS"));

    private final CodeBuildJsonHandler codeBuildJsonHandler;
    private final CodeBuildService codeBuild;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;

    @Inject
    public CodeBuildCfnProvisioner(CodeBuildJsonHandler codeBuildJsonHandler, CodeBuildService codeBuild,
                                   RegionResolver regionResolver, ObjectMapper mapper) {
        this.codeBuildJsonHandler = codeBuildJsonHandler;
        this.codeBuild = codeBuild;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::CodeBuild::Project");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(ctx.engine().resolveNode(props), API_SHAPE);
        boolean update = r.getPhysicalId() != null && !r.getPhysicalId().isBlank();
        String name = JsonNodes.asText(request.path("name"), null);
        if (name == null || name.isBlank()) {
            name = update ? r.getPhysicalId() : ctx.generatePhysicalName(r.getLogicalId(), 150, false);
            request.put("name", name);
        }

        JsonNode response = handle(update ? "UpdateProject" : "CreateProject",
                request, ctx.region(), ctx.accountId());

        r.setPhysicalId(name);
        String arn = JsonNodes.asText(response.path("project").path("arn"),
                AwsArnUtils.Arn.of("codebuild", ctx.region(), ctx.accountId(), "project/" + name).toString());
        r.getAttributes().put("Arn", arn);
        applyVisibility(request, arn, ctx);
        applyWebhook(request.path("triggers"), name, response.path("project").path("webhook"), ctx);
    }

    private void applyVisibility(JsonNode properties, String arn, ProvisionContext ctx) {
        if (!properties.hasNonNull("resourceAccessRole") && ctx.previouslyDeclared("ResourceAccessRole")) {
            codeBuild.removeResourceAccessRole(ctx.region(), arn);
        }
        if (!properties.hasNonNull("visibility") && !properties.hasNonNull("resourceAccessRole")
                && !ctx.previouslyDeclared("Visibility")) {
            return;
        }
        ObjectNode request = mapper.createObjectNode().put("projectArn", arn)
                .put("projectVisibility", JsonNodes.asText(properties.path("visibility"), "PRIVATE"));
        if (properties.hasNonNull("resourceAccessRole")) {
            request.set("resourceAccessRole", properties.get("resourceAccessRole"));
        }
        handle("UpdateProjectVisibility", request, ctx.region(), ctx.accountId());
    }

    /** Gives the project the webhook its triggers ask for, and removes the one a template before this asked for. */
    private void applyWebhook(JsonNode triggers, String name, JsonNode existing, ProvisionContext ctx) {
        boolean exists = existing.isObject();
        boolean wanted = Boolean.parseBoolean(JsonNodes.asText(triggers.path("webhook"), "false"));
        if (!wanted) {
            if (exists && ctx.previouslyDeclared("Triggers")) {
                handle("DeleteWebhook", mapper.createObjectNode().put("projectName", name), ctx.region(),
                        ctx.accountId());
            }
            return;
        }
        ObjectNode request = exists ? webhookChanges(triggers, existing) : ((ObjectNode) triggers).deepCopy();
        request.remove("webhook");
        if (exists && request.isEmpty()) {
            return;
        }
        request.put("projectName", name);
        handle(exists ? "UpdateWebhook" : "CreateWebhook", request, ctx.region(), ctx.accountId());
    }

    /** The settings in which the webhook is not yet what the triggers ask for. */
    private ObjectNode webhookChanges(JsonNode triggers, JsonNode existing) {
        ObjectNode changes = mapper.createObjectNode();
        WEBHOOK_DEFAULTS.forEach((setting, byDefault) -> {
            JsonNode wanted = triggers.hasNonNull(setting) ? triggers.get(setting) : byDefault;
            if (!wanted.equals(existing.hasNonNull(setting) ? existing.get(setting) : byDefault)) {
                changes.set(setting, wanted);
            }
        });
        return changes;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            handle("DeleteProject", mapper.createObjectNode().put("name", physicalId),
                    region, regionResolver.getAccountId());
        } catch (AwsException e) {
            LOG.debugv("CodeBuild CFN delete of {0} tolerated: {1}", physicalId, e.getMessage());
        }
    }

    private JsonNode handle(String action, ObjectNode request, String region, String account) {
        try {
            Response response =
                    codeBuildJsonHandler.handle(action, request, region, account);
            try {
                // The handler returns Response.ok(Map.of(...)) for every JSON action, never a
                // JsonNode directly, so the entity must be converted rather than downcast.
                Object entity = response.getEntity();
                return entity instanceof JsonNode node ? node : mapper.valueToTree(entity);
            } finally {
                response.close();
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "CodeBuild " + action + " failed: " + e.getMessage(), 500);
        }
    }
}
