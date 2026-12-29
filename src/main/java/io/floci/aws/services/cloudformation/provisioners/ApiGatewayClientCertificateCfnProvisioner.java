package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayClientCertificateService;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.ClientCertificate;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@code AWS::ApiGateway::ClientCertificate}, whose every property updates in place. */
@ApplicationScoped
public class ApiGatewayClientCertificateCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::ApiGateway::ClientCertificate";
    private static final String NOT_FOUND = "NotFoundException";
    private static final String SNAPSHOT = CfnRollback.APIGW_DESCRIPTIVE_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ApiGatewayService apiGateway;
    private final ApiGatewayClientCertificateService certificates;

    @Inject
    public ApiGatewayClientCertificateCfnProvisioner(ApiGatewayService apiGateway,
                                                     ApiGatewayClientCertificateService certificates) {
        this.apiGateway = apiGateway;
        this.certificates = certificates;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        CfnExceptions.refuseReadOnly(props, List.of("ClientCertificateId"));
        String region = ctx.region();
        String description = ctx.resolveOptional(props, "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (!ctx.isUpdate() || CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())) {
            record(r, certificates.generate(region, description, tags).id());
            return;
        }
        String id = ctx.priorPhysicalId();
        ClientCertificate before = certificates.get(region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id)
                .put("description", before.description());
        snapshot.set("tags", MAPPER.valueToTree(before.tags()));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackUpdate(r), () -> {
            certificates.setDescription(region, id, description);
            certificates.replaceTags(region, id, tags);
        });
        record(r, id);
    }

    private static void record(StackResource r, String id) {
        r.setPhysicalId(id);
        r.getAttributes().put("ClientCertificateId", id);
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId != null && !physicalId.isBlank()) {
            CfnDeletes.safeDelete("API Gateway client certificate", physicalId,
                    () -> apiGateway.deleteClientCertificate(region, physicalId), NOT_FOUND);
        }
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT);
    }

    /** The snapshot is spent only once it was written back, so that a restore that fails can be tried again. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot != null) {
            String region = snapshot.path("region").stringValue();
            String id = snapshot.path("id").stringValue();
            certificates.setDescription(region, id, CfnRollback.snapshotText(snapshot, "description"));
            certificates.replaceTags(region, id, CfnRollback.snapshotTags(snapshot));
            resource.getAttributes().remove(SNAPSHOT);
        }
        return true;
    }
}
