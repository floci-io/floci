package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Ec2EbsEncryptionServiceTest {

    private Ec2EbsEncryptionService service;

    @BeforeEach
    void setUp() {
        service = new Ec2EbsEncryptionService(new InMemoryStorage<>());
    }

    @Test
    void encryptionByDefaultIsDisabledInitially() {
        assertFalse(service.getEbsEncryptionByDefault("us-east-1"));
    }

    @Test
    void enableAndDisableEncryptionByDefault() {
        assertTrue(service.enableEbsEncryptionByDefault("us-east-1"));
        assertTrue(service.getEbsEncryptionByDefault("us-east-1"));

        assertFalse(service.disableEbsEncryptionByDefault("us-east-1"));
        assertFalse(service.getEbsEncryptionByDefault("us-east-1"));
    }

    @Test
    void encryptionByDefaultIsRegionScoped() {
        service.enableEbsEncryptionByDefault("us-east-1");
        assertTrue(service.getEbsEncryptionByDefault("us-east-1"));
        assertFalse(service.getEbsEncryptionByDefault("eu-west-1"));
    }

    @Test
    void defaultKmsKeyIdIsAwsManagedAlias() {
        assertEquals("alias/aws/ebs", service.getEbsDefaultKmsKeyId("us-east-1"));
    }

    @Test
    void modifyAndResetDefaultKmsKeyId() {
        String keyArn = "arn:aws:kms:us-east-1:111122223333:key/12345678-1234-1234-1234-123456789012";
        assertEquals(keyArn, service.modifyEbsDefaultKmsKeyId("us-east-1", keyArn));
        assertEquals(keyArn, service.getEbsDefaultKmsKeyId("us-east-1"));
        // The custom key applies only to the region it was set in.
        assertEquals("alias/aws/ebs", service.getEbsDefaultKmsKeyId("eu-west-1"));

        assertEquals("alias/aws/ebs", service.resetEbsDefaultKmsKeyId("us-east-1"));
        assertEquals("alias/aws/ebs", service.getEbsDefaultKmsKeyId("us-east-1"));
    }

    @Test
    void modifyDefaultKmsKeyIdRequiresKey() {
        assertThrows(AwsException.class, () -> service.modifyEbsDefaultKmsKeyId("us-east-1", null));
        assertThrows(AwsException.class, () -> service.modifyEbsDefaultKmsKeyId("us-east-1", " "));
    }

    /**
     * A check of the volumes a request will make reads the account's defaults without moving a setting stored before
     * accounts, and the defaults every account starts with where it holds none.
     */
    @Test
    void heldDefaultsAreReadInPlace() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("us-east-1|enabled", "true");
        raw.put("us-east-1|kmsKeyId", "alias/legacy");
        Ec2EbsEncryptionService held = new Ec2EbsEncryptionService(
                new AccountAwareStorageBackend<>(raw, null, "000000000000"));
        String before = String.valueOf(raw.keys());

        assertEquals(new Ec2EbsEncryptionService.EbsDefaults(true, "alias/legacy"),
                held.heldEbsDefaults("000000000000", "us-east-1"));
        assertEquals(new Ec2EbsEncryptionService.EbsDefaults(false, Ec2EbsEncryptionService.AWS_MANAGED_KEY_ALIAS),
                held.heldEbsDefaults("000000000000", "eu-west-1"));
        assertEquals(before, String.valueOf(raw.keys()));
    }
}
