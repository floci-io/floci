package io.floci.aws.services.backup;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupVaultLockServiceTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String VAULT = "compliance-vault";
    private static final Duration GRACE_PERIOD = Duration.ofDays(3);

    private final ManualClock clock = new ManualClock(Instant.parse("2026-01-01T00:00:00Z"));
    private BackupService service;

    @BeforeEach
    void lockVault() {
        service = new BackupService(new InMemoryStorageFactory(ACCOUNT),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(), mock(SnsService.class), clock);
        service.createBackupVault(VAULT, null, null, Map.of(), REGION);
        service.putBackupVaultLockConfiguration(VAULT, REGION, 7L, 30L, GRACE_PERIOD.toDays());
    }

    @AfterEach
    void stopService() {
        service.shutdown();
    }

    @Test
    void complianceLockCanBeUpdatedJustBeforeTheLockDate() {
        clock.advance(GRACE_PERIOD.minusMillis(1));
        service.putBackupVaultLockConfiguration(VAULT, REGION, 14L, 60L, GRACE_PERIOD.toDays());

        BackupVault vault = service.describeBackupVault(VAULT, REGION);
        assertTrue(vault.isLocked());
        assertEquals(14L, vault.getMinRetentionDays());
        assertEquals(60L, vault.getMaxRetentionDays());
    }

    @Test
    void complianceLockCanBeRemovedJustBeforeTheLockDate() {
        clock.advance(GRACE_PERIOD.minusMillis(1));
        service.deleteBackupVaultLockConfiguration(VAULT, REGION);

        BackupVault vault = service.describeBackupVault(VAULT, REGION);
        assertFalse(vault.isLocked());
        assertNull(vault.getLockDate());
    }

    @Test
    void complianceLockRejectsChangesAndDeletionAtTheLockDate() {
        clock.advance(GRACE_PERIOD);
        long lockDate = clock.instant().getEpochSecond();
        assertEquals(lockDate, service.describeBackupVault(VAULT, REGION).getLockDate());

        AwsException update = assertThrows(AwsException.class,
                () -> service.putBackupVaultLockConfiguration(VAULT, REGION, 14L, 60L, GRACE_PERIOD.toDays()));
        assertEquals("InvalidRequestException", update.getErrorCode());
        AwsException deletion = assertThrows(AwsException.class,
                () -> service.deleteBackupVaultLockConfiguration(VAULT, REGION));
        assertEquals("InvalidRequestException", deletion.getErrorCode());

        BackupVault vault = service.describeBackupVault(VAULT, REGION);
        assertTrue(vault.isLocked());
        assertEquals(lockDate, vault.getLockDate());
        assertEquals(7L, vault.getMinRetentionDays());
        assertEquals(30L, vault.getMaxRetentionDays());
    }
}
