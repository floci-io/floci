package io.floci.aws.services.ssoadmin;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleTrustPolicies;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.ssoadmin.model.CustomerManagedPolicyReference;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssoadmin.model.PermissionSetProvisioning;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** IAM writes for a permission set run in the target account, not the administering account. */
@ApplicationScoped
public class SsoPermissionSetRoleProvisioner {
    private final IamService iam;

    @Inject
    public SsoPermissionSetRoleProvisioner(IamService iam) {
        this.iam = iam;
    }

    public IamRole provision(PermissionSet permissionSet, SsoInstance instance, String accountId,
                             PermissionSetProvisioning previous) {
        return RequestScopes.callAs(accountId, instance.primaryRegion(), () -> {
            List<String> policies = new ArrayList<>(permissionSet.managedPolicies().keySet());
            for (CustomerManagedPolicyReference reference : permissionSet.customerManagedPolicies().values()) {
                policies.add(customerPolicy(reference));
            }
            String boundary = null;
            if (permissionSet.permissionsBoundary() != null) {
                boundary = permissionSet.permissionsBoundary().managedPolicyArn();
                if (boundary == null) {
                    boundary = customerPolicy(permissionSet.permissionsBoundary().customerManagedPolicyReference());
                }
            }
            String partition = AwsArnUtils.parse(instance.instanceArn()).partition();
            for (String policy : policies) {
                requirePartition(policy, partition);
                iam.getPolicy(policy);
            }
            if (boundary != null) {
                requirePartition(boundary, partition);
                iam.getPolicy(boundary);
            }
            IamRole role = previous != null && previous.roleArn() != null ? findRole(previous) : null;
            boolean created = role == null;
            if (created) {
                String nameSuffix = permissionSet.name() + "_"
                        + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                String subPath = "us-east-1".equals(instance.primaryRegion()) ? "" : instance.primaryRegion() + "/"; // partition-literal: AWS omits this region in Identity Center role paths.
                // The local portal issues sessions after checking assignments. The SAML provider is only named.
                String trust = RoleTrustPolicies.identityCenter(instance.instanceArn(), instance.primaryRegion(),
                        accountId);
                role = iam.createIdentityCenterRole(nameSuffix, subPath, trust);
            }
            Map<String, String> inline = permissionSet.inlinePolicy() == null
                    ? Map.of() : Map.of("AwsSSOInlinePolicy", permissionSet.inlinePolicy());
            try {
                iam.replaceRolePolicies(role.getRoleName(), policies, inline, boundary,
                        (int) Duration.parse(permissionSet.sessionDuration()).getSeconds());
            } catch (RuntimeException failure) {
                if (created) {
                    try {
                        iam.deleteIdentityCenterRole(role.getRoleName());
                    } catch (RuntimeException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
            return role;
        });
    }

    private static void requirePartition(String policyArn, String partition) {
        if (!partition.equals(AwsArnUtils.parse(policyArn).partition())) {
            throw new AwsException("NoSuchEntity", "The policy is not in the target account's partition.", 404);
        }
    }

    private String customerPolicy(CustomerManagedPolicyReference reference) {
        return iam.listPolicies("Local", reference.path()).stream()
                .filter(policy -> reference.path().equals(policy.getPath())
                        && reference.name().equalsIgnoreCase(policy.getPolicyName()))
                .findFirst().orElseThrow(() -> new AwsException("NoSuchEntity",
                        "Customer managed policy not found in target account: " + reference.path() + reference.name(), 404))
                .getArn();
    }

    /**
     * The role a provisioning made, by the name its ARN gives: IAM refuses the account any change to a role Identity
     * Center made, so the role of that name marked as Identity Center's is the one it made, or none.
     */
    private IamRole findRole(PermissionSetProvisioning provisioning) {
        return roleName(provisioning).flatMap(name -> iam.findRole(provisioning.accountId(), name))
                .filter(IamRole::isIdentityCenterRole).orElse(null);
    }

    private static Optional<String> roleName(PermissionSetProvisioning provisioning) {
        return AwsArnShapes.roleName(AwsArnUtils.parse(provisioning.roleArn()));
    }

    public IamRole forPortal(PermissionSetProvisioning provisioning, String region) {
        if (provisioning == null || provisioning.roleArn() == null) {
            throw new AwsException("ResourceNotFoundException", "Provision the permission set before requesting credentials.", 404);
        }
        IamRole role = RequestScopes.callAs(provisioning.accountId(), region, () -> findRole(provisioning));
        if (role == null) {
            throw new AwsException("ResourceNotFoundException", "The provisioned IAM role no longer exists.", 404);
        }
        return role;
    }

    /**
     * Marks the role {@code provisioning} names as Identity Center's when it was stored before roles carried the mark:
     * the role of the record's ARN, and of its role ID when the record still holds one. A record stored then held the
     * ID too, as the provisioner told its role by both, but a build that no longer read it wrote the record back
     * without it whenever it saved the store, so a record without one is taken by its ARN alone. A role the account
     * made in the provisioning's role's place, on the same path with the same name, is told apart only while the ID
     * is there. Without the mark the portal finds no role for the assignment and a later provisioning makes another.
     *
     * @return whether the role was marked
     */
    public boolean markLegacyRole(PermissionSetProvisioning provisioning, String region) {
        if (provisioning.roleArn() == null) {
            return false;
        }
        return roleName(provisioning).map(roleName -> RequestScopes.callAs(provisioning.accountId(), region,
                () -> iam.findRole(provisioning.accountId(), roleName)
                        .filter(role -> provisioning.roleArn().equals(role.getArn())
                                && (provisioning.roleId() == null || provisioning.roleId().equals(role.getRoleId())))
                        .map(role -> iam.markIdentityCenterRole(roleName))
                        .orElse(false)))
                .orElse(false);
    }

    public void remove(PermissionSetProvisioning provisioning, String region) {
        if (provisioning.roleArn() == null) {
            return;
        }
        RequestScopes.runAs(provisioning.accountId(), region, () -> {
            IamRole role = findRole(provisioning);
            if (role != null) {
                // Asked before the policies go: a role an instance profile holds cannot be
                // deleted, and emptying it first would leave the assignment's role in place
                // with nothing on it.
                iam.requireNotHeldByAnInstanceProfile(role.getRoleName());
                iam.replaceRolePolicies(role.getRoleName(), List.of(), Map.of(), null, 0);
                iam.deleteIdentityCenterRole(role.getRoleName());
            }
        });
    }
}
