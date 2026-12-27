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
        assertTrue(ResourcePolicyRequirements.requires("kms:Decrypt", KEY));
        assertTrue(ResourcePolicyRequirements.requires("KMS:decrypt",
                "arn:aws-cn:kms:cn-north-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab"));
        assertFalse(ResourcePolicyRequirements.requires("kms:Decrypt", "arn:aws:kms:us-east-1:123456789012:alias/app"));
        assertFalse(ResourcePolicyRequirements.requires("kms:Decrypt", "arn:aws:s3:::bucket/key"));
        assertFalse(ResourcePolicyRequirements.requires("kms:Decrypt", "*"));
        assertFalse(ResourcePolicyRequirements.requires("kms:Decrypt", null));
        // Another service's action on the key is none of the "all actions (kms:*)" its policy gives.
        assertFalse(ResourcePolicyRequirements.requires("kinesis:StartStreamEncryption", KEY));
        assertFalse(ResourcePolicyRequirements.requires(null, KEY));
    }

    /** The S3 user guide's ACL overview: "Each bucket and object has an ACL attached to it as a subresource." */
    @Test
    void theVendoredFileLetsTheAclOfAnS3BucketOrObjectAllow() {
        assertTrue(ResourcePolicyRequirements.grantsAllow("arn:aws:s3:::bucket"));
        assertTrue(ResourcePolicyRequirements.grantsAllow("arn:aws:s3:::bucket/key"));
        assertTrue(ResourcePolicyRequirements.grantsAllow("arn:aws-cn:s3:::bucket/a/b"));
        assertFalse(ResourcePolicyRequirements.grantsAllow("arn:aws:s3:us-east-1:123456789012:accesspoint/ap"));
        assertTrue(ResourcePolicyRequirements.grantsAllowIn("s3:GetObject"));
    }

    @Test
    void theVendoredFileLetsAKmsKeysGrantsAllowAndItsPolicyNotGiveRetireGrant() {
        assertTrue(ResourcePolicyRequirements.grantsAllow(KEY));
        assertFalse(ResourcePolicyRequirements.grantsAllow("arn:aws:kms:us-east-1:123456789012:alias/app"));
        assertFalse(ResourcePolicyRequirements.grantsAllow("*"));
        assertTrue(ResourcePolicyRequirements.grantsAllowIn("kms:RetireGrant"));
        assertFalse(ResourcePolicyRequirements.grantsAllowIn("sqs:SendMessage"));

        assertFalse(ResourcePolicyRequirements.effectiveIn("kms:RetireGrant", KEY));
        assertFalse(ResourcePolicyRequirements.effectiveIn("KMS:retiregrant", KEY));
        assertTrue(ResourcePolicyRequirements.givenByGrant("kms:RetireGrant"));
        assertTrue(ResourcePolicyRequirements.givenByGrant("KMS:retiregrant"));
        assertFalse(ResourcePolicyRequirements.givenByGrant("kms:RevokeGrant"));
        assertFalse(ResourcePolicyRequirements.givenByGrant(null));
        assertTrue(ResourcePolicyRequirements.effectiveIn("kms:RevokeGrant", KEY));
        assertTrue(ResourcePolicyRequirements.effectiveIn("kms:RetireGrant", "*"));
        assertTrue(ResourcePolicyRequirements.effectiveIn(null, KEY));
    }

    /**
     * The services whose pages say their resources take no resource-based policy give none any action, and an
     * Organizations delegation policy gives only the actions its page lists, so its policy gives no
     * {@code organizations:AcceptHandshake} and is not effective for it.
     */
    @Test
    void theVendoredFileGivesNoPolicyOfAServiceTakingNoneAndOnlyListedActionsOfADelegationPolicy() {
        String document = "arn:aws:ssm:us-east-1:111122223333:document/shared";
        String invitation = "arn:aws:ram:us-east-1:111122223333:resource-share-invitation/1a2b";
        String snapshot = "arn:aws:redshift:us-east-1:111122223333:snapshot:cluster/snap";
        String handshake = "arn:aws:organizations::111122223333:handshake/o-a1b2c3d4e5/invite/h-a1b2c3d4e5";

        assertTrue(ResourcePolicyRequirements.givenByNoPolicy("ssm:CreateAssociation", document));
        assertTrue(ResourcePolicyRequirements.givenByNoPolicy("ram:AcceptResourceShareInvitation", invitation));
        assertTrue(ResourcePolicyRequirements.givenByNoPolicy("redshift:RestoreFromClusterSnapshot", snapshot));
        assertTrue(ResourcePolicyRequirements.givenByNoPolicy("organizations:AcceptHandshake", handshake));
        assertTrue(ResourcePolicyRequirements.givenByNoPolicy("Organizations:declineHandshake", handshake));
        assertFalse(ResourcePolicyRequirements.givenByNoPolicy("organizations:DescribeHandshake", handshake));
        assertFalse(ResourcePolicyRequirements.givenByNoPolicy("kms:Decrypt", KEY));
        assertFalse(ResourcePolicyRequirements.givenByNoPolicy("ecr:DescribeRepositories",
                "arn:aws:ecr:us-east-1:111122223333:repository/app"));
        assertFalse(ResourcePolicyRequirements.givenByNoPolicy("ssm:CreateAssociation", "*"));
        assertFalse(ResourcePolicyRequirements.givenByNoPolicy(null, document));

        assertFalse(ResourcePolicyRequirements.effectiveIn("organizations:AcceptHandshake", handshake));
        assertTrue(ResourcePolicyRequirements.effectiveIn("organizations:DescribeHandshake", handshake));
    }

    /**
     * Aurora DSQL's guide: "Resource-based policies don't restrict access for the root user". Every other service's
     * policy restricts the owner's root as any other principal.
     */
    @Test
    void theVendoredFileLeavesTheOwnersRootUnrestrictedByADsqlClusterPolicyAlone() {
        assertFalse(ResourcePolicyRequirements.restrictsOwnerRoot("arn:aws:dsql:us-east-1:111122223333:cluster/abc"));
        assertTrue(ResourcePolicyRequirements.restrictsOwnerRoot("arn:aws:s3:::bucket"));
        assertTrue(ResourcePolicyRequirements.restrictsOwnerRoot("arn:aws:s3:::bucket/key"));
        assertTrue(ResourcePolicyRequirements.restrictsOwnerRoot(KEY));
        assertTrue(ResourcePolicyRequirements.restrictsOwnerRoot("*"));
    }

    @Test
    void aServiceTheRequestResourcesTableGivesNoArnFormatOfIsRefused() throws IOException {
        String format = "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}";
        Map<String, Map<String, RequestResourceMembers.ArnFormat>> formats = Map.of("kms", Map.of("key",
                new RequestResourceMembers.ArnFormat(format, RequestResourceMembers.pattern(format), false)));
        String required = "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\",\"actions\":\"kms:*\"}],";

        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                required + "\"unsupported\":[{\"namespace\":\"ssm\"}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                required + "\"rootUnrestricted\":[{\"namespace\":\"dsql\"}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                required + "\"givenOnly\":[{\"namespace\":\"kms\",\"actions\":[]}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                required + "\"givenOnly\":[{\"namespace\":\"kms\",\"actions\":[\"s3:GetObject\"]}]}"), formats));
        ResourcePolicyRequirements.Table table = ResourcePolicyRequirements.parse(json(
                required + "\"unsupported\":[{\"namespace\":\"kms\"}],"
                        + "\"givenOnly\":[{\"namespace\":\"kms\",\"actions\":[\"kms:Decrypt\"]}],"
                        + "\"rootUnrestricted\":[{\"namespace\":\"kms\"}]}"), formats);
        assertTrue(ResourcePolicyRequirements.givenByNoPolicy(table, "kms:Decrypt", KEY));
        assertFalse(ResourcePolicyRequirements.givenByNoPolicy(table, "kms:Decrypt", "*"));
        assertFalse(ResourcePolicyRequirements.restrictsOwnerRoot(table, KEY));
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
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\",\"actions\":\"kms:*\"}],"
                        + "\"grants\":[{\"namespace\":\"kms\",\"resourceType\":\"alias\"}]}"), formats));
        assertThrows(IllegalStateException.class, () -> ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\",\"actions\":\"kms:*\"}],"
                        + "\"notEffective\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}]}"), formats));
        ResourcePolicyRequirements.Table table = ResourcePolicyRequirements.parse(json(
                "{\"requirements\":[{\"namespace\":\"kms\",\"resourceType\":\"key\",\"actions\":\"kms:*\"}],"
                        + "\"grants\":[{\"namespace\":\"kms\",\"resourceType\":\"key\"}],"
                        + "\"notEffective\":[{\"namespace\":\"kms\",\"resourceType\":\"key\","
                        + "\"action\":\"kms:RetireGrant\"}]}"), formats);
        assertTrue(table.required().getFirst().type().names(KEY));
        assertTrue(table.granted().getFirst().names(KEY));
        assertTrue(table.notEffective().getFirst().type().names(KEY));
        assertEquals("kms:retiregrant", table.notEffective().getFirst().action());
        assertFalse(table.notEffective().getFirst().givenByGrant());
    }

    private static ByteArrayInputStream json(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
