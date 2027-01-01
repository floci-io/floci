package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.RedshiftContainerMocks;
import io.floci.core.docker.DockerHostResolver;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedshiftFinalSnapshotStorageTest {
    private static final String ACCOUNT = "111111111111";

    @TempDir
    Path directory;

    /** The factory the last {@link #fixture} opened: a restart stops it first, as the emulator does. */
    private StorageFactory running;

    @AfterEach
    void stopTheRunningFactory() {
        if (running != null) {
            running.shutdownAll();
        }
    }

    @Test
    void persistentFinalSnapshotAndRetentionSurviveRestartAndRestore() throws Exception {
        Fixture first = fixture();
        seedCluster(first);
        delete(first, "FinalClusterSnapshotRetentionPeriod", "7");

        Fixture restarted = fixture();
        Snapshot snapshot = restarted.service().describeSnapshots("final-backup").getFirst();
        assertEquals("ra3.xlplus", snapshot.getNodeType());
        assertEquals(7, snapshot.getManualSnapshotRetentionPeriod());
        assertEquals("backup contents", Files.readString(Path.of(snapshot.getSqlDump())));
        assertTrue(restarted.service().describeClusters(null).isEmpty());
        Cluster restored = restarted.service().restoreFromClusterSnapshot("restored", "final-backup");
        assertEquals("ra3.xlplus", restored.getNodeType());
        verify(restarted.manager()).restoreSnapshot(ACCOUNT, "restored", "admin", Path.of(snapshot.getSqlDump()));
    }

    // Catches: a run in memory that writes over or deletes the dump another run kept, or that no longer reads a seed's.
    @Test
    void aRunInMemoryReadsTheDumpAnotherRunKeptAndLeavesIt() throws Exception {
        Fixture first = fixture();
        seedCluster(first);
        delete(first);
        Path kept = Path.of(first.service().describeSnapshots("final-backup").getFirst().getSqlDump());
        Files.writeString(kept, "kept contents");

        Fixture memory = fixture("memory");
        memory.service().restoreFromClusterSnapshot("restored", "final-backup");
        verify(memory.manager()).restoreSnapshot(ACCOUNT, "restored", "admin", kept);
        memory.service().deleteSnapshot("final-backup");
        assertEquals("kept contents", Files.readString(kept));
        seedCluster(memory);
        delete(memory);
        Path own = Path.of(memory.service().describeSnapshots("final-backup").getFirst().getSqlDump());
        assertEquals("backup contents", Files.readString(own));
        memory.service().deleteSnapshot("final-backup");

        assertFalse(Files.exists(own));
        assertEquals("kept contents", Files.readString(kept));
    }

    @Test
    void actualPersistentCommitFailurePreservesClusterAndRejectsSnapshot() throws Exception {
        Fixture fixture = fixture();
        seedCluster(fixture);
        Path snapshotFile = directory.resolve("redshift-snapshots.json");
        Files.createDirectory(snapshotFile);
        Files.writeString(snapshotFile.resolve("block-replacement"), "keep");

        assertThrows(AwsException.class, () -> delete(fixture));

        assertEquals("available", fixture.service().describeClusters("final-cluster").getFirst().getClusterStatus());
        assertTrue(fixture.service().getSnapshot("final-backup").isEmpty());
        assertFalse(Files.exists(directory.resolve("redshift-dumps").resolve(ACCOUNT).resolve("final-backup.sql")));
        verifyNoInteractions(fixture.proxy());
        verify(fixture.manager(), never()).stop(anyString(), anyString());
        assertTrue(Files.readString(directory.resolve("redshift-clusters.json")).contains("final-cluster"));
    }

    @Test
    void failedDumpRemovesPartialOutputAndPreservesOriginalFailure() {
        Fixture fixture = fixture();
        seedCluster(fixture);
        AwsException original = new AwsException("InternalFailure", "dump failed", 500);
        doAnswer(invocation -> {
            Files.writeString(invocation.getArgument(3, Path.class), "partial dump");
            throw original;
        }).when(fixture.manager()).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));

        assertSame(original, assertThrows(AwsException.class, () -> delete(fixture)));
        assertFalse(Files.exists(directory.resolve("redshift-dumps").resolve(ACCOUNT).resolve("final-backup.sql")));
        assertTrue(fixture.service().getSnapshot("final-backup").isEmpty());
        verifyNoInteractions(fixture.proxy());
    }

    @Test
    void failedCleanupIsSuppressedOnTheOriginalDumpFailure() {
        Fixture fixture = fixture();
        seedCluster(fixture);
        AwsException original = new AwsException("InternalFailure", "dump failed", 500);
        doAnswer(invocation -> {
            Path output = invocation.getArgument(3, Path.class);
            Files.createDirectory(output);
            Files.writeString(output.resolve("block-cleanup"), "partial output");
            throw original;
        }).when(fixture.manager()).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));

        assertSame(original, assertThrows(AwsException.class, () -> delete(fixture)));
        assertEquals(1, original.getSuppressed().length);
        assertTrue(fixture.service().getSnapshot("final-backup").isEmpty());
        verifyNoInteractions(fixture.proxy());
    }

    @Test
    void deleteClusterRetryAfterProxyStopFailureReusesFinalSnapshotIdentifier() {
        Fixture fixture = fixture();
        seedCluster(fixture);
        doThrow(new IllegalStateException("proxy stop failed")).doNothing()
                .when(fixture.proxy()).stopProxy(anyString());

        assertThrows(AwsException.class, () -> delete(fixture));
        assertEquals("available", fixture.service().describeClusters("final-cluster").getFirst().getClusterStatus());

        assertDoesNotThrow(() -> delete(fixture));
        assertTrue(fixture.service().describeClusters(null).isEmpty());
    }

    @Test
    void deleteClusterKeepsFinalSnapshotWhenContainerTeardownFails() {
        Fixture fixture = fixture();
        seedCluster(fixture);
        doThrow(new IllegalStateException("container removal failed"))
                .when(fixture.manager()).stop(anyString(), anyString());

        assertThrows(IllegalStateException.class, () -> delete(fixture));

        assertTrue(fixture.service().getSnapshot("final-backup").isPresent());
        assertTrue(Files.exists(directory.resolve("redshift-dumps").resolve(ACCOUNT).resolve("final-backup.sql")));
    }

    @Test
    void deleteClusterAttachesFinalSnapshotCleanupFailureToTheProxyStopFailure() {
        Fixture fixture = fixture();
        seedCluster(fixture);
        IllegalStateException proxyFailure = new IllegalStateException("proxy stop failed");
        doAnswer(invocation -> {
            fixture.service().deleteSnapshot("final-backup");
            throw proxyFailure;
        }).when(fixture.proxy()).stopProxy(anyString());

        AwsException failure = assertThrows(AwsException.class, () -> delete(fixture));

        assertEquals("InternalFailure", failure.getErrorCode());
        assertEquals(1, failure.getSuppressed().length);
        assertInstanceOf(AwsException.class, failure.getSuppressed()[0]);
        assertEquals("ClusterSnapshotNotFound", ((AwsException) failure.getSuppressed()[0]).getErrorCode());
    }

    private Fixture fixture() {
        return fixture("persistent");
    }

    private Fixture fixture(String mode) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().memory().loadOnStart()).thenReturn(true);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().redshift().proxyBasePort()).thenReturn(7100);
        when(config.services().redshift().proxyMaxPort()).thenReturn(7199);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("redshift")).thenReturn(mode);
        if (running != null) {
            running.shutdownAll();
        }
        StorageFactory factory = new StorageFactory(config, access);
        running = factory;
        RedshiftContainerManager manager = mock(RedshiftContainerManager.class);
        when(manager.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("container", "restored", "localhost", 5432));
        RedshiftContainerMocks.writeSnapshotDumps(manager, "backup contents");
        RedshiftProxyManager proxy = mock(RedshiftProxyManager.class);
        DockerHostResolver dockerHost = mock(DockerHostResolver.class);
        when(dockerHost.resolve()).thenReturn("localhost");
        RedshiftService service = new RedshiftService(factory, manager, config,
                new RegionResolver("us-east-1", ACCOUNT), proxy, dockerHost, new RedshiftCredentialBroker(), null,
                JacksonConfig.jsonMapper(), null, null, null, null, null, null, null, null, null, access);
        return new Fixture(service, manager, proxy, config, factory);
    }

    private static void seedCluster(Fixture fixture) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("final-cluster");
        cluster.setNodeType("ra3.xlplus");
        cluster.setClusterStatus("available");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("secret-pw");
        AccountAwareStorageBackend<Cluster> clusters = fixture.factory().create("redshift", "redshift-clusters.json",
                new TypeReference<Map<String, Cluster>>() { });
        clusters.put("final-cluster", cluster);
    }

    private static void delete(Fixture fixture, String... options) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("ClusterIdentifier", "final-cluster");
        params.putSingle("FinalClusterSnapshotIdentifier", "final-backup");
        for (int index = 0; index < options.length; index += 2) {
            params.putSingle(options[index], options[index + 1]);
        }
        new RedshiftQueryHandlerBuilder().service(fixture.service()).config(fixture.config())
                .regionResolver(new RegionResolver("us-east-1", ACCOUNT)).build()
                .handle("DeleteCluster", params);
    }

    private record Fixture(RedshiftService service, RedshiftContainerManager manager, RedshiftProxyManager proxy,
                           EmulatorConfig config, StorageFactory factory) { }
}
