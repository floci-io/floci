package io.floci.aws.services.msk;

import com.github.dockerjava.api.exception.NotFoundException;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ResourceLock(ParallelLocks.PORTS)
class RedpandaManagerTest {

    private static final int KAFKA_PORT = 9092;

    @Mock
    private ContainerLifecycleManager lifecycleManager;
    @Mock
    private ContainerLogStreamer logStreamer;
    @Mock
    private ContainerDetector containerDetector;
    @Mock
    private RegionResolver regionResolver;
    @Mock
    private PortAllocator portAllocator;
    @Mock
    private EmulatorConfig config;
    @Mock
    private DockerHostResolver dockerHostResolver;
    @Mock
    private EmbeddedDnsServer embeddedDnsServer;

    @TempDir
    Path tempDir;

    RedpandaManager manager;

    private HttpServer adminServer;

    @BeforeEach
    void setUp() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MskServiceConfig msk = mock(EmulatorConfig.MskServiceConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);

        lenient().when(config.services()).thenReturn(services);
        lenient().when(services.msk()).thenReturn(msk);
        lenient().when(docker.network()).thenReturn(Optional.empty());
        lenient().when(msk.defaultImage()).thenReturn("redpandadata/redpanda:v26.3.1");
        lenient().when(msk.kafkaHostPortBase()).thenReturn(9300);
        lenient().when(msk.kafkaHostPortMax()).thenReturn(9399);
        lenient().when(config.docker()).thenReturn(docker);
        lenient().when(docker.logMaxSize()).thenReturn("10m");
        lenient().when(docker.logMaxFile()).thenReturn("3");
        lenient().when(config.storage()).thenReturn(storage);
        lenient().when(storage.hostPersistentPath()).thenReturn(tempDir.toAbsolutePath().toString());

        lenient().when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        // The real retry loop, driven by the stubbed allocate() and verified release().
        lenient().when(portAllocator.allocateAndStart(eq(9300), eq(9399), any())).thenCallRealMethod();

