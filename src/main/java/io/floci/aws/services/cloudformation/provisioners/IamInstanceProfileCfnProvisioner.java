package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.InstanceProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for {@code AWS::IAM::InstanceProfile}. {@code Ref} returns the
 * instance profile name (the primary identifier) and {@code Fn::GetAtt Arn} its ARN. The declared
 * {@code Path} and {@code Roles} are applied, and the roles are detached before delete because IAM
 * refuses to delete a profile that still holds one.
 *
 * <p>The CloudFormation engine decides replacement from the template changes to the create-only
 * {@code InstanceProfileName} and {@code Path} properties. A replacement uses the new explicit name
 * or a freshly generated name when the updated template omits the name. The engine refuses a
 * replacement that keeps the same explicit name, such as a named profile's {@code Path} change.
 * {@link ReplacementCleanup} deletes the displaced profile on commit or restores the reference to
 * it on rollback. A roles-only update reconciles the roles in place.
 */
@ApplicationScoped
public class IamInstanceProfileCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::InstanceProfile";

    private final IamService iamService;

    @Inject
    public IamInstanceProfileCfnProvisioner(IamService iamService) {
        this.iamService = iamService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String explicitName = ctx.resolveOptional(props, "InstanceProfileName");
        String path = ctx.resolveOptional(props, "Path");
        if (path == null || path.isBlank()) {
            path = "/";
        }
        List<String> roles = ctx.resolveStringList(props, "Roles");
        if (roles.isEmpty()) {
            throw new AwsException("ValidationError",
                    "AWS::IAM::InstanceProfile requires at least one role in Roles.", 400);
        }

        NamedChange change = ctx.changes(TYPE, props, explicitName, r.getLogicalId(), 128, false,
                UnaryOperator.identity());
        String name = change.name();
        r.setPhysicalId(name);

        InstanceProfile profile;
        try {
            profile = iamService.createInstanceProfile(name, path);
        } catch (AwsException e) {
            // Only re-provisioning the same profile on update is tolerated; any other failure,
            // including a name collision with a profile outside this stack, propagates.
            if (!ctx.isUpdate() || change.replaces() || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            profile = iamService.getInstanceProfile(name);
        }
        r.getAttributes().put("Arn", profile.getArn());
        reconcileRoles(name, profile.getRoleNames(), roles);
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
    }

    /** Looks up a profile after a role detach reports {@code NoSuchEntity}. */
    private InstanceProfile findProfile(String name) {
        try {
            return iamService.getInstanceProfile(name);
        } catch (AwsException e) {
            if ("NoSuchEntity".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Brings the profile's attached roles to the declared set: an instance profile holds one role,
     * so a swap has to remove the old one before adding the new, and a no-op adds and removes
     * nothing.
     */
    private void reconcileRoles(String name, List<String> current, List<String> desired) {
        for (String roleName : new ArrayList<>(current)) {
            if (!desired.contains(roleName)) {
                detachPairing(name, roleName);
            }
        }
        for (String roleName : desired) {
            if (!current.contains(roleName)) {
                iamService.addRoleToInstanceProfile(name, roleName);
            }
        }
    }

    /**
     * Detaches one role, tolerating a pairing that is already gone: the operation refuses a role
     * the profile does not hold, and a caller outside the stack can detach between the list being
     * read here and this call, which must not leave a deletion or a reconcile part way through. A
     * profile that has itself gone is a different case and still propagates, so the deletion ends
     * where it always did rather than carrying on against a profile that is not there.
     */
    private void detachPairing(String name, String roleName) {
        try {
            iamService.removeRoleFromInstanceProfile(name, roleName);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode()) || findProfile(name) == null) {
                throw e;
            }
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        // Detach roles first: deleteInstanceProfile rejects a profile that still holds one with
        // DeleteConflict, which must otherwise propagate. The already-gone case is tolerated.
        CfnDeletes.safeDelete("IAM instance profile", physicalId, () -> {
            InstanceProfile profile = iamService.getInstanceProfile(physicalId);
            for (String roleName : new ArrayList<>(profile.getRoleNames())) {
                detachPairing(physicalId, roleName);
            }
            iamService.deleteInstanceProfile(physicalId);
        }, "NoSuchEntity");
    }
}
