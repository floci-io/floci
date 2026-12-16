package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourcePolicyRequirementsTest {

    private static final String KEY = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";

    @Test
    void theVendoredFileRequiresAKmsKeysPolicyAndNoOther() {
        assertTrue(ResourcePolicyRequirements.requires(KEY));
        assertTrue(ResourcePolicyRequirements.requires(
                "arn:aws-cn:kms:cn-north-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab"));
        assertFalse(ResourcePolicyRequirements.requires("arn:aws:kms:us-east-1:123456789012:alias/app"));
        assertFalse(ResourcePolicyRequirements.requires("arn:aws:s3:::bucket/key"));
        assertFalse(ResourcePolicyRequirements.requires("*"));
        assertFalse(ResourcePolicyRequirements.requires(null));
    }

    @Test
    void theVendoredFileLetsAKmsKeysGrantsAllowAndItsPolicyNotGiveRetireGrant() {
        assertTrue(ResourcePolicyRequirements.grantsAllow(KEY));
        assertFalse(ResourcePolicyRequirements.grantsAllow("arn:aws:kms:us-east-1:123456789012:alias/app"));
        assertFalse(ResourcePolicyRequirements.grantsAllow("*"));
        assertTrue(ResourcePolicyRequirements.grantsAllowIn("kms:RetireGrant"));
        assertFalse(ResourcePolicyRequirements.grantsAllowIn("s3:GetObject"));

        assertFalse(ResourcePolicyRequirements.effectiveIn("kms:RetireGrant", KEY));
        assertFalse(ResourcePolicyRequirements.effectiveIn("KMS:retiregrant", KEY));
        assertTrue(ResourcePolicyRequirements.effectiveIn("kms:RevokeGrant", KEY));
        assertTrue(ResourcePolicyRequirements.effectiveIn("kms:RetireGrant", "*"));
        assertTrue(ResourcePolicyRequirements.effectiveIn(null, KEY));
    }

    @Test
    void aTypeTheRequestResourcesTableGivesNoArnFormatIsRefused() throws IOException {
        String format = "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}";
        Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats = Map.of("kms", Map.of("key",
                new RequestResourceMembers.ArnFormat(format, RequestResourceMembers.pattern(format), false)));

        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"alias\"}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}],"
                        + "\"grants\":[{\"namespace\":\"kms\",\"resourceType\":\"alias\"}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}],"
                        + "\"notEffective\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}]}"), formats));
        ResourcePolicyRequirements.Table table = ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}],"
                        + "\"grants\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}],"
                        + "\"notEffective\":[{\"namespace\":\"kms\",\"resourceType\":\"key\","
                        + "\"action\":\"kms:RetireGrant\"}]}"), formats);
        assertTrue(table.required().getFirst().names(KEY));
        assertTrue(table.granted().getFirst().names(KEY));
        assertTrue(table.notEffective().getFirst().type().names(KEY));
        assertEquals("kms:retiregrant", table.notEffective().getFirst().action());
    }

    private static ByteArrayInputStream json(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