        ContainerBuilder containerBuilder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        manager = new RedpandaManager(containerBuilder, lifecycleManager, logStreamer, containerDetector,
                config, regionResolver, portAllocator, JacksonConfig.jsonMapper());

        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        lenient().when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        // A cluster's Region is read from its ARN, as RegionResolver reads it, falling back to the default above.
        lenient().when(regionResolver.regionOf(any())).thenCallRealMethod();
        lenient().when(regionResolver.getAccountId()).thenReturn("000000000000");
        lenient().when(regionResolver.getDefaultAccountId()).thenReturn("000000000000");
    }

    @AfterEach
    void tearDown() {
        if (adminServer != null) {
            adminServer.stop(0);
        }
    }

    @Test
    void aPersistedVolumeNameIsMountedVerbatim() {
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerInfo("container-1",
                        Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("h", KAFKA_PORT))));
        when(config.storage().hostPersistentPath()).thenReturn("");
        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName("floci-aws-msk-abc123");

        manager.startContainer(cluster);

        verify(lifecycleManager).ensureVolume("floci-aws-msk-abc123");
        assertEquals("floci-aws-msk-abc123", cluster.getDockerVolumeName(),
                "a persisted volume name must never be rewritten");
    }

    @Test
    void aPreUpgradeClusterMountsItsLegacyVolumeAndKeepsThatName() {
        // No persisted name means a record written before the field existed, so the cluster's
        // data lives in the legacy-prefixed volume. Mounting the current name would silently
        // start an empty broker and strand every topic.
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerInfo("container-2",
                        Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("h", KAFKA_PORT))));
        when(config.storage().hostPersistentPath()).thenReturn("");
        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName(null);

        manager.startContainer(cluster);

        verify(lifecycleManager).ensureVolume("floci-msk-abc123");
        verify(lifecycleManager, never()).ensureVolume("floci-aws-msk-abc123");
        assertEquals("floci-msk-abc123", cluster.getDockerVolumeName(),
                "the legacy name must be backfilled onto the record, not recomputed each start");
    }

    @Test
    void deletingAPreUpgradeClusterRemovesItsLegacyVolume() {
        when(config.storage().mode()).thenReturn("memory");
        MskCluster cluster = newCluster();
        cluster.setDockerVolumeName(null);

        manager.removeClusterStorage(cluster);

        verify(lifecycleManager).removeVolume("floci-msk-abc123");
    }

    private MskCluster newCluster() {
        MskCluster cluster = new MskCluster("arn:aws:kafka:us-east-1:000000000000:cluster/test-cluster/abc", "test-cluster", "3.6.0");
        cluster.setVolumeId("abc123");
        return cluster;
    }

    private int startFakeAdminServer() throws Exception {
        adminServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        adminServer.createContext("/v1/status/ready", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        adminServer.createContext("/ready", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        adminServer.start();
        return adminServer.getAddress().getPort();
    }

    private MskCluster clusterWithAdminPort(int adminHostPort) {
        when(lifecycleManager.resolveEndpoint("container-id", RedpandaManager.ADMIN_PORT, null))
                .thenReturn(new EndpointInfo("localhost", adminHostPort));
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:19092");
        return cluster;
    }

    @Test
    void createScramUser() throws Exception {
        int port = startFakeAdminServer();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        adminServer.createContext("/v1/security/users", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] users = "[]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, users.length);
                exchange.getResponseBody().write(users);
                exchange.close();
                return;
            }
            method.set(exchange.getRequestMethod());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        manager.createUser(clusterWithAdminPort(port), "alice", "password");

        assertEquals("POST", method.get());
        assertEquals(Map.of("username", "alice", "password", "password", "algorithm", "SCRAM-SHA-512"),
                JacksonConfig.jsonMapper().readValue(body.get(), Map.class));
    }

    @Test
    void createScramUserUpdatesExistingUser() throws Exception {
        int port = startFakeAdminServer();
        AtomicReference<String> updatePath = new AtomicReference<>();
        AtomicReference<String> updateBody = new AtomicReference<>();
        AtomicReference<String> updateMethod = new AtomicReference<>();
        adminServer.createContext("/v1/security/users", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] users = "[\"alice /+\"]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, users.length);
                exchange.getResponseBody().write(users);
            } else {
                updateMethod.set(exchange.getRequestMethod());
                updatePath.set(exchange.getRequestURI().getRawPath());
                updateBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });

        manager.createUser(clusterWithAdminPort(port), "alice /+", "new-password");

        assertEquals("/v1/security/users/alice%20%2F%2B", updatePath.get());
        assertEquals("PUT", updateMethod.get());
        assertEquals("new-password", JacksonConfig.jsonMapper().readTree(updateBody.get()).get("password").stringValue());
    }

    @Test
    void createScramUserSurfacesBrokerErrorsWithoutLeakingResponse() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] users = "[]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, users.length);
                exchange.getResponseBody().write(users);
                exchange.close();
                return;
            }
            byte[] body = "sensitive-password".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        AwsException error = assertThrows(AwsException.class,
                () -> manager.createUser(clusterWithAdminPort(port), "alice", "sensitive-password"));

        assertEquals("InternalServerErrorException", error.getErrorCode());
        assertFalse(error.getMessage().contains("sensitive-password"));
    }

    @Test
    void deleteScramUser() throws Exception {
        int port = startFakeAdminServer();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        adminServer.createContext("/v1/security/users", exchange -> {
            path.set(exchange.getRequestURI().getRawPath());
            method.set(exchange.getRequestMethod());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        manager.deleteUser(clusterWithAdminPort(port), "alice /+");

        assertEquals("DELETE", method.get());
        assertEquals("/v1/security/users/alice%20%2F%2B", path.get());
    }

    @Test
    void deleteScramUserToleratesAlreadyDeletedUser() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        assertDoesNotThrow(() -> manager.deleteUser(clusterWithAdminPort(port), "alice"));
    }

    @Test
    void checkScramUserExistsReturnsTrueWhenPresent() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            byte[] users = "[\"alice\", \"bob\"]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, users.length);
            exchange.getResponseBody().write(users);
            exchange.close();
        });

        MskCluster cluster = clusterWithAdminPort(port);
        assertTrue(manager.listUsers(cluster).contains("alice"));
    }

    @Test
    void checkScramUserExistsReturnsFalseWhenUserNotFound() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            byte[] users = "[\"bob\"]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, users.length);
            exchange.getResponseBody().write(users);
            exchange.close();
        });

        MskCluster cluster = clusterWithAdminPort(port);
        assertFalse(manager.listUsers(cluster).contains("alice"));
    }

    @Test
    void deleteScramUserReportsBrokerFailure() throws Exception {
        int port = startFakeAdminServer();
        adminServer.createContext("/v1/security/users", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        MskCluster cluster = clusterWithAdminPort(port);
        AwsException error = assertThrows(AwsException.class, () -> manager.deleteUser(cluster, "alice"));
        assertEquals("InternalServerErrorException", error.getErrorCode());
    }

    @Test
    void sendAdminRequestRejectsClusterWithoutBroker() {
        AwsException error = assertThrows(AwsException.class, 
            () -> manager.sendAdminRequest(newCluster(), "/v1/security/users", "GET", null));
        assertEquals("ServiceUnavailableException", error.getErrorCode());
    }
    
    @Test
    void adminRequestsReportMissingBrokerWhenEndpointResolutionFails() {
        when(lifecycleManager.resolveEndpoint("container-fail", RedpandaManager.ADMIN_PORT, null))
                .thenThrow(new NotFoundException("container not found"));

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-fail");
        cluster.setBootstrapBrokers("localhost:19092");

        assertFalse(manager.isReady(cluster));
        AwsException error = assertThrows(AwsException.class, () -> manager.deleteUser(cluster, "alice"));
        assertEquals("ServiceUnavailableException", error.getErrorCode());
        assertEquals("Cluster has no backing Kafka broker.", error.getMessage());
    }

    @Test
    void isReadyPollsTheCorrectAdminReadinessPathInNativeMode() throws Exception {
        int adminHostPort = startFakeAdminServer();

        when(lifecycleManager.resolveEndpoint("container-id", RedpandaManager.ADMIN_PORT, null))
                .thenReturn(new EndpointInfo("localhost", adminHostPort));

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:19092");

        assertTrue(manager.isReady(cluster),
                "isReady() should report ready once /v1/status/ready answers 200; "
                        + "if it regresses to polling /ready (which always 404s), this assertion fails");
    }

    @Test
    void adminBaseUrlResolvesFromThePersistedContainerIdOnTheBrokersNetworkAfterRestart() {
        when(config.docker().network()).thenReturn(Optional.of("floci-net"));
        when(lifecycleManager.resolveEndpoint("container-460", RedpandaManager.ADMIN_PORT, "floci-net"))
                .thenReturn(new EndpointInfo("172.18.0.9", RedpandaManager.ADMIN_PORT));

        // A cluster record as a killed Floci left it: still CREATING, with a host-form bootstrap
        // string, and nothing in this freshly constructed manager's memory about its container.
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-460");
        cluster.setBootstrapBrokers("localhost:9300");

        assertEquals("http://172.18.0.9:9644", manager.adminBaseUrl(cluster),
                "readiness must not depend on in-memory state or on the bootstrap string's format");
    }

    @Test
    void isReadyReportsNotReadyWhenTheContainerIsGone() {
        when(lifecycleManager.resolveEndpoint("container-461", RedpandaManager.ADMIN_PORT, null))
                .thenThrow(new NotFoundException("No such container: container-461"));

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-461");
        cluster.setBootstrapBrokers("172.18.0.10:9092");

        assertFalse(manager.isReady(cluster),
                "a failed endpoint lookup must not escape into the readiness poller, "
                        + "which would abandon its pass over the remaining clusters");
    }

    // Catches: a natively run broker advertising only the host's address, which a sibling container (a scraper's
    // Kafka exporter) cannot follow after bootstrapping.
    @Test
    void nativeModeAdvertisesTheInternalListenerBesideThePreAllocatedLocalhostAddress() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);

        ContainerInfo info = new ContainerInfo("container-123",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        manager.startContainer(newCluster());

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();

        assertEquals("internal://0.0.0.0:9092,host://0.0.0.0:9093",
                spec.cmd().get(spec.cmd().indexOf("--kafka-addr") + 1));
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertTrue(flagIndex >= 0, "cmd should contain --advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:54321", spec.cmd().get(flagIndex + 1));

        assertEquals(Integer.valueOf(54321), spec.portBindings().get(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
        assertFalse(spec.portBindings().containsKey(KAFKA_PORT), "the internal listener stays on the Docker network");
        assertTrue(spec.exposedPorts().contains(KAFKA_PORT));
        // The default bridge has no DNS for it: rpk in the broker follows the internal listener's metadata there.
        assertTrue(spec.extraHosts().contains("floci-aws-msk-abc123:127.0.0.1"), String.valueOf(spec.extraHosts()));
    }

    // Catches: a broker published on one specific address advertising localhost, where its port does not answer,
    // so a client that bootstrapped fine is sent somewhere it cannot connect.
    @Test
    void aBrokerPublishedOnOneAddressAdvertisesThatAddress() {
        when(lifecycleManager.defaultPublishedHostIp()).thenReturn("192.168.1.20");
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321).thenReturn(9301);
        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("native",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("192.168.1.20", 54321))));
        manager.startContainer(newCluster());
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("in-container",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.5", KAFKA_PORT))));
        manager.startContainer(newCluster());

        verify(lifecycleManager, times(2)).createAndStart(specCaptor.capture());
        List<String> nativeCmd = specCaptor.getAllValues().get(0).cmd();
        List<String> containerCmd = specCaptor.getAllValues().get(1).cmd();
        assertEquals("internal://floci-aws-msk-abc123:9092,host://192.168.1.20:54321",
                nativeCmd.get(nativeCmd.indexOf("--advertise-kafka-addr") + 1));
        assertEquals("internal://floci-aws-msk-abc123:9092,host://192.168.1.20:9301",
                containerCmd.get(containerCmd.indexOf("--advertise-kafka-addr") + 1));
    }

    @Test
    void containerModeAdvertisesContainerNameOnInternalListenerAndHostPortOnHostListener() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9301);

        ContainerInfo info = new ContainerInfo("container-456",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.5", KAFKA_PORT)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();

        int listenIndex = spec.cmd().indexOf("--kafka-addr");
        assertTrue(listenIndex >= 0, "cmd should contain --kafka-addr");
        assertEquals("internal://0.0.0.0:9092,host://0.0.0.0:9093", spec.cmd().get(listenIndex + 1));
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertTrue(flagIndex >= 0, "cmd should contain --advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:9301",
                spec.cmd().get(flagIndex + 1));

        assertFalse(spec.portBindings().containsKey(KAFKA_PORT),
                "the internal listener stays on the Docker network");
        assertEquals(Integer.valueOf(9301), spec.portBindings().get(RedpandaManager.KAFKA_HOST_LISTENER_PORT),
                "the host listener is published so clients on the Docker host can reach the broker");
        assertTrue(spec.exposedPorts().contains(KAFKA_PORT));
        assertTrue(spec.exposedPorts().contains(RedpandaManager.ADMIN_PORT));
        assertFalse(Files.exists(tempDir.resolve("msk").resolve("test-cluster")),
                "container mode must not create host directories from inside the emulator container");

        assertEquals("floci-aws-msk-abc123:9092", cluster.getBootstrapBrokers(),
                "without a bootstrap hostname, GetBootstrapBrokers names the internal listener the way the "
                        + "broker advertises it, not by the container IP");
    }

    @Test
    void containerModeListsBothListenersWhenBootstrapHostnameIsSet() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.of("kafka.local"));
        when(portAllocator.allocate(9300, 9399)).thenReturn(9302);

        ContainerInfo info = new ContainerInfo("container-457",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.6", KAFKA_PORT)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://kafka.local:9302",
                spec.cmd().get(flagIndex + 1));
        assertEquals("floci-aws-msk-abc123:9092,kafka.local:9302", cluster.getBootstrapBrokers(),
                "both listeners are listed, the internal one first, so host and sibling-container "
                        + "clients can each discover the broker");
    }

    @Test
    void containerModeTreatsBlankBootstrapHostnameAsUnset() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(config.services().msk().bootstrapHostname()).thenReturn(Optional.of("  "));
        when(portAllocator.allocate(9300, 9399)).thenReturn(9305);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("container-459",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.8", KAFKA_PORT))));

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();
        int flagIndex = spec.cmd().indexOf("--advertise-kafka-addr");
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:9305",
                spec.cmd().get(flagIndex + 1));
        assertEquals("floci-aws-msk-abc123:9092", cluster.getBootstrapBrokers());
    }

    @Test
    void containerModeReleasesHostListenerPortWhenStartFails() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9303);
        when(lifecycleManager.createAndStart(any())).thenThrow(new RuntimeException("boom"));

        assertThrows(RuntimeException.class, () -> manager.startContainer(newCluster()));

        verify(portAllocator).release(9303);
    }

    @Test
    void releasesHostPortWhenVolumeSetupFailsBeforeStart() {
        when(config.storage().hostPersistentPath()).thenReturn("");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9306);
        doThrow(new RuntimeException("Docker unreachable"))
                .when(lifecycleManager).ensureVolume("floci-aws-msk-abc123");

        assertThrows(RuntimeException.class, () -> manager.startContainer(newCluster()));

        verify(portAllocator).release(9306);
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void tryStartContainerReportsUnavailableWhenNoDaemonAnswers() {
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new RuntimeException("java.net.SocketException: No such file or directory"));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);

        assertFalse(manager.tryStartContainer(newCluster()));
    }

    @Test
    void tryStartContainerPropagatesFailuresWhileTheDaemonIsReachable() {
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new RuntimeException("no such image: redpandadata/redpanda:v26.3.1"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> manager.tryStartContainer(newCluster()));
        assertEquals("no such image: redpandadata/redpanda:v26.3.1", failure.getMessage());
    }

    @Test
    void movesToTheNextHostPortWhenDockerReportsTheChosenOneInUse() {
        // From inside a container, allocate() cannot see a host process holding a port, so the
        // collision only shows up when Docker tries to bind it.
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9307, 9308);
        when(lifecycleManager.createAndStart(any()))
                .thenThrow(new RuntimeException("listen tcp4 0.0.0.0:9307: bind: address already in use"))
                .thenReturn(new ContainerInfo("container-461",
                        Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.9", KAFKA_PORT))));

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);

        verify(lifecycleManager, times(2)).createAndStart(specCaptor.capture());
        ContainerSpec retried = specCaptor.getAllValues().get(1);
        assertEquals("internal://floci-aws-msk-abc123:9092,host://localhost:9308",
                retried.cmd().get(retried.cmd().indexOf("--advertise-kafka-addr") + 1),
                "the listener args are rebuilt for the new port");
        assertEquals(Integer.valueOf(9308), retried.portBindings().get(RedpandaManager.KAFKA_HOST_LISTENER_PORT));
        assertEquals("container-461", cluster.getContainerId());
        verify(portAllocator).release(9307);
        verify(portAllocator, never()).release(9308);
    }

    @Test
    void stopContainerInContainerModeReleasesHostListenerPort() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(portAllocator.allocate(9300, 9399)).thenReturn(9304);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerInfo("container-458",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.7", KAFKA_PORT))));

        MskCluster cluster = newCluster();
        manager.startContainer(cluster);
        manager.stopContainer(cluster);

        verify(lifecycleManager).stopAndRemove("container-458", null);
        verify(portAllocator).release(9304);
    }

    @Test
    void startContainerLabelsContainerWithResourceIdentity() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        ContainerInfo info = new ContainerInfo("container-456",
                Map.of(KAFKA_PORT, new EndpointInfo("172.18.0.5", KAFKA_PORT)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);

        manager.startContainer(newCluster());

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        assertEquals(
                Map.of("io.floci", "aws",
                        "io.floci.service", "msk",
                        "io.floci.resource-id", "test-cluster",
                        "io.floci.account", "000000000000",
                        "io.floci.region", "us-east-1"),
                specCaptor.getValue().labels());
    }

    @Test
    void startContainerUsesAccountAwareLogsAndScopedHostPath() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);

        ContainerInfo info = new ContainerInfo("container-789",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        manager.startContainer(newCluster());

        verify(logStreamer).attachPolledForAccount(eq("000000000000"), eq("container-789"),
                eq("/aws/msk/cluster/test-cluster"), eq("log-stream"), eq("us-east-1"),
                eq("msk:test-cluster"));
        verify(lifecycleManager).createAndStart(specCaptor.capture());
        String hostPath = specCaptor.getValue().binds().get(0).getPath().toString();
        assertTrue(hostPath.contains("000000000000"));
        assertTrue(hostPath.contains("us-east-1"));
    }

    @Test
    void startContainerReusesLegacyHostPathWhenScopedPathIsMissing() throws Exception {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);
        Files.createDirectories(tempDir.resolve("msk").resolve("test-cluster"));

        MskCluster cluster = newCluster();
        cluster.setResourceRegion(null);
        ContainerInfo info = new ContainerInfo("container-legacy",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        assertEquals(tempDir.resolve("msk").resolve("test-cluster").toAbsolutePath(),
                Path.of(specCaptor.getValue().binds().get(0).getPath()).toAbsolutePath());
    }

    @Test
    void startContainerDoesNotReuseLegacyPathForScopedCluster() throws Exception {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(portAllocator.allocate(9300, 9399)).thenReturn(54321);
        Files.createDirectories(tempDir.resolve("msk").resolve("test-cluster"));

        MskCluster cluster = newCluster();
        cluster.setResourceRegion("us-east-1");
        ContainerInfo info = new ContainerInfo("container-scoped",
                Map.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT, new EndpointInfo("localhost", 54321)));
        when(lifecycleManager.createAndStart(any())).thenReturn(info);

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        manager.startContainer(cluster);

        verify(lifecycleManager).createAndStart(specCaptor.capture());
        assertTrue(Path.of(specCaptor.getValue().binds().get(0).getPath()).toAbsolutePath()
                .toString().contains("000000000000"));
        assertTrue(Path.of(specCaptor.getValue().binds().get(0).getPath()).toAbsolutePath()
                .toString().contains("us-east-1"));
    }

    // Catches: a sibling container sent to a broker name its network does not resolve, with no address to map it to.
    @Test
    void aSiblingReachesTheBrokerByTheNameItAdvertisesAtItsAddressOnFlocisNetwork() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-1");
        when(lifecycleManager.resolveContainerNetworkIp(eq("container-1"), any())).thenReturn("172.17.0.4");

        RedpandaManager.SiblingBroker broker = manager.siblingBroker(cluster).orElseThrow();

        assertEquals("floci-aws-msk-abc123:9092", broker.bootstrap());
        assertEquals("172.17.0.4", broker.address());
        cluster.setContainerId(null);
        assertTrue(manager.siblingBroker(cluster).isEmpty(), "no broker runs, so there is nothing to reach");
    }

    // Catches: a stopped or removed broker answered with a blank address, which a hosts entry cannot hold, and a Docker
    // failure taken for a broker that does not run.
    @Test
    void aStoppedOrRemovedBrokerIsNoneWhileDockerFailuresPropagate() {
        MskCluster cluster = newCluster();
        cluster.setContainerId("container-1");
        when(lifecycleManager.resolveContainerNetworkIp(eq("container-1"), any())).thenReturn("")
                .thenThrow(new NotFoundException("No such container: container-1"))
                .thenThrow(new IllegalStateException("Docker does not answer"));

        assertTrue(manager.siblingBroker(cluster).isEmpty(), "a stopped container has no address");
        assertTrue(manager.siblingBroker(cluster).isEmpty(), "a removed container runs no broker");
        assertThrows(IllegalStateException.class, () -> manager.siblingBroker(cluster));
    }

    @Test
    void stopContainerReleasesAllocatedKafkaHostPort() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        MskCluster cluster = newCluster();
        cluster.setContainerId("container-id");
        cluster.setBootstrapBrokers("localhost:54321");

        manager.stopContainer(cluster);

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(54321);
    }

    @Test
    void aMonitoredClusterAlsoWaitsForItsNodeExporterImage() {
        EmulatorConfig.MskServiceConfig msk = config.services().msk();
        when(msk.nodeExporterImage()).thenReturn("prom/node-exporter:v1.13.1");
        lenient().when(lifecycleManager.needsImagePull("prom/node-exporter:v1.13.1")).thenReturn(true);
        MskCluster cluster = newCluster();
        assertFalse(manager.needsImagePull(cluster));

        cluster.setOpenMonitoring(MskBrokerAddressesTest.nodeExporterInBroker());

        assertTrue(manager.needsImagePull(cluster));
        manager.pullImages(cluster);
        verify(lifecycleManager).pullImage("prom/node-exporter:v1.13.1");
    }

    // Catches: a node exporter on its own network, where the broker's address does not reach it, on another port than
    // MSK's open monitoring serves it on, or labelled so it is taken for the broker.
    @Test
    void theNodeExporterAnswersOnTheBrokersAddressOnOpenMonitoringsPort() {
        EmulatorConfig.MskServiceConfig msk = config.services().msk();
        when(msk.nodeExporterImage()).thenReturn("prom/node-exporter:v1.13.1");
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("exporter-1", Map.of()));
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");

        assertEquals("exporter-1", manager.startNodeExporter(cluster));

        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(specCaptor.capture());
        ContainerSpec spec = specCaptor.getValue();
        assertEquals("prom/node-exporter:v1.13.1", spec.image());
        assertEquals("container:broker-1", spec.networkMode());
        assertEquals(List.of("--web.listen-address=:11002"), spec.cmd());
        assertEquals("node-exporter", spec.labels().get(ContainerStorageHelper.COMPONENT_LABEL));
        verify(lifecycleManager).removeIfExists("floci-aws-msk-abc123-node-exporter");
    }

    // Catches: a broker removed from under the node exporter sharing its network namespace, or the exporter left behind.
    @Test
    void stopContainerRemovesTheNodeExporterBeforeTheBroker() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        MskCluster cluster = newCluster();
        cluster.setContainerId("broker-1");
        cluster.setNodeExporterContainerId("exporter-1");
        cluster.setBootstrapBrokers("localhost:54321");

        manager.stopContainer(cluster);

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).stopAndRemove("exporter-1", null);
        order.verify(lifecycleManager).stopAndRemove("broker-1", null);
        assertNull(cluster.getNodeExporterContainerId());
    }

    // Catches: a listing taken from another field than the one rpk prints the name in, or output that is no JSON list,
    // or a list with an entry naming nothing, read as a broker with nothing (or less) in it, which would leave what the
    // missing entry names undecided by the policy.
    @Test
    void whatRpkListsIsReadByTheFieldNamingEachEntry() {
        assertEquals(Optional.of(List.of("__consumer_offsets", "orders")), RedpandaManager.names(
                JacksonConfig.jsonMapper(), "[{\"name\":\"__consumer_offsets\",\"partitions\":3,\"replicas\":1},"
                        + "{\"name\":\"orders\",\"partitions\":1,\"replicas\":1}]", "name"));
        assertEquals(Optional.of(List.of("payments-g1")), RedpandaManager.names(JacksonConfig.jsonMapper(),
                "[{\"broker\":0,\"group\":\"payments-g1\",\"state\":\"Empty\",\"type\":\"classic\"}]", "group"));
        assertEquals(Optional.of(List.of()), RedpandaManager.names(JacksonConfig.jsonMapper(), "[]", "group"));
        for (String output : List.of("", "unable to connect", "{\"name\":\"orders\"}", "null",
                "[{\"name\":\"orders\"},{\"partitions\":1}]", "[{\"name\":\"orders\"},{\"name\":7}]", "[\"orders\"]")) {
            assertEquals(Optional.empty(), RedpandaManager.names(JacksonConfig.jsonMapper(), output, "name"), output);
        }
    }
}
