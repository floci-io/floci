package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.Set;

/**
 * Provisions settings of a private registry. {@code AWS::ECR::RegistryScanningConfiguration} and
 * {@code AWS::ECR::ReplicationConfiguration} are there once, under the account's ID; deleting one puts the registry's
 * default back. {@code AWS::ECR::PullTimeUpdateExclusion} is one principal of the registry's list, and another
 * principal replaces it.
 */
@ApplicationScoped
public class EcrRegistryCfnProvisioner implements CfnSnapshotUndo {

    private static final String SCANNING = "AWS::ECR::RegistryScanningConfiguration";
    private static final String REPLICATION = "AWS::ECR::ReplicationConfiguration";
    private static final String EXCLUSION = "AWS::ECR::PullTimeUpdateExclusion";
    private static final String SNAPSHOT = CfnRollback.ECR_REGISTRY_UPDATE_SNAPSHOT_ATTR;
    private static final String CREATE_UNDO = CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final EcrJsonHandler ecr;
    private final EcrService service;

    @Inject
    public EcrRegistryCfnProvisioner(EcrJsonHandler ecr, EcrService service) {
        this.ecr = ecr;
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SCANNING, REPLICATION, EXCLUSION);
    }

    @Override
    public boolean serviceDisabled() {
        return service.isDisabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.ecr.enabled";
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        ObjectNode request = request(type, props, ctx);
        if (EXCLUSION.equals(type)) {
            exclude(r, request, ctx);
        } else {
            set(r, request, ctx);
        }
    }

    /** RegistryId is read-only, so a template that sets it does so to no effect: the registry is the account's. */
    private static ObjectNode request(String type, JsonNode props, ProvisionContext ctx) {
        ObjectNode request = (ObjectNode) CfnPropertyTypes.withApiNames(type,
                CfnPropertyTypes.readValidated(type, props, ctx.engine()));
        request.remove("registryId");
        return request;
    }

    /**
     * As in AWS's handler, a create of replication rules fails where the registry has some, and an update where it has
     * none.
     */
    private void set(StackResource r, ObjectNode request, ProvisionContext ctx) {
        String type = r.getResourceType();
        String region = ctx.region();
        ObjectNode before = settings(type, region);
        boolean updates = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (REPLICATION.equals(type)
                && updates == before.path("replicationConfiguration").path("rules").isEmpty()) {
            throw updates ? CfnExceptions.notFound(type, ctx.accountId())
                    : CfnExceptions.alreadyExists(type, ctx.accountId());
        }
        r.getAttributes().put(ctx.isUpdate() ? SNAPSHOT : CREATE_UNDO,
                MAPPER.createObjectNode().put("region", region).set("settings", before).toString());
        put(type, request, region);
        r.setPhysicalId(ctx.accountId());
        r.getAttributes().put("RegistryId", ctx.accountId());
    }

    /** A principal an update leaves as it is stays registered, whatever the template writes it with. */
    private void exclude(StackResource r, ObjectNode request, ProvisionContext ctx) {
        String principal = request.path("principalArn").stringValue();
        if (principal.equals(ctx.priorPhysicalId())) {
            return;
        }
        try {
            call("RegisterPullTimeUpdateExclusion", request, ctx.region());
        } catch (AwsException refused) {
            throw "ExclusionAlreadyExistsException".equals(refused.getErrorCode())
                    ? CfnExceptions.alreadyExists(EXCLUSION, principal) : refused;
        }
        r.setPhysicalId(principal);
    }

    /** What the registry has now, as the request that gives it that. */
    private ObjectNode settings(String type, String region) {
        ObjectNode none = MAPPER.createObjectNode();
        return SCANNING.equals(type)
                ? (ObjectNode) call("GetRegistryScanningConfiguration", none, region).path("scanningConfiguration")
                : MAPPER.createObjectNode().set("replicationConfiguration",
                        call("DescribeRegistry", none, region).path("replicationConfiguration"));
    }

    private void put(String type, ObjectNode request, String region) {
        call(SCANNING.equals(type) ? "PutRegistryScanningConfiguration" : "PutReplicationConfiguration", request,
                region);
    }

    private JsonNode call(String action, ObjectNode request, String region) {
        return (JsonNode) ecr.handle(action, request, region).getEntity();
    }

    /**
     * Deleting a create that is rolled back puts back what the registry had. A stack from before these types had a
     * provisioner holds a stub, which set nothing.
     */
    @Override
    public void delete(StackResource resource, String region) {
        JsonNode overwritten = CfnRollback.updateSnapshot(resource, CREATE_UNDO);
        if (overwritten != null) {
            restore(resource, overwritten);
        } else if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    /**
     * A template that gives the settings another logical ID sets them there first, so the resource it drops leaves
     * them. One whose create is rolled back still has what it overwrote to put back.
     */
    @Override
    public boolean isDeclaredElsewhere(StackResource resource, String region,
                                       Collection<StackResource> stackResources) {
        return !resource.getAttributes().containsKey(CREATE_UNDO)
                && CfnDeletes.isUnderAnotherLogicalId(resource, stackResources);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        if (EXCLUSION.equals(resourceType)) {
            CfnDeletes.safeDelete("ECR pull time update exclusion", physicalId,
                    () -> call("DeregisterPullTimeUpdateExclusion", request.put("principalArn", physicalId), region),
                    "ExclusionNotFoundException");
            return;
        }
        if (SCANNING.equals(resourceType)) {
            request.put("scanType", "BASIC").putArray("rules");
        } else {
            request.putObject("replicationConfiguration").putArray("rules");
        }
        put(resourceType, request, region);
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        put(resource.getResourceType(), (ObjectNode) snapshot.path("settings"), snapshot.path("region").stringValue());
    }
}
