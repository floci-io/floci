package io.floci.aws.testutil;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamUser;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A user someone deletes and creates again under the same name, with a managed and an inline policy, a
 * group, an access key and a console password of its own, for tests that check a stack leaves the new
 * user as it is.
 */
public record RecreatedIamUser(IamService iam, String userName, String userId, String policyArn,
                               String accessKeyId) {

    /** Replaces the user named {@code userName}, which has at most managed policies. */
    public static RecreatedIamUser replace(IamService iam, String userName) {
        for (String policyArn : List.copyOf(iam.getUser(userName).getAttachedPolicyArns())) {
            iam.detachUserPolicy(userName, policyArn);
        }
        iam.deleteUser(userName);
        IamUser user = iam.createUser(userName, "/");
        String policyArn = iam.createPolicy("theirs", "/", null, IDENTITY_POLICY, Map.of()).getArn();
        iam.attachUserPolicy(userName, policyArn);
        iam.putUserPolicy(userName, "theirs", IDENTITY_POLICY);
        iam.createGroup("theirs", "/");
        iam.addUserToGroup("theirs", userName);
        AccessKey key = iam.createAccessKey(userName);
        iam.createLoginProfile(userName, "a-Password-1", false);
        return new RecreatedIamUser(iam, userName, user.getUserId(), policyArn, key.getAccessKeyId());
    }

    public void assertUntouched() {
        IamUser user = iam.getUser(userName);
        assertEquals(userId, user.getUserId());
        assertEquals(List.of(policyArn), user.getAttachedPolicyArns());
        assertEquals(Map.of("theirs", IDENTITY_POLICY), user.getInlinePolicies());
        assertEquals(List.of("theirs"), user.getGroupNames());
        assertEquals(List.of(userName), iam.getGroup("theirs").getUserNames());
        assertEquals(List.of(accessKeyId),
                iam.listAccessKeys(userName).stream().map(AccessKey::getAccessKeyId).toList());
        assertEquals(userName, iam.getLoginProfile(userName).getUserName());
    }
}
