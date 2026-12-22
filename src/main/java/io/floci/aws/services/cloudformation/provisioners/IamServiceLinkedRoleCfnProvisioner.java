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

    // A replacement can leave both the old and new names awaiting cleanup.
    private static final String ROLE_ID = "__FlociServiceLinkedRoleId:";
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
            iam.updateRole(name, Objects.requireNonNullElse(description, ""), 0, roleId(resource, name));
            resource.getAttributes().put(PRIOR_DESCRIPTION, Objects.requireNonNullElse(prior, ""));
            return;
        }
        IamRole role = iam.createServiceLinkedRole(ctx.resolveOptional(props, "AWSServiceName"),
                ctx.resolveOptional(props, "CustomSuffix"), description);
        resource.setPhysicalId(role.getRoleName());
        resource.getAttributes().put("RoleName", role.getRoleName());
        resource.getAttributes().put(ROLE_ID + role.getRoleName(), role.getRoleId());
    }

    private static String roleId(StackResource resource, String name) {
        // IAM treats null as an unchecked operation. Missing ownership must never match.
        return resource.getAttributes().getOrDefault(ROLE_ID + name, "");
    }

    @Override
    public void delete(StackResource resource, String region) {
        // Cloud Control can delete by RoleName without a stack or a prior CreateResource.
        if (resource.getLogicalId() == null && resource.getAttributes().isEmpty()) {
            iam.deleteServiceLinkedRoleIfPresent(resource.getPhysicalId());
            return;
        }
        deleteRole(resource, resource.getPhysicalId());
    }

    private void deleteRole(StackResource resource, String name) {
        iam.deleteServiceLinkedRoleIfPresent(name, roleId(resource, name));
        resource.getAttributes().remove(ROLE_ID + name);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, (type, name, region) -> deleteRole(resource, name));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, (type, name, region) -> deleteRole(resource, name))) {
            return true;
        }
        String prior = resource.getAttributes().get(PRIOR_DESCRIPTION);
        if (prior == null) {
            return false;
        }
        String name = resource.getPhysicalId();
        iam.updateRole(name, prior, 0, roleId(resource, name));
        resource.getAttributes().remove(PRIOR_DESCRIPTION);
        return true;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(PRIOR_DESCRIPTION);
        Set<String> owed = ReplacementCleanup.owedPhysicalIds(resource);
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(ROLE_ID)
                && !key.equals(ROLE_ID + resource.getPhysicalId()) && !owed.contains(key.substring(ROLE_ID.length())));
    }
}
