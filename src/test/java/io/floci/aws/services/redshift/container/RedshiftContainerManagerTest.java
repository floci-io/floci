package io.floci.aws.services.redshift.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.core.docker.ContainerDetector;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftContainerManagerTest {

    @Test
    void pauseStopsButNeverRemovesTheDataBearingContainer() {
        StopContainerCmd command = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd("floci-aws-redshift-" + ACCOUNT_ID + "-warehouse"))
                .thenReturn(command);
        manager.pause(ACCOUNT_ID, "warehouse");
        verify(command).withTimeout(30);
        verify(command).exec();
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
    }

    @Test
    void pausePropagatesDockerFailure() {
        StopContainerCmd command = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd(anyString())).thenReturn(command);
        doThrow(new IllegalStateException("daemon unavailable")).when(command).exec();
        assertThrows(IllegalStateException.class, () -> manager.pause(ACCOUNT_ID, "warehouse"));
    }

    @Test
    void resumeNeverReplacesAMissingContainerWithAnEmptyDatabase() {
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.empty());
        assertThrows(AwsException.class, () -> manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev"));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void resumeAdoptsTheSameContainerAndRefreshesItsBackendEndpoint() {
        Container existing = mock(Container.class);
        when(existing.getId()).thenReturn("original");
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(existing));
        when(lifecycleManager.adopt(eq("original"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("original", Map.of(5432, new EndpointInfo("new-host", 5433))));

        RedshiftContainerHandle handle = manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev");

        assertEquals("original", handle.getContainerId());
        assertEquals("new-host", handle.getHost());
        assertEquals(5433, handle.getPort());
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"adopt", "readiness", "proxy"})
    void startupRollbackPreservesAdoptedDataAndExplicitStopStillRemovesIt(String failureStage) throws IOException {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-survivor";
        Container existing = mock(Container.class);
        when(existing.getId()).thenReturn("cont-survivor");
        when(lifecycleManager.findByName(name)).thenReturn(Optional.of(existing));
        Closeable stream = mock(Closeable.class);
        if ("adopt".equals(failureStage)) {
            when(lifecycleManager.adopt(eq("cont-survivor"), any(), any()))
                    .thenThrow(new IllegalStateException("adoption failed"));
            assertThrows(IllegalStateException.class,
                    () -> manager.adoptOrStart(ACCOUNT_ID, "survivor", "admin", "pass"));
        } else {
            when(lifecycleManager.adopt(eq("cont-survivor"), any(), any())).thenReturn(
                    new ContainerInfo("cont-survivor", Map.of(5432, new EndpointInfo("localhost", 5432))));
            when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(stream);
            if ("readiness".equals(failureStage)) {
                when(dockerClient.execCreateCmd(anyString())).thenThrow(new IllegalStateException("not ready"));
                Thread.currentThread().interrupt();
                try {
                    assertThrows(IllegalStateException.class,
                            () -> manager.adoptOrStart(ACCOUNT_ID, "survivor", "admin", "pass"));
                } finally {
                    Thread.interrupted();
                }
            } else {
                manager.adoptOrStart(ACCOUNT_ID, "survivor", "admin", "pass");
            }
        }

        manager.rollbackStartup(ACCOUNT_ID, "survivor");
        manager.rollbackStartup(ACCOUNT_ID, "survivor");

        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
        assertTrue(manager.getContainer(ACCOUNT_ID, "survivor").isEmpty());
        if (!"adopt".equals(failureStage)) {
            verify(stream).close();
        }
        manager.stop(ACCOUNT_ID, "survivor");
        verify(lifecycleManager).removeIfExistsStrict("cont-survivor", true);
    }


    private ContainerBuilder containerBuilder;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerLogStreamer logStreamer;
    private ContainerDetector containerDetector;
    private EmulatorConfig config;
    private DockerClient dockerClient;
    private RedshiftContainerManager manager;

    @BeforeEach
    void setUp() {
        containerBuilder = mock(ContainerBuilder.class);
        // Echoes its input, so a test sees which network the manager asked to resolve.
        when(containerBuilder.resolveDockerNetwork(any())).thenAnswer(inv -> inv.<Optional<String>>getArgument(0).map(n -> "resolved:" + n));
        lifecycleManager = mock(ContainerLifecycleManager.class);
        logStreamer = mock(ContainerLogStreamer.class);
        containerDetector = mock(ContainerDetector.class);
        config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        dockerClient = mock(DockerClient.class);

        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(config.services().redshift().imageVersion()).thenReturn("postgres:16-alpine");
        when(config.services().redshift().dockerNetwork()).thenReturn(Optional.empty());
        when(config.defaultRegion()).thenReturn("us-east-1");

        // Default mock for execCreateCmd/execStartCmd/inspectExecCmd to make waitForReady succeed instantly
        ExecCreateCmd defaultCreateCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse defaultCreateResponse = mock(ExecCreateCmdResponse.class);
        when(defaultCreateResponse.getId()).thenReturn("exec-default");
        when(defaultCreateCmd.exec()).thenReturn(defaultCreateResponse);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(defaultCreateCmd);

        ExecStartCmd defaultStartCmd = mock(ExecStartCmd.class);
        when(defaultStartCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd(anyString())).thenReturn(defaultStartCmd);

        InspectExecCmd defaultInspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse defaultInspectResponse = mock(InspectExecResponse.class);
        when(defaultInspectResponse.getExitCodeLong()).thenReturn(0L);
        when(defaultInspectCmd.exec()).thenReturn(defaultInspectResponse);
        when(dockerClient.inspectExecCmd(anyString())).thenReturn(defaultInspectCmd);

        CopyArchiveToContainerCmd defaultCopyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(defaultCopyCmd);

        manager = new RedshiftContainerManager(
                containerBuilder,
                lifecycleManager,
                logStreamer,
                containerDetector,
                config
        );
    }

    private static final String ACCOUNT_ID = "111111111111";

    @Test
    void takeSnapshotContainerNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.takeSnapshot(ACCOUNT_ID, "non-existent-cluster", "admin", "dev", Path.of("dummy.sql")));
        assertEquals("ClusterNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void restoreSnapshotContainerNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.restoreSnapshot(ACCOUNT_ID, "non-existent-cluster", "admin", "dev", Path.of("dummy.sql")));
        assertEquals("ClusterNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void createSnapshotNullCluster() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.createSnapshot(ACCOUNT_ID, null, Path.of("dummy.sql")));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void restoreSnapshotNullCluster() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.restoreSnapshot(ACCOUNT_ID, (Cluster) null, Path.of("dummy.sql")));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    // Catches: a Redshift cluster's container without its io.floci.service label, which leaves it outside
    // floci.docker.service-max-containers.redshift and its InsufficientClusterCapacity error.
    @Test
    void theClusterContainerCarriesTheRedshiftServiceLabel() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        verify(specBuilder).withLabels(argThat(labels -> "redshift".equals(labels.get("io.floci.service"))
                && "test-cluster".equals(labels.get("io.floci.resource-id"))));
    }

    @Test
    void takeSnapshotSuccess() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handle);
        assertEquals("cont-123", handle.getContainerId());
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isPresent());

        // Mock docker exec for pg_dump
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-1");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-1")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectCmd);

        // mock copyArchiveFromContainerCmd
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class, Mockito.RETURNS_SELF);
        byte[] tarBytes = "-- PostgreSQL dump\nCREATE TABLE foo (id int);\n".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bos)) {
            TarArchiveEntry entry = new TarArchiveEntry("dump.sql");
            entry.setSize(tarBytes.length);
            tar.putArchiveEntry(entry);
            tar.write(tarBytes);
            tar.closeArchiveEntry();
        }
        when(copyCmd.exec()).thenReturn(new ByteArrayInputStream(bos.toByteArray()));
        when(dockerClient.copyArchiveFromContainerCmd("cont-123", "/tmp/dump.sql")).thenReturn(copyCmd);

        Path tempFile = Files.createTempFile("test-take-snapshot", ".sql");
        try {
            manager.takeSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",tempFile);
            String dump = Files.readString(tempFile);
            assertTrue(dump.contains("PostgreSQL dump"));
            assertTrue(dump.contains("CREATE TABLE foo"));
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Test
    void takeSnapshotFailureExitCode() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-fail");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            byte[] err = "pg_dump: error: connection failed".getBytes(StandardCharsets.UTF_8);
            adapter.onNext(new Frame(StreamType.STDERR, err));
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-fail")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(1L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-fail")).thenReturn(inspectCmd);

        AwsException ex = assertThrows(AwsException.class, () ->
                manager.takeSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",Path.of("dummy.sql")));
        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
    }

    @Test
    void restoreSnapshotEmptyDump() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Should return cleanly without touching dockerClient
        manager.restoreSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",Path.of("non-existent-dump.sql"));
        manager.restoreSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",(Path) null);
    }

    @Test
    void restoreSnapshotSuccess() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Mock copyArchiveToContainerCmd
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("cont-123")).thenReturn(copyCmd);

        // Mock docker exec for psql
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-restore");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-restore")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-restore")).thenReturn(inspectCmd);

        Path tempFile = Files.createTempFile("test-restore-snapshot", ".sql");
        try {
            manager.restoreSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",tempFile);
            verify(dockerClient, Mockito.times(2)).copyArchiveToContainerCmd("cont-123");
            verify(dockerClient, Mockito.times(4)).execCreateCmd("cont-123");
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Test
    void stopRemovesContainer() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isPresent());

        clearInvocations(lifecycleManager);
        manager.stop(ACCOUNT_ID, "test-cluster");
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isEmpty());
        verify(lifecycleManager).removeIfExistsStrict("cont-123", true);
    }

    @Test
    void startRemovesStaleContainerBeforeCreating() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // A container left under the fixed name by an earlier run would make createAndStart fail with a name conflict
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeIfExistsStrict("floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster", true);
        order.verify(lifecycleManager).createAndStartEphemeral(any());
        // A legacy-named container may still hold a cluster's data.
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-redshift-" + ACCOUNT_ID + "-test-cluster", true);
    }

    @Test
    void startConfiguresMaxConnectionsByNodeTypeAndServerless() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=500"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "dc2-cluster", "admin", "pass", "dev", "dc2.large");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=500"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "dc2-8x-cluster", "admin", "pass", "dev", "dc2.8xlarge");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "ra3-cluster", "admin", "pass", "dev", "ra3.xlplus");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "ra3-4x-cluster", "admin", "pass", "dev", "ra3.4xlplus");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "ra3-16x-cluster", "admin", "pass", "dev", "ra3.16xlarge");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "rg-cluster", "admin", "pass", "dev", "rg.xlarge");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "serverless_us-east-1_analytics-wg", "admin", "pass", "analytics", "serverless");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
    }

    @Test
    void maxConnectionsResolvesCorrectLimits() {
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", null));
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", ""));
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", "dc2.large"));
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", "ds2.xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "dc2.8xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.xlplus"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.4xlplus"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.4xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.16xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "rg.xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "rg2.xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "serverless"));
    }

    @Test
    void sameClusterIdentifierAcrossAccountsDoesNotCollide() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo infoA = new ContainerInfo("cont-account-a", Map.of(5432, new EndpointInfo("localhost", 5432)));
        ContainerInfo infoB = new ContainerInfo("cont-account-b", Map.of(5432, new EndpointInfo("localhost", 5433)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(infoA, infoB);

        String otherAccountId = "222222222222";
        manager.start(ACCOUNT_ID, "shared-id", "admin", "pass");
        manager.start(otherAccountId, "shared-id", "admin", "pass");

        // Both accounts keep their own running container despite the shared cluster identifier
        assertTrue(manager.getContainer(ACCOUNT_ID, "shared-id").isPresent());
        assertTrue(manager.getContainer(otherAccountId, "shared-id").isPresent());
        assertEquals("cont-account-a", manager.getContainer(ACCOUNT_ID, "shared-id").get().getContainerId());
        assertEquals("cont-account-b", manager.getContainer(otherAccountId, "shared-id").get().getContainerId());
    }

    @Test
    void adoptOrStartAdoptsExistingContainerInsteadOfRecreatingIt() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        Container existing = mock(Container.class);
        when(existing.getId()).thenReturn("cont-existing");
        when(lifecycleManager.findByName(containerName)).thenReturn(Optional.of(existing));
        ContainerInfo adopted = new ContainerInfo("cont-existing", Map.of(5432, new EndpointInfo("localhost", 6000)));
        when(config.services().redshift().dockerNetwork()).thenReturn(Optional.of("redshift-net"));
        when(lifecycleManager.adopt(eq("cont-existing"), any(), eq(Optional.of("resolved:redshift-net")))).thenReturn(adopted);

        RedshiftContainerHandle handle = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");

        assertEquals("cont-existing", handle.getContainerId());
        assertEquals(6000, handle.getPort());
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isPresent());
        // The surviving container retains its anonymous PostgreSQL volume. A replacement
        // would start with an empty volume, so adoption must preserve the container.
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
    }

    @Test
    void adoptOrStartFallsBackToStartWhenNoExistingContainer() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        when(lifecycleManager.findByName(containerName)).thenReturn(Optional.empty());
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-fresh", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        RedshiftContainerHandle handle = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");

        assertEquals("cont-fresh", handle.getContainerId());
        verify(lifecycleManager, never()).adopt(any(), any(), any());
    }

    @Test
    void alterUserPasswordSuccess() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-alter");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-alter")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-alter")).thenReturn(inspectCmd);

        manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", "NewSecret1");

        verify(dockerClient, Mockito.times(4)).execCreateCmd("cont-123");
        // The statement reaches psql through the exec's environment: Docker records an exec's command line.
        List<List<String>> commandLines = Mockito.mockingDetails(createCmd).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("withCmd"))
                .map(invocation -> List.of((String[]) invocation.getRawArguments()[0]))
                .toList();
        assertTrue(commandLines.stream().flatMap(List::stream).noneMatch(part -> part.contains("NewSecret1")),
                commandLines.toString());
        assertEquals(List.of(ExecInput.command("psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-U", "admin",
                "-d", "dev", "-f", "-")), commandLines.getLast());
        verify(createCmd).withEnv(List.of(ExecInput.environment("ALTER USER admin PASSWORD 'NewSecret1';")));
    }

    @Test
    void alterUserPasswordContainerNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "non-existent-cluster", "admin", "new-secret"));
        assertEquals("ClusterNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void alterUserPasswordInvalidUsername() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Test SQL injection attempt with semicolon
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "postgres; DROP TABLE some_table; --", "new-secret"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());

        // Test SQL injection attempt with space
        ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin user", "new-secret"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void alterUserPasswordInvalidPassword() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Forbidden characters: ', ", \, / and @ (AWS ModifyCluster rejects the same set)
        for (String bad : new String[]{"Pass'word1", "Pass\"word1", "Pass\\word1", "Pass/word1", "Pass@word1"}) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", bad));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }

        // Too short (< 8) and too long (> 64)
        for (String bad : new String[]{"Ab1cde", "A1" + "a".repeat(63)}) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", bad));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }

        // Missing a required class: no uppercase, no lowercase, no digit
        for (String bad : new String[]{"lowercase1", "UPPERCASE1", "NoDigitsHere"}) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", bad));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
    }

    @Test
    void alterUserPasswordExecFailure() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-fail");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            byte[] err = "ERROR: role \"admin\" does not exist".getBytes(StandardCharsets.UTF_8);
            adapter.onNext(new Frame(StreamType.STDERR, err));
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-fail")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(1L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-fail")).thenReturn(inspectCmd);

        AwsException ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", "NewSecret1"));
        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
    }

    @Test
    void startAttachesLogStreamerAndToleratesFailure() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-stream", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        Closeable stream = mock(Closeable.class);
        when(logStreamer.attachPolled("cont-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster"))
                .thenReturn(stream);

        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handle);
        assertEquals(stream, handle.getLogStream());
        verify(logStreamer).attachPolled("cont-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster");

        // When logStreamer throws, start still completes successfully
        doThrow(new RuntimeException("stream error"))
                .when(logStreamer).attachPolled(anyString(), anyString(), anyString(), anyString(), anyString());
        RedshiftContainerHandle handleTolerated = manager.start(ACCOUNT_ID, "test-cluster-2", "admin", "pass");
        assertNotNull(handleTolerated);
        assertNull(handleTolerated.getLogStream());
    }

    @Test
    void adoptOrStartAttachesLogStreamerAndToleratesFailure() throws Exception {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        Container existing = mock(Container.class);
        when(existing.getId()).thenReturn("cont-adopt-stream");
        when(lifecycleManager.findByName(containerName)).thenReturn(Optional.of(existing));
        ContainerInfo adopted = new ContainerInfo("cont-adopt-stream", Map.of(5432, new EndpointInfo("localhost", 6000)));
        when(lifecycleManager.adopt(eq("cont-adopt-stream"), any(), eq(Optional.empty()))).thenReturn(adopted);
        Closeable stream = mock(Closeable.class);
        when(logStreamer.attachPolled("cont-adopt-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster"))
                .thenReturn(stream);

        RedshiftContainerHandle handle = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handle);
        assertEquals(stream, handle.getLogStream());
        verify(logStreamer).attachPolled("cont-adopt-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster");

        // When logStreamer throws, adoptOrStart still completes successfully
        doThrow(new RuntimeException("stream error"))
                .when(logStreamer).attachPolled(anyString(), anyString(), anyString(), anyString(), anyString());
        RedshiftContainerHandle handleTolerated = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handleTolerated);
        assertNull(handleTolerated.getLogStream());
    }

    @Test
    void bootstrapCatalogSuccess() {
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("cont-bootstrap")).thenReturn(copyCmd);

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-bootstrap");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-bootstrap")).thenReturn(createCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-bootstrap")).thenReturn(inspectCmd);

        manager.bootstrapCatalog("cont-bootstrap", "admin", "dev");

        verify(dockerClient).copyArchiveToContainerCmd("cont-bootstrap");
        verify(dockerClient, Mockito.times(2)).execCreateCmd("cont-bootstrap");
    }

    @Test
    void bootstrapCatalogFailureDoesNotThrow() {
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(copyCmd.exec()).thenThrow(new RuntimeException("Docker copy error"));
        when(dockerClient.copyArchiveToContainerCmd("cont-bootstrap-fail")).thenReturn(copyCmd);

        // Must not bubble an exception that fails cluster startup
        Assertions.assertDoesNotThrow(() ->
                manager.bootstrapCatalog("cont-bootstrap-fail", "admin", "dev"));
    }

    @Test
    void stopFailureRetainsHandleForRetry() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        doThrow(new IllegalStateException("Docker removal failed"))
                .when(lifecycleManager).removeIfExistsStrict("cont-owned", true);
        assertThrows(IllegalStateException.class, () -> manager.stop(ACCOUNT_ID, "owned"));
        assertEquals(Optional.of(handle), manager.getContainer(ACCOUNT_ID, "owned"));
        doNothing().when(lifecycleManager).removeIfExistsStrict("cont-owned", true);
        manager.stop(ACCOUNT_ID, "owned");
        assertTrue(manager.getContainer(ACCOUNT_ID, "owned").isEmpty());
    }

    @Test
    void successfulStopClosesOwnedLogStream() throws IOException {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        Closeable stream = mock(Closeable.class);
        handle.setLogStream(stream);
        manager.stop(ACCOUNT_ID, "owned");
        verify(stream).close();
    }

    // Catches: the cluster's last log lines lost, since the forced removal leaves its polled log nothing to read.
    @Test
    void stopReadsThePolledLogBeforeTheRemoval() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        Closeable stream = mock(Closeable.class);
        handle.setLogStream(stream);

        manager.stop(ACCOUNT_ID, "owned");

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).readLogBeforeRemoval(stream);
        order.verify(lifecycleManager).removeIfExistsStrict("cont-owned", true);
    }

    @Test
    void staleRemovalFailurePreventsReplacementCreation() {
        doThrow(new IllegalStateException("Docker unavailable")).when(lifecycleManager)
                .removeIfExistsStrict("floci-aws-redshift-" + ACCOUNT_ID + "-owned", true);
        assertThrows(IllegalStateException.class, () -> manager.start(ACCOUNT_ID, "owned", "admin", "pass"));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void readinessFailureKeepsLogAndContainerOwnershipUntilRollback() throws IOException {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-unready", Map.of(5432, new EndpointInfo("localhost", 5432))));
        Closeable stream = mock(Closeable.class);
        when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(stream);
        when(dockerClient.execCreateCmd(anyString())).thenThrow(new IllegalStateException("not ready"));
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> manager.start(ACCOUNT_ID, "unready", "admin", "pass"));
        } finally {
            Thread.interrupted();
        }
        assertTrue(manager.getContainer(ACCOUNT_ID, "unready").isPresent());
        verify(stream, never()).close();
        manager.rollbackStartup(ACCOUNT_ID, "unready");
        verify(lifecycleManager).removeIfExistsStrict("cont-unready", true);
        verify(stream).close();
    }

    @Test
    void logCloseFailureRetainsHandleForRetryAfterContainerRemoval() throws IOException {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        Closeable stream = mock(Closeable.class);
        handle.setLogStream(stream);
        doThrow(new IllegalStateException("close failed")).doNothing().when(stream).close();
        assertThrows(IllegalStateException.class, () -> manager.stop(ACCOUNT_ID, "owned"));
        assertEquals(Optional.of(handle), manager.getContainer(ACCOUNT_ID, "owned"));
        manager.stop(ACCOUNT_ID, "owned");
        assertTrue(manager.getContainer(ACCOUNT_ID, "owned").isEmpty());
    }

    @Test
    void datePartMigrationSqlExtractsFunctionOnlyMigrationWithoutDrops() {
        String sql = RedshiftContainerManager.datePartMigrationSql();

        assertFalse(sql.isBlank());
        assertTrue(sql.contains("CREATE SCHEMA IF NOT EXISTS floci_internal;"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.unsupported_datepart(part text)"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.normalize_datepart(part text)"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.date_part_field(part text)"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.redshift_date_part("));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part("));
        assertFalse(sql.toUpperCase().contains("DROP "));
    }

    @Test
    void resumeMigratesPgdatePartIntoEveryExistingDatabaseWithoutFullBootstrap() {
        Container existing = mock(Container.class);
        when(existing.getId()).thenReturn("resumed-cont");
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.of(existing));
        when(lifecycleManager.adopt(eq("resumed-cont"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("resumed-cont", Map.of(5432, new EndpointInfo("localhost", 5432))));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, "resumed-cont", 0, "template1\ndev\nanalytics\n", "");

        manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev");

        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        String migrationSql = RedshiftContainerManager.datePartMigrationSql();
        List<String> migratedDbs = commands.stream()
                .filter(cmd -> cmd.contains(migrationSql))
                .map(cmd -> cmd.get(cmd.indexOf("-d") + 1))
                .toList();
        assertEquals(List.of("template1", "dev", "analytics"), migratedDbs);
    }

    @Test
    void adoptOrStartMigratesPgdatePartIntoExtraPreExistingDatabases() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-warehouse";
        Container existing = mock(Container.class);
        when(existing.getId()).thenReturn("adopted-cont");
        when(lifecycleManager.findByName(containerName)).thenReturn(Optional.of(existing));
        when(lifecycleManager.adopt(eq("adopted-cont"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("adopted-cont", Map.of(5432, new EndpointInfo("localhost", 5432))));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, "adopted-cont", 0, "template1\ndev\nanalytics\n", "");

        manager.adoptOrStart(ACCOUNT_ID, "warehouse", "admin", "pass");

        String migrationSql = RedshiftContainerManager.datePartMigrationSql();
        List<String> migratedDbs = commands.stream()
                .filter(cmd -> cmd.contains(migrationSql))
                .map(cmd -> cmd.get(cmd.indexOf("-d") + 1))
                .toList();
        assertEquals(List.of("analytics"), migratedDbs);
    }

    @Test
    void migrateDatePartFunctionsToleratesDatabaseFailure() {
        ContainerExecStubs.completeEveryExec(dockerClient, "cont-fail", 1, "", "permission denied");

        assertDoesNotThrow(() -> manager.migrateDatePartFunctions(
                "cont-fail", "admin", "dev", Set.of()));
    }
}
