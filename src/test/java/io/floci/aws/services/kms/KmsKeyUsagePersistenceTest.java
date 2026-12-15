package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeyLastUse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A KMS key's recorded last use, kept in a journaled store of its own, under {@code persistent} mode. */
class KmsKeyUsagePersistenceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @TempDir
    Path tempDir;

    /**
     * A key's last use, and the rest of the record GetKeyLastUsage gives it, survive a restart, so the days a policy
     * reads from it go on from the use and the key's tracking start, not from the restart.
     */
    @Test
    void aKeysLastUseSurvivesARestart() {
        StorageFactory firstFactory = persistentFactory();
        KmsService first = new KmsService(firstFactory, new RegionResolver(REGION, ACCOUNT));
        KmsKey key = first.createKey("persisted use", REGION);
        first.encrypt(key.getKeyId(), "a".getBytes(StandardCharsets.UTF_8), REGION);
        Map<String, String> record = first.keyRecord(key.getArn());
        assertEquals("Encrypt", record.get("KeyLastUsage.Operation"));
        KmsKeyLastUse use = first.getKeyLastUsage(key.getKeyId(), REGION).lastUse();
        assertNotNull(use.getKmsRequestId());
        assertNotNull(use.getCloudTrailEventId());
        firstFactory.shutdownAll();

        StorageFactory secondFactory = persistentFactory();
        KmsService reopened = new KmsService(secondFactory, new RegionResolver(REGION, ACCOUNT));
        assertEquals(record, reopened.keyRecord(key.getArn()));
        KmsKeyLastUse reread = reopened.getKeyLastUsage(key.getKeyId(), REGION).lastUse();
        assertEquals(use.getKmsRequestId(), reread.getKmsRequestId());
        assertEquals(use.getCloudTrailEventId(), reread.getCloudTrailEventId());
        secondFactory.shutdownAll();
    }

    private StorageFactory persistentFactory() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.storage().persistentPath()).thenReturn(tempDir.toString());
        // No compaction runs during the test: the reopened store reads the use back from its journal.
        when(config.storage().wal().compactionIntervalMs()).thenReturn(3_600_000L);
        ServiceConfigAccess serviceConfigAccess = mock(ServiceConfigAccess.class);
        when(serviceConfigAccess.storageMode(anyString())).thenReturn("persistent");
        return new StorageFactory(config, serviceConfigAccess);
    }
}
