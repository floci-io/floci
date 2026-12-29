package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.function.BiConsumer;

/**
 * Delete helpers shared by the two IAM policy provisioners: {@code IamManagedPolicyCfnProvisioner}
 * (a customer-managed policy) and {@code IamPolicyCfnProvisioner}'s legacy path (an inline policy
 * once persisted as a managed one). Both detach a stack-owned managed policy from its principals
 * before deleting it, and both resolve those principals the same way.
 */
final class IamManagedPolicyDeletes {

    private static final Logger LOG = Logger.getLogger(IamManagedPolicyDeletes.class);

    private IamManagedPolicyDeletes() {
    }

    /**
     * The roles a stack-owned managed policy is attached to: the targets recorded at provision
     * time, or, for a resource persisted before that metadata existed, the roles that currently
     * reference the policy ARN. A target goes by the name it was given, as the type's schema names
     * its roles, users and groups: one recreated under that name is the one detached.
     */
    static List<String> roleTargets(IamService iamService, StackResource resource) {
        String policyArn = resource.getPhysicalId();
        String targets = resource.getAttributes().get("ManagedPolicyRoleTargets");
        if (targets != null) {
            return splitTargets(targets);
        }
        // Stacks persisted before target metadata was introduced still need to be deletable.
        // The policy is stack-owned, so discover only roles that currently reference this ARN.
        return iamService.listRoles("/").stream()
                .filter(role -> role.getAttachedPolicyArns().contains(policyArn))
                .map(IamRole::getRoleName)
                .toList();
    }

    static List<String> userTargets(StackResource resource) {
        return splitTargets(resource.getAttributes().get("ManagedPolicyUserTargets"));
    }

    static List<String> groupTargets(StackResource resource) {
        return splitTargets(resource.getAttributes().get("ManagedPolicyGroupTargets"));
    }

    /**
     * Detaches the policy from every target, clears the versions its updates left behind and then
     * deletes it, which is the order AWS's own steps for deleting a managed policy give. Deletion
     * is idempotent: a principal, attachment or the policy itself already being gone
     * (NoSuchEntity) is tolerated, while a permission or service failure propagates so the stack
     * stays DELETE_FAILED.
     */
    static void detachAndDeletePolicy(IamService iamService, StackResource resource) {
        String policyArn = resource.getPhysicalId();
        detachTargets(policyArn, roleTargets(iamService, resource), iamService::detachRolePolicy);
        detachTargets(policyArn, userTargets(resource), iamService::detachUserPolicy);
        detachTargets(policyArn, groupTargets(resource), iamService::detachGroupPolicy);
        deletePolicyTolerating(iamService, policyArn);
    }

    /** The names a target attribute holds, one per line. */
    static List<String> splitTargets(String targets) {
        return targets == null ? List.of() : targets.lines().filter(target -> !target.isBlank()).toList();
    }

    private static void detachTargets(String policyArn, List<String> names,
                                      BiConsumer<String, String> detach) {
        for (String name : names) {
            try {
                detach.accept(name, policyArn);
            } catch (AwsException e) {
                if (!"NoSuchEntity".equals(e.getErrorCode())) {
                    throw e;
                }
            }
        }
    }

    /**
     * Clears the versions AWS asks a caller to clear and then deletes the policy, tolerating one
     * already gone. Every update of a stack-owned policy publishes the new document as a new
     * default version and leaves the version before it stored, and IAM refuses to delete a policy
     * that still has one, so a delete that cleared nothing would leave a stack able to create and
     * update a policy it could never take down again.
     */
    static void deletePolicyTolerating(IamService iamService, String policyArn) {
        try {
            iamService.clearNonDefaultPolicyVersions(policyArn);
            iamService.deletePolicy(policyArn);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM policy already gone, treating as deleted: {0}", policyArn);
        }
    }
}
