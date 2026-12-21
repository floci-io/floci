package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;

@ApplicationScoped
public class IamServiceLinkedRoleCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::ServiceLinkedRole";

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
        IamRole role;
        if (ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())) {
            // IAM leaves a null description unchanged. Replay must also undo an added description.
            role = iam.updateRoleDescription(ctx.priorPhysicalId(), description == null ? "" : description);
        } else {
            role = iam.createServiceLinkedRole(ctx.resolveOptional(props, "AWSServiceName"),
                    ctx.resolveOptional(props, "CustomSuffix"), description);
        }
        resource.setPhysicalId(role.getRoleName());
        resource.getAttributes().put("RoleName", role.getRoleName());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        iam.deleteServiceLinkedRoleIfPresent(physicalId);
    }
}
