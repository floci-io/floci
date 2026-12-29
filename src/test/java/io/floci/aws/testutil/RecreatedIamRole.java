package io.floci.aws.testutil;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A role someone deletes and creates again under the same name, with a managed and an inline policy of
 * its own, for tests that check a stack acts on the role its name names: AWS's handlers are given the
 * schema's primaryIdentifier (RoleName) only.
 */
public record RecreatedIamRole(IamService iam, String roleName, String roleId, String policyArn) {

    private static final String TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    /** Replaces the role named {@code roleName}, which has no inline policies. */
    public static RecreatedIamRole replace(IamService iam, String roleName) {
        for (String policyArn : List.copyOf(iam.getRole(roleName).getAttachedPolicyArns())) {
            iam.detachRolePolicy(roleName, policyArn);
        }
        iam.deleteRole(roleName);
        IamRole role = iam.createRole(roleName, "/", TRUST, "another", 3600, Map.of(), null);
        String policyArn = iam.createPolicy("theirs", "/", null, POLICY, Map.of()).getArn();
        iam.attachRolePolicy(roleName, policyArn);
        iam.putRolePolicy(roleName, "theirs", POLICY);
        return new RecreatedIamRole(iam, roleName, role.getRoleId(), policyArn);
    }

    /** The new role is gone, and its managed policy, detached from it, is still there. */
    public void assertDeleted() {
        assertEquals("NoSuchEntity", assertThrows(AwsException.class, () -> iam.getRole(roleName)).getErrorCode());
        assertEquals(0, iam.getPolicy(policyArn).getAttachmentCount());
    }

    public void assertUntouched() {
        IamRole role = iam.getRole(roleName);
        assertEquals(roleId, role.getRoleId());
        assertEquals(List.of(policyArn), role.getAttachedPolicyArns());
        assertEquals(Map.of("theirs", POLICY), role.getInlinePolicies());
    }
}
