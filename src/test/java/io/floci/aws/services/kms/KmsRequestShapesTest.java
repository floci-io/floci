package io.floci.aws.services.kms;

import io.floci.aws.core.common.ParameterWindows;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The vendored {@code aws/kms-request-shapes.json} gives what botocore's KMS model does: the operations taking
 * {@code DryRun}, the key identifier members each requires, the members KMS refuses an alias in, the key policy names
 * and the integer ranges; and the waiting period KMS's API reference gives ScheduleKeyDeletion.
 */
class KmsRequestShapesTest {

    @Test
    void anOperationTakesDryRunWhereItsRequestHasTheMember() {
        assertTrue(KmsRequestShapes.takes("Encrypt", "DryRun"));
        assertTrue(KmsRequestShapes.takes("RetireGrant", "DryRun"));
        assertFalse(KmsRequestShapes.takes("DescribeKey", "DryRun"));
        assertFalse(KmsRequestShapes.takes("NoSuchOperation", "DryRun"));
    }

    @Test
    void theKeyIdentifierMembersARequestRequiresAreChecked() {
        assertEquals(List.of("KeyId"), KmsRequestShapes.requiredKeyMembers("Encrypt"));
        assertEquals(List.of("DestinationKeyId"), KmsRequestShapes.requiredKeyMembers("ReEncrypt"));
        assertEquals(List.of("TargetKeyId"), KmsRequestShapes.requiredKeyMembers("CreateAlias"));
        // Decrypt's KeyId is optional, and ListKeys takes none.
        assertEquals(List.of(), KmsRequestShapes.requiredKeyMembers("Decrypt"));
        assertEquals(List.of(), KmsRequestShapes.requiredKeyMembers("ListKeys"));
    }

    @Test
    void anAliasIsRefusedWhereTheMemberNamesTheKeyByItsKeyIdOrKeyArnAlone() {
        assertEquals(List.of("KeyId"), KmsRequestShapes.aliasRefused("EnableKey"));
        assertEquals(List.of("KeyId"), KmsRequestShapes.aliasRefused("GetKeyLastUsage"));
        assertEquals(List.of("KeyId"), KmsRequestShapes.aliasRefused("ListAliases"));
        assertEquals(List.of(), KmsRequestShapes.aliasRefused("Encrypt"));
        // CreateAlias and UpdateAlias name their target the same way, but botocore gives them no InvalidArnException,
        // only the NotFoundException of a key ID naming no key.
        assertEquals(List.of(), KmsRequestShapes.aliasRefused("CreateAlias"));
        assertEquals(List.of("TargetKeyId"), KmsRequestShapes.aliasNamesNoKey("CreateAlias"));
        assertEquals(List.of("TargetKeyId"), KmsRequestShapes.aliasNamesNoKey("UpdateAlias"));
        assertEquals(List.of(), KmsRequestShapes.aliasNamesNoKey("EnableKey"));
        assertEquals(List.of(), KmsRequestShapes.aliasNamesNoKey("Encrypt"));
    }

    @Test
    void theKeyPolicyNamesAreTheModelsWithTheOnesPutKeyPolicyCanSet() {
        KmsRequestShapes.PolicyNames get = KmsRequestShapes.policyNames("GetKeyPolicy");
        assertEquals(new KmsRequestShapes.PolicyNames("PolicyName", List.of("default", "AWS_RAM"), "default",
                List.of("default", "AWS_RAM")), get);
        assertEquals(List.of("default"), KmsRequestShapes.policyNames("PutKeyPolicy").settable());
        assertThrows(IllegalStateException.class, () -> KmsRequestShapes.policyNames("Encrypt"));
    }

    @Test
    void theModelsRangeAndTheApiReferencesWindowAreRead() {
        assertEquals(new KmsRequestShapes.Range(1, 365),
                KmsRequestShapes.range("ScheduleKeyDeletion", "PendingWindowInDays"));
        assertEquals(new KmsRequestShapes.Range(1, 1000), KmsRequestShapes.range("ListAliases", "Limit"));
        assertEquals(new ParameterWindows.Window(7, 30, 30),
                KmsRequestShapes.window("ScheduleKeyDeletion", "PendingWindowInDays"));
        assertThrows(IllegalStateException.class, () -> KmsRequestShapes.window("ListAliases", "Limit"));
    }

    @Test
    void theDeveloperGuidesQuotaIsReadForEachOperationItSaysMeetsIt() {
        KmsRequestShapes.Quota aliases = new KmsRequestShapes.Quota("Aliases per KMS key", 50);
        assertEquals(aliases, KmsRequestShapes.quota("CreateAlias"));
        assertEquals(aliases, KmsRequestShapes.quota("UpdateAlias"));
        assertEquals(new KmsRequestShapes.Quota("On-demand rotation", 25), KmsRequestShapes.quota("RotateKeyOnDemand"));
        assertThrows(IllegalStateException.class, () -> KmsRequestShapes.quota("DeleteAlias"));
    }

    @Test
    void everyRangeTheHandlerChecksIsTheModels() {
        // The handler and the service refuse a value outside these, read from the generated shapes.
        assertEquals(new KmsRequestShapes.Range(90, 2560),
                KmsRequestShapes.range("EnableKeyRotation", "RotationPeriodInDays"));
        for (String operation : List.of("GenerateDataKey", "GenerateDataKeyWithoutPlaintext", "GenerateRandom")) {
            assertEquals(new KmsRequestShapes.Range(1, 1024), KmsRequestShapes.range(operation, "NumberOfBytes"));
        }
        for (String operation : List.of("ListAliases", "ListKeyRotations", "ListKeys", "ListResourceTags")) {
            assertEquals(new KmsRequestShapes.Range(1, 1000), KmsRequestShapes.range(operation, "Limit"));
        }
    }

    @Test
    void theModelsPatternOfAStringMemberIsRead() {
        assertEquals("^[\\w+=,.@:/-]+$", KmsRequestShapes.pattern("CreateGrant", "GranteePrincipal"));
        assertEquals("^[\\w+=,.@:/-]+$", KmsRequestShapes.pattern("CreateGrant", "RetiringPrincipal"));
        assertThrows(IllegalStateException.class, () -> KmsRequestShapes.pattern("CreateGrant", "Operations"));
    }

    @Test
    void theDefaultKeyPolicyGivesTheKeysAccountEveryAction() {
        assertEquals("{\"Version\":\"2012-10-17\",\"Id\":\"key-default-1\",\"Statement\":["
                + "{\"Sid\":\"Enable IAM User Permissions\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws-cn:iam::111122223333:root\"},"
                + "\"Action\":\"kms:*\",\"Resource\":\"*\"}]}",
                KmsRequestShapes.defaultKeyPolicy("aws-cn", "111122223333"));
    }
}
