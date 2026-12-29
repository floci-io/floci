package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code AWS::ApiGateway::DocumentationPart} and {@code AWS::ApiGateway::DocumentationVersion}. Only a part's
 * properties and a version's description update in place.
 *
 * <p>A part's physical id is the id API Gateway gave it; a version's is {@code <version>|<REST API id>}.
 */
@ApplicationScoped
public class ApiGatewayDocumentationCfnProvisioner implements CfnResourceProvisioner {

    private static final String PART = "AWS::ApiGateway::DocumentationPart";
    private static final String VERSION = "AWS::ApiGateway::DocumentationVersion";
    private static final String NOT_FOUND = "NotFoundException";
    private static final String SNAPSHOT = CfnRollback.APIGW_DESCRIPTIVE_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ApiGatewayService apiGateway;

    @Inject
    public ApiGatewayDocumentationCfnProvisioner(ApiGatewayService apiGateway) {
        this.apiGateway = apiGateway;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PART, VERSION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String type = r.getResourceType();
        if (PART.equals(type)) {
            CfnExceptions.refuseReadOnly(props, List.of("DocumentationPartId"));
        }
        Map<String, Object> request = request(type, props, ctx);
        String apiId = (String) request.remove("restApiId");
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement()) {
            updateInPlace(r, ctx, apiId, request);
        } else if (PART.equals(type)) {
            r.setPhysicalId(apiGateway.createDocumentationPart(ctx.region(), apiId, request).getId());
        } else {
            String version = apiGateway.createDocumentationVersion(ctx.region(), apiId, request).version();
            r.setPhysicalId(version + "|" + apiId);
        }
        if (PART.equals(type)) {
            r.getAttributes().put("DocumentationPartId", r.getPhysicalId());
        }
    }

    /** The properties of the template as the members of the API's request. */
    private static Map<String, Object> request(String type, JsonNode props, ProvisionContext ctx) {
        return MAPPER.convertValue(CfnPropertyTypes.withApiNames(type,
                CfnPropertyTypes.readValidated(type, props, ctx.engine())), new TypeReference<>() {});
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, String apiId, Map<String, Object> request) {
        boolean part = PART.equals(r.getResourceType());
        String region = ctx.region();
        String id = part ? ctx.priorPhysicalId() : VersionId.of(ctx.priorPhysicalId()).version();
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("apiId", apiId).put("id", id)
                .put("value", part ? apiGateway.getDocumentationPart(region, apiId, id).getProperties()
                        : apiGateway.getDocumentationVersion(region, apiId, id).description());
        r.setPhysicalId(ctx.priorPhysicalId());
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r),
                () -> replace(part, region, apiId, id, (String) request.get(part ? "properties" : "description")));
    }

    /** Sets the one member of a part or a version that can change; a version without a description has none. */
    private void replace(boolean part, String region, String apiId, String id, String value) {
        Map<String, String> patch = new HashMap<>();
        patch.put("op", "replace");
        patch.put("path", part ? "/properties" : "/description");
        patch.put("value", value);
        if (part) {
            apiGateway.updateDocumentationPart(region, apiId, id, List.of(patch));
        } else {
            apiGateway.updateDocumentationVersion(region, apiId, id, List.of(patch));
        }
    }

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
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (PART.equals(resourceType)) {
                apiGateway.deleteDocumentationPart(region, physicalId);
            } else {
                VersionId id = VersionId.of(physicalId);
                apiGateway.deleteDocumentationVersion(region, id.apiId(), id.version());
            }
        }, NOT_FOUND);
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
        if (snapshot != null) {
            replace(PART.equals(resource.getResourceType()), snapshot.path("region").stringValue(),
                    snapshot.path("apiId").stringValue(), snapshot.path("id").stringValue(),
                    CfnRollback.snapshotText(snapshot, "value"));
            resource.getAttributes().remove(SNAPSHOT);
        }
    }

    /** An API's id has no {@code |}; a version can. */
    private record VersionId(String version, String apiId) {

        private static VersionId of(String physicalId) {
            int separator = physicalId.lastIndexOf('|');
            if (separator < 0) {
                throw new AwsException("InvalidRequest", "Invalid identifier " + physicalId, 400);
            }
            return new VersionId(physicalId.substring(0, separator), physicalId.substring(separator + 1));
        }
    }
}
