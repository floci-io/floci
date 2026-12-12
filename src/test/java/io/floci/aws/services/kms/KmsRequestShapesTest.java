package io.floci.aws.services.kms;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The vendored {@code aws/kms-request-shapes.json} gives what botocore's KMS model does: the operations taking
 * {@code DryRun}, the key identifier members each requires, and the members KMS refuses an alias in.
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
        // CreateAlias names its target the same way, but botocore gives it no InvalidArnException.
        assertEquals(List.of(), KmsRequestShapes.aliasRefused("CreateAlias"));
    }
}
