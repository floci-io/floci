package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.Set;

@ApplicationScoped
public class IamServiceLinkedRoleCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::ServiceLinkedRole";

    private static final String PRIOR_DESCRIPTION = "__FlociPriorRoleDescription";

    private final IamService iam;

    @Inject
    public IamServiceLinkedRoleCfnProvisioner(IamService iam) {
        this.iam = iam;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String description = ctx.resolveOptional(props, "Description");
        resource.getAttributes().remove(PRIOR_DESCRIPTION);
        if (ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())) {
            String name = ctx.priorPhysicalId();
            String prior = iam.getRole(name).getDescription();
            iam.updateRole(name, Objects.requireNonNullElse(description, ""), 0);
            resource.getAttributes().put(PRIOR_DESCRIPTION, Objects.requireNonNullElse(prior, ""));
            return;
        }
        IamRole role = iam.createServiceLinkedRole(ctx.resolveOptional(props, "AWSServiceName"),
                ctx.resolveOptional(props, "CustomSuffix"), description);
        resource.setPhysicalId(role.getRoleName());
        resource.getAttributes().put("RoleName", role.getRoleName());
    }

    /**
     * Deletes the service-linked role the physical id names: a delete handler is given only the schema's
     * primaryIdentifier (RoleName), so a role created again under the name is the one deleted.
     */
    @Override
    public void delete(StackResource resource, String region) {
        iam.deleteServiceLinkedRoleIfPresent(resource.getPhysicalId());
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource,
                (type, name, region) -> iam.deleteServiceLinkedRoleIfPresent(name));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, (type, name, region) -> iam.deleteServiceLinkedRoleIfPresent(name))) {
            return true;
        }
        String prior = resource.getAttributes().get(PRIOR_DESCRIPTION);
        if (prior == null) {
            return false;
        }
        String name = resource.getPhysicalId();
        iam.updateRole(name, prior, 0);
        resource.getAttributes().remove(PRIOR_DESCRIPTION);
        return true;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(PRIOR_DESCRIPTION);
    }
}
