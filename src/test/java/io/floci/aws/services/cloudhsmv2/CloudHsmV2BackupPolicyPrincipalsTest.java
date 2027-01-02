package io.floci.aws.services.cloudhsmv2;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudhsmv2.model.Backup;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A backup's resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class CloudHsmV2BackupPolicyPrincipalsTest {

    private static final String BACKUP_ID = "backup-kept1234567";
    private static final String BACKUP_ARN = "arn:aws:cloudhsm:" + REGION + ":" + ACCOUNT + ":backup/" + BACKUP_ID;

    @TempDir
    Path dir;

    @Test
    void aBackupPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        AccountAwareStorageBackend<Backup> backups = AccountAwareStorageBackend.inMemory(ACCOUNT);
        Backup backup = new Backup();
        backup.setBackupId(BACKUP_ID);
        backup.setBackupState("READY");
        backups.put(REGION + "::" + BACKUP_ID, backup);
        CloudHsmV2Service service = new CloudHsmV2Service(AccountAwareStorageBackend.inMemory(ACCOUNT), backups, null,
                null, fixture.iam());
        String policy = KeptPrincipalFixture.policy("cloudhsm:RestoreBackup", BACKUP_ARN);
        service.putResourcePolicy(BACKUP_ARN, policy, REGION);
        assertEquals(policy, service.getResourcePolicy(BACKUP_ARN, REGION));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.getResourcePolicy(BACKUP_ARN, REGION));
        assertEquals(Optional.of(kept), service.storedBackupPolicy(BACKUP_ARN));
        assertEquals(kept, service.deleteResourcePolicy(BACKUP_ARN, REGION));
    }
}
