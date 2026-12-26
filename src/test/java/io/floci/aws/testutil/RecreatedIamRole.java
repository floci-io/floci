package io.floci.aws.testutil;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A role someone deletes and creates again under the same name, with a managed and an inline policy of
 * its own, for tests that check a stack leaves the new role as it is.
 */
public record RecreatedIamRole(IamService iam, String roleName, String roleId, String policyArn) {

    /** Replaces the role named {@code roleName}, which has no inline policies. */
    public static RecreatedIamRole replace(IamService iam, String roleName) {
        for (String policyArn : List.copyOf(iam.getRole(roleName).getAttachedPolicyArns())) {
            iam.detachRolePolicy(roleName, policyArn);
        }
        iam.deleteRole(roleName);
        IamRole role = iam.createRole(roleName, "/", EMPTY_POLICY_DOCUMENT, "another", 3600, Map.of(), null);
        String policyArn = iam.createPolicy("theirs", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        iam.attachRolePolicy(roleName, policyArn);
        iam.putRolePolicy(roleName, "theirs", IDENTITY_POLICY);
        return new RecreatedIamRole(iam, roleName, role.getRoleId(), policyArn);
    }

    public void assertUntouched() {
        IamRole role = iam.getRole(roleName);
        assertEquals(roleId, role.getRoleId());
        assertEquals(List.of(policyArn), role.getAttachedPolicyArns());
        assertEquals(Map.of("theirs", IDENTITY_POLICY), role.getInlinePolicies());
    }
}
