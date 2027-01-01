package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Totp;
import io.floci.aws.services.iam.model.VirtualMfaDevice;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.iam.InlinePolicyTestHelper.policyWithNonWhitespaceLength;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What IAM answers a request past one of its quotas or limits, as AWS's evaluation suite and AWS's emulator give it in
 * the vendored {@code iam-quota-refusals.json}.
 */
class IamQuotaRefusalsTest {

    private static final String THUMBPRINT = "9e99a48a9960b14926bb7f3b02e22da2b0ab7280";

    private IamService iam;

    @BeforeEach
    void setUp() {
        iam = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, null);
    }

    private static void assertRefused(String code, int status, String message, Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals(code, refused.getErrorCode());
        assertEquals(status, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void aQuotaIsWordedWithTheLimitTheSourcesGiveIt() {
        assertEquals(2, IamQuotaRefusals.limit("AccessKeysPerUser"));
        AwsException refused = IamQuotaRefusals.exceeded("CreateAccessKey", "AccessKeysPerUser");
        assertEquals("LimitExceeded", refused.getErrorCode());
        assertEquals(409, refused.getHttpStatus());
        assertEquals("Cannot exceed quota for AccessKeysPerUser: 2", refused.getMessage());
    }

    @Test
    void aQuotaNoSourceAnswersForTheOperationIsRefused() {
        // A suite test verifying the message calls CreateUser too, but the emulator pins the quota to CreateAccessKey.
        assertThrows(IllegalStateException.class, () -> IamQuotaRefusals.exceeded("CreateUser", "AccessKeysPerUser"));
        assertThrows(IllegalStateException.class, () -> IamQuotaRefusals.exceeded("GetUser",
                "ContextSpecificCredentialsPerUserPerContext"));
        assertThrows(IllegalStateException.class, () -> IamQuotaRefusals.limit("NoSuchQuota"));
    }

    @Test
    void aLimitTheSuiteDoesNotVerifyOrGivenOtherValuesIsRefused() {
        // The emulator's own refusal of a key upload is no answer the suite verifies AWS gives.
        assertThrows(IllegalStateException.class, () -> IamQuotaRefusals.limitExceeded("UploadSSHPublicKey"));
        assertThrows(IllegalStateException.class, () -> IamQuotaRefusals.limitExceeded("AddUserToGroup"));
        assertThrows(IllegalStateException.class, () -> IamQuotaRefusals.limitExceeded("TagUser", "extra"));
    }

    @Test
    void thumbprintsPastTheQuotaAreALimitOnCreateAndInvalidInputOnUpdate() {
        List<String> six = Collections.nCopies(6, THUMBPRINT);
        String message = "Cannot exceed quota for ThumbprintsPerOpenIdConnectProvider: 5";
        assertRefused("LimitExceeded", 409, message, () -> iam.createOpenIDConnectProvider(
                "https://oidc.example.com/six", List.of(), six, Map.of()));
        String arn = iam.createOpenIDConnectProvider("https://oidc.example.com/one", List.of(), List.of(THUMBPRINT),
                Map.of()).getArn();
        assertRefused("InvalidInput", 400, message, () -> iam.updateOpenIDConnectProviderThumbprint(arn, six));
    }

    @Test
    void serviceCredentialsPastTheQuotaNameTheQuotaTheSuiteVerifies() {
        iam.createUser("U", "/");
        iam.createServiceSpecificCredential("U", "codecommit.amazonaws.com", null);
        iam.createServiceSpecificCredential("U", "codecommit.amazonaws.com", null);
        assertRefused("LimitExceeded", 409, "Cannot exceed quota for ContextSpecificCredentialsPerUserPerContext: 2",
                () -> iam.createServiceSpecificCredential("U", "codecommit.amazonaws.com", null));
    }

    @Test
    void mfaDevicesPastTheQuotaAreWordedWithNoLimit() {
        iam.createUser("U", "/");
        for (int i = 0; i < 8; i++) {
            enable("U", iam.createVirtualMfaDevice("device" + i, "/", Map.of()));
        }
        VirtualMfaDevice ninth = iam.createVirtualMfaDevice("device8", "/", Map.of());
        assertRefused("LimitExceeded", 409, "Cannot exceed quota limit for MFADevicesPerUser",
                () -> enable("U", ninth));
    }

    private void enable(String user, VirtualMfaDevice device) {
        long step = Totp.stepAt(Instant.now());
        iam.enableMfaDevice(user, device.getSerialNumber(), Totp.codeAt(device.getBase32Seed(), step - 1),
                Totp.codeAt(device.getBase32Seed(), step));
    }

    @Test
    void tagsPastTheLimitAreWordedAsTheSuiteVerifies() {
        iam.createUser("U", "/");
        iam.tagUser("U", tags(0, 30));
        assertRefused("LimitExceeded", 409, "The number of tags has reached the maximum limit.",
                () -> iam.tagUser("U", tags(30, 60)));
        assertEquals(30, iam.getUser("U").getTags().size());
    }

    private static Map<String, String> tags(int from, int to) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = from; i < to; i++) {
            tags.put("key" + i, "value");
        }
        return tags;
    }

    @Test
    void aSixthPolicyVersionIsWordedAsTheSuiteVerifies() {
        String arn = iam.createPolicy("P", "/", null, IDENTITY_POLICY, null).getArn();
        for (int i = 0; i < 4; i++) {
            iam.createPolicyVersion(arn, IDENTITY_POLICY, false);
        }
        assertRefused("LimitExceeded", 409, "A managed policy can have up to 5 versions. Before you create a new "
                + "version, you must delete an existing version.", () -> iam.createPolicyVersion(arn,
                IDENTITY_POLICY, false));
    }

    @Test
    void inlinePoliciesPastTheirSizeNameTheEntityByItsKind() {
        iam.createUser("U", "/");
        iam.createGroup("G", "/");
        iam.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        assertRefused("LimitExceeded", 409, "Maximum policy size of 2048 bytes exceeded for user U",
                () -> iam.putUserPolicy("U", "p", policyWithNonWhitespaceLength(2_049)));
        assertRefused("LimitExceeded", 409, "Maximum policy size of 5120 bytes exceeded for group G",
                () -> iam.putGroupPolicy("G", "p", policyWithNonWhitespaceLength(5_121)));
        assertRefused("LimitExceeded", 409, "Maximum policy size of 10240 bytes exceeded for role R",
                () -> iam.putRolePolicy("R", "p", policyWithNonWhitespaceLength(10_241)));
    }

    @Test
    void anUndoneInlinePolicyPastItsSizeNamesTheEntityByItsKindToo() {
        iam.createUser("U", "/");
        String small = policyWithNonWhitespaceLength(500);
        iam.putUserPolicy("U", "p", small);
        IamService.StoredInlinePolicyChange change =
                new IamService.StoredInlinePolicyChange(policyWithNonWhitespaceLength(2_049), small, 0, false);
        assertRefused("LimitExceeded", 409, "Maximum policy size of 2048 bytes exceeded for user U",
                () -> iam.undoInlinePolicyChange("User", "U", "p", change));
        assertEquals(small, iam.getUserPolicy("U", "p"));
    }

    @Test
    void anEleventhGroupIsRefusedAndAGroupAlreadyHeldTakesNoMoreRoom() {
        iam.createUser("U", "/");
        for (int i = 0; i < 11; i++) {
            iam.createGroup("G" + i, "/");
        }
        for (int i = 0; i < 10; i++) {
            iam.addUserToGroup("G" + i, "U");
        }
        iam.addUserToGroup("G0", "U");
        assertRefused("LimitExceeded", 409, "The maximum number of groups per user is exceeded for user: U.",
                () -> iam.addUserToGroup("G10", "U"));
        assertEquals(10, iam.listGroupsForUser("U").size());
    }
}
