package io.floci.aws.services.opensearch;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VolumeOwnership;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

// The readiness test binds an ephemeral port for its HTTP server and dials it while it is bound.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class OpenSearchDomainManagerTest {

    private EmulatorConfig config;
    private EmulatorConfig.DockerConfig docker;
    private EmulatorConfig.StorageConfig storage;
    private EmulatorConfig.OpenSearchServiceConfig opensearch;
    private EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig fineGrainedAccessControl;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerBuilder.Builder builder;
    private ContainerDetector containerDetector;
    private PortAllocator portAllocator;
    private OpenSearchSecurityFronts securityFronts;
    private final OpenSearchPackageStore packages =
            new OpenSearchPackageStore(new InMemoryStorageFactory("000000000000"));
    private OpenSearchDomainManager manager;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        docker = mock(EmulatorConfig.DockerConfig.class);
        storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        opensearch = mock(EmulatorConfig.OpenSearchServiceConfig.class);
        when(config.docker()).thenReturn(docker);
        when(config.storage()).thenReturn(storage);
        when(config.services()).thenReturn(services);
        when(services.opensearch()).thenReturn(opensearch);
        when(docker.network()).thenReturn(Optional.empty());
        when(docker.resourceNamespace()).thenReturn(Optional.empty());
        when(storage.hostPersistentPath()).thenReturn("floci-data");
        when(storage.persistentPath()).thenReturn("/data");
        when(storage.mode()).thenReturn("memory");
        when(opensearch.proxyBasePort()).thenReturn(9400);
        when(opensearch.proxyMaxPort()).thenReturn(9499);
        when(opensearch.defaultImage()).thenReturn(Optional.of("opensearchproject/opensearch:2.11.0"));
        when(opensearch.dataVolume()).thenReturn(Optional.empty());
        fineGrainedAccessControl = mock(EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig.class);
        when(opensearch.fineGrainedAccessControl()).thenReturn(fineGrainedAccessControl);

        portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(9400, 9499)).thenReturn(9400);
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 9200))));
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        containerDetector = mock(ContainerDetector.class);
        securityFronts = mock(OpenSearchSecurityFronts.class);
        manager = new OpenSearchDomainManager(containerBuilder, lifecycleManager,
                containerDetector, portAllocator, securityFronts,
                packages, config);
    }

    @Test
    void startDomainRunsTheContainerUnderAnInitProcess() {
        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        verify(builder).withInit();
    }

    @ParameterizedTest
    @CsvSource({"OpenSearch_3.7,false", "OpenSearch_2.19,true", "OpenSearch_1.1,false", "Elasticsearch_7.10,false"})
    void aDomainIsNeverBlockedByHowFullTheDockerHostsDiskIs(String engineVersion, boolean securityPlugin) {
        Domain domain = securityPlugin ? runsThePlugin(fineGrainedDomain()) : domain("000000000000", "us-east-1");
        domain.setEngineVersion(engineVersion);

        manager.startDomain(domain);

        assertEquals(securityPlugin, domain.getSecurityPluginEnabled());
        verify(builder).withEnv("cluster.routing.allocation.disk.watermark.low", "100%");
        verify(builder).withEnv("cluster.routing.allocation.disk.watermark.high", "100%");
        verify(builder).withEnv("cluster.routing.allocation.disk.watermark.flood_stage", "100%");
        // Turned off, the disk monitor of OpenSearch and of Elasticsearch since 7.4 would no longer lift the block an
        // index got before.
        verify(builder, never()).withEnv(eq("cluster.routing.allocation.disk.threshold_enabled"), anyString());
    }

    @Test
    void aFineGrainedDomainCreatedWithoutTheOptInRunsWithTheSecurityPluginDisabled() {
        // Created while the opt-in was off, so it kept nothing for the plugin; turning the opt-in on doesn't change it.
        when(fineGrainedAccessControl.enabled()).thenReturn(true);
        Domain domain = fineGrainedDomain();
        domain.setSecurityPluginMasterUser(null);
        domain.setMasterUserPasswordHash(null);

        manager.startDomain(domain);

        verify(builder).withEnv("DISABLE_SECURITY_PLUGIN", "true");
        verify(builder, never()).withEnv(eq("plugins.security.ssl.http.enabled"), anyString());
        verify(lifecycleManager).createAndStart(any(ContainerSpec.class));
        assertFalse(domain.getSecurityPluginEnabled());
    }

    /**
     * An OpenSearch 1.0 image's entrypoint stops a healthy node when its performance analyzer ends, and now and then
     * as it starts, so the node runs without it. The node alone reads no setting from the environment: each is an
     * option of its command, the plugin's own setting among them, as 1.0 ignores {@code DISABLE_SECURITY_PLUGIN}.
     */
    @ParameterizedTest
    @CsvSource({
            "OpenSearch_1.0, ",
            "OpenSearch_1.0, registry.example.com:5000/search/opensearch:1.0.1",
            "OpenSearch_2.19, opensearchproject/opensearch:1.0.0"
    })
    void anOpenSearch10NodeRunsWithoutTheImagesEntrypoint(String engineVersion, String configuredImage) {
        when(opensearch.defaultImage()).thenReturn(Optional.ofNullable(configuredImage));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion(engineVersion);

        manager.startDomain(domain);

        verify(builder).withCmd(openSearch10Command("plugins.security.disabled=true"));
        verify(builder).withEnv("OPENSEARCH_JAVA_OPTS", "-Dopensearch.cgroups.hierarchy.override=/");
        verify(builder, never()).withEnv(eq("DISABLE_SECURITY_PLUGIN"), anyString());
    }

    @Test
    void anOpenSearch10NodeWithTheSecurityPluginServesPlainHttp() {
        when(opensearch.defaultImage()).thenReturn(Optional.empty());
        Domain domain = runsThePlugin(fineGrainedDomain());
        domain.setEngineVersion("OpenSearch_1.0");

        manager.startDomain(domain);

        assertTrue(domain.getSecurityPluginEnabled());
        verify(builder).withCmd(openSearch10Command("plugins.security.ssl.http.enabled=false"));
    }

    private static List<String> openSearch10Command(String securitySetting) {
        return List.of("./bin/opensearch",
                "-Ediscovery.type=single-node",
                "-Ecluster.routing.allocation.disk.watermark.low=100%",
                "-Ecluster.routing.allocation.disk.watermark.high=100%",
                "-Ecluster.routing.allocation.disk.watermark.flood_stage=100%",
                "-E" + securitySetting);
    }

    /**
     * Every other image keeps its entrypoint, which reads the settings from the environment. The 1.3.20 image refuses
     * to start on the Security plugin's own setting beside {@code DISABLE_SECURITY_PLUGIN}, and those since 2.12 on
     * the setting alone.
     */
    @ParameterizedTest
    @CsvSource({
            "OpenSearch_1.1, , true",
            "OpenSearch_1.2, , true",
            "OpenSearch_1.3, , true",
            "OpenSearch_2.19, , true",
            "OpenSearch_3.0, , true",
            "OpenSearch_1.0, opensearchproject/opensearch:2.19.5, true",
            "Elasticsearch_7.10, , false"
    })
    void everyOtherImageKeepsItsEntrypointAndReadsTheEnvironment(String engineVersion, String configuredImage,
                                                                 boolean securityPluginVariable) {
        when(opensearch.defaultImage()).thenReturn(Optional.ofNullable(configuredImage));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion(engineVersion);

        manager.startDomain(domain);

        verify(builder, never()).withCmd(anyList());
        verify(builder, never()).withCmd(anyString());
        verify(builder, never()).withEnv(eq("OPENSEARCH_JAVA_OPTS"), anyString());
        verify(builder, never()).withEnv(eq("plugins.security.disabled"), anyString());
        verify(builder).withEnv("discovery.type", "single-node");
        verify(builder, times(securityPluginVariable ? 1 : 0)).withEnv("DISABLE_SECURITY_PLUGIN", "true");
    }

    @Test
    void anOptedInDomainRunsTheSecurityPluginFromTheConfigurationPlacedBeforeItStarts() throws IOException {
        // The opt-in is off now: a domain created under it keeps the plugin, as AWS doesn't let it be disabled.
        when(fineGrainedAccessControl.enabled()).thenReturn(false);
        DockerClient dockerClient = startsContainersThatHoldASecurityConfigInThePluginDirectory(false);
        Domain domain = fineGrainedDomain();

        manager.startDomain(domain);

        verify(builder, never()).withEnv(eq("DISABLE_SECURITY_PLUGIN"), anyString());
        verify(builder).withEnv("plugins.security.ssl.http.enabled", "false");
        assertTrue(domain.getSecurityPluginEnabled());
        CopyArchiveToContainerCmd copy = dockerClient.copyArchiveToContainerCmd("container-id");
        verify(copy, times(3)).withRemotePath(OpenSearchSecurityPlugin.CONFIG_DIRECTORY);
        ArgumentCaptor<InputStream> archives = ArgumentCaptor.forClass(InputStream.class);
        verify(copy.withRemotePath(OpenSearchSecurityPlugin.CONFIG_DIRECTORY), times(3))
                .withTarInputStream(archives.capture());
        List<String> placed = new ArrayList<>();
        for (InputStream archive : archives.getAllValues()) {
            try (TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
                TarArchiveEntry entry = entries.getNextEntry();
                placed.add(entry.getName() + " " + Integer.toOctalString(entry.getMode() & 0777));
            }
        }
        assertEquals(List.of("config.yml 644", "internal_users.yml 644", "roles_mapping.yml 644"), placed);
    }

    /**
     * The 1.x images have no {@code config/opensearch-security}: their plugin reads its own {@code securityconfig}
     * directory. The image decides, not the engine version, as {@code default-image} runs one image for every version.
     */
    @ParameterizedTest
    @CsvSource({
            "true, /usr/share/opensearch/plugins/opensearch-security/securityconfig",
            "false, /usr/share/opensearch/config/opensearch-security"
    })
    void theSecurityConfigurationGoesWhereTheImageReadsIt(boolean pluginDirectory, String directory) {
        DockerClient dockerClient = startsContainersThatHoldASecurityConfigInThePluginDirectory(pluginDirectory);

        manager.startDomain(fineGrainedDomain());

        CopyArchiveToContainerCmd copy = dockerClient.copyArchiveToContainerCmd("container-id");
        ArgumentCaptor<String> directories = ArgumentCaptor.forClass(String.class);
        verify(copy, times(3)).withRemotePath(directories.capture());
        assertEquals(List.of(directory, directory, directory), directories.getAllValues());
    }

    @Test
    void aDomainKeptWithASigningKeyStartsItsSigV4FrontOnItsRunningNode() {
        Domain domain = runsThePlugin(fineGrainedDomain());
        domain.setSecurityPluginSigningKey("a2V5");
        List<String> endpointsSeen = new ArrayList<>();
        Mockito.doAnswer(start -> endpointsSeen.add(start.<Domain>getArgument(0).getEndpoint()))
                .when(securityFronts).start(domain);

        manager.startDomain(domain);

        assertEquals(List.of("http://172.17.0.5:9200"), endpointsSeen, "the front relays to the node's endpoint");
    }

    @Test
    void aDomainKeptWithoutASigningKeyHasNoFront() {
        manager.startDomain(runsThePlugin(fineGrainedDomain()));

        verify(securityFronts, never()).start(any());
    }

    @Test
    void aFrontThatCannotListenTakesTheDomainsNewContainerWithIt() {
        Domain domain = runsThePlugin(fineGrainedDomain());
        domain.setSecurityPluginSigningKey("a2V5");
        doThrow(new IllegalStateException("no port")).when(securityFronts).start(domain);

        assertThrows(IllegalStateException.class, () -> manager.startDomain(domain));

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(9400);
    }

    @Test
    void aFrontStartedAsShutdownOvertookItStopsAgain() {
        Domain domain = runsThePlugin(fineGrainedDomain());
        domain.setSecurityPluginSigningKey("a2V5");
        Mockito.doAnswer(start -> {
            manager.markShuttingDown();
            return null;
        }).when(securityFronts).start(domain);

        assertThrows(OpenSearchDomainManager.ShuttingDownException.class, () -> manager.startDomain(domain));

        verify(securityFronts, Mockito.atLeastOnce()).stop(domain);
        verify(lifecycleManager).stopAndRemove("container-id", null);
    }

    @Test
    void stoppingOrRemovingADomainStopsItsFront() {
        Domain stopped = domain("000000000000", "us-east-1");
        manager.stopDomain(stopped);
        verify(securityFronts).stop(stopped);

        Domain removed = domain("000000000000", "us-west-2");
        manager.removeDomainContainers(removed);
        verify(securityFronts).stop(removed);
    }

    @Test
    void aClientReachesADomainWithAFrontOnlyAtItsFront() {
        Domain plain = domain("000000000000", "us-east-1");
        plain.setEndpoint("http://172.17.0.5:9200");
        assertEquals("http://172.17.0.5:9200", manager.clientEndpoint(plain));

        Domain fronted = fineGrainedDomain();
        fronted.setSecurityPluginSigningKey("a2V5");
        fronted.setSecurityPluginEnabled(true);
        fronted.setEndpoint("http://172.17.0.5:9200");
        assertNull(manager.clientEndpoint(fronted), "not the node's, before its front has a port");

        when(securityFronts.endpoint(fronted)).thenReturn(Optional.of("localhost:9500"));
        assertEquals("localhost:9500", manager.clientEndpoint(fronted));
    }

    @Test
    void aKeptRunningContainerGetsItsFrontAgain() {
        Domain domain = fineGrainedDomain();
        domain.setSecurityPluginSigningKey("a2V5");
        domain.setSecurityPluginEnabled(true);
        domain.setContainerId("old-id");
        when(lifecycleManager.adopt(eq("old-id"), eq(List.of(9200)), any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("old-id",
                        Map.of(9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.9", 9200)),
                        Map.of(9200, 9411)));

        assertTrue(manager.adoptRunningDomain(domain));
        verify(securityFronts).start(domain);

        doThrow(new IllegalStateException("no port")).when(securityFronts).start(domain);
        assertFalse(manager.adoptRunningDomain(domain), "not kept: the restart starts it afresh");
    }

    @Test
    void aDomainRunningTheSecurityPluginIsReadyByThePluginsOwnHealthCheck() throws IOException {
        AtomicReference<String> pluginHealth = new AtomicReference<>("503 {\"status\":\"DOWN\"}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(OpenSearchSecurityPlugin.HEALTH_PATH, exchange -> respond(exchange, pluginHealth.get()));
        // Without credentials, as the plugin answers the cluster health it guards.
        server.createContext("/_cluster/health", exchange -> respond(exchange, "401 Unauthorized"));
        server.start();
        try {
            Domain domain = fineGrainedDomain();
            domain.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
            domain.setSecurityPluginEnabled(true);

            assertFalse(manager.isReady(domain), "the plugin has not read its security index yet");
            pluginHealth.set("200 {\"message\":null,\"mode\":\"strict\",\"status\":\"UP\"}");
            assertTrue(manager.isReady(domain));
            domain.setSecurityPluginEnabled(false);
            assertFalse(manager.isReady(domain), "a domain without the plugin is ready by its cluster health");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void startDomainLabelsContainerWithResourceIdentity() {
        Domain domain = domain("111111111111", "eu-west-1");

        manager.startDomain(domain);

        assertEquals(VolumeOwnership.FLOCI_MANAGED, domain.getVolumeOwnership());
        verify(builder).withLabels(Map.of(
                "io.floci", "aws",
                "io.floci.service", "opensearch",
                "io.floci.resource-id", "my-domain",
                "io.floci.account", "111111111111",
                "io.floci.region", "eu-west-1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "team-a"})
    void startDomainSeparatesContainerNamesAndCleanupAcrossAccountsAndRegions(String namespace) {
        when(docker.resourceNamespace()).thenReturn(Optional.of(namespace));
        List<Domain> domains = List.of(domain("000000000000", "us-east-1"),
                domain("111111111111", "us-east-1"), domain("000000000000", "eu-west-1"));

        for (Domain domain : domains) {
            manager.startDomain(domain);
        }

        String prefix = namespace.isEmpty() ? "floci-aws-opensearch-" : "floci-aws-team-a-opensearch-";
        List<String> expectedNames = List.of(prefix + "000000000000-us-east-1-my-domain",
                prefix + "111111111111-us-east-1-my-domain", prefix + "000000000000-eu-west-1-my-domain");
        ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
        verify(builder, times(3)).withName(names.capture());
        assertEquals(expectedNames, names.getAllValues());
        ArgumentCaptor<String> cleanup = ArgumentCaptor.forClass(String.class);
        verify(lifecycleManager, times(6)).removeIfExists(cleanup.capture());
        String legacyPrefix = namespace.isEmpty() ? "floci-opensearch-" : "floci-team-a-opensearch-";
        assertEquals(List.of(expectedNames.get(0), legacyPrefix + "000000000000-us-east-1-my-domain",
                expectedNames.get(1), legacyPrefix + "111111111111-us-east-1-my-domain",
                expectedNames.get(2), legacyPrefix + "000000000000-eu-west-1-my-domain"), cleanup.getAllValues());
    }

    @Test
    void startDomainMigratesLegacyContainerByPersistedIdAndKeepsItsVolume() {
        Domain domain = domain("111111111111", "eu-west-1");
        domain.setContainerId("legacy-container-id");
        domain.setHostPort(9401);
        domain.setDockerVolumeName("floci-opensearch-abc123");
        when(docker.resourceNamespace()).thenReturn(Optional.of("new-ns"));

        manager.startDomain(domain);

        InOrder order = inOrder(lifecycleManager, portAllocator);
        order.verify(lifecycleManager).removeIfExists("legacy-container-id");
        order.verify(portAllocator).release(9401);
        order.verify(portAllocator).allocate(9400, 9499);
        verify(builder).withName("floci-aws-new-ns-opensearch-111111111111-eu-west-1-my-domain");
        verify(builder).withNamedVolume("floci-opensearch-abc123", "/usr/share/opensearch/data");
        verify(lifecycleManager, never()).removeIfExists("floci-aws-new-ns-opensearch-my-domain");
        verify(lifecycleManager, never()).removeIfExists("floci-new-ns-opensearch-my-domain");
        assertEquals("floci-opensearch-abc123", domain.getDockerVolumeName());
        assertEquals("container-id", domain.getContainerId());
    }

    /**
     * OpenSearch has no floci-internal proxy fronting the backend, so the Docker
     * host-port binding is the only path to the domain for a client outside the
     * Docker network. It must be published even when floci itself runs inside a
     * container, while the stored endpoint stays the container-IP one floci and
     * same-network clients use.
     */
    @Test
    void startDomainPublishesAHostPortEvenWhenFlociRunsInAContainer() {
        when(portAllocator.allocate(9400, 9499)).thenReturn(9401);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setDomainName("host-reach");
        domain.setEngineVersion("OpenSearch_2.11");

        manager.startDomain(domain);

        verify(portAllocator).allocate(9400, 9499);
        verify(builder).withPortBinding(9200, 9401);
        assertEquals("http://172.17.0.5:9200", domain.getEndpoint());
        assertEquals(Integer.valueOf(9401), domain.getHostPort());
    }

    /**
     * The reservation must die with the container: without the release, repeated
     * create/delete cycles exhaust the configured port range and later domains
     * can never start.
     */
    @Test
    void stopDomainReleasesTheHostPort() {
        when(opensearch.keepRunningOnShutdown()).thenReturn(false);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setDomainName("teardown");
        domain.setContainerId("container-id");
        domain.setHostPort(9401);

        manager.stopDomain(domain);

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(9401);
        assertNull(domain.getHostPort());
    }

    /**
     * Explicit DeleteDomain tears down through {@code stopDomain}. The shutdown retention
     * option is decided by {@link OpenSearchService#shutdown()}, so it must not leave a deleted
     * domain's container running or its port reserved.
     */
    @Test
    void stopDomainRemovesTheContainerEvenWhenShutdownRetentionIsEnabled() {
        when(opensearch.keepRunningOnShutdown()).thenReturn(true);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setDomainName("deleted-domain");
        domain.setContainerId("container-id");
        domain.setHostPort(9401);

        manager.stopDomain(domain);

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(9401);
    }

    /**
     * A configured Docker volume name gives every domain its own
     * {@code <name>-<account-id>-<region>-<domain-name>} volume, so no two domains share a data directory;
     * the volume is created, when absent, without Floci labels so no sweep of
     * Floci-labelled volumes collects operator storage; and the domain record is
     * stamped with that name and the operator ownership marker so delete can tell
     * operator storage from Floci-derived storage.
     */
    @Test
    void startDomainMountsConfiguredNamedDataVolume() {
        when(opensearch.dataVolume()).thenReturn(Optional.of("opensearch-data"));

        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        verify(lifecycleManager).ensureUnmanagedVolume("opensearch-data-000000000000-us-east-1-my-domain");
        verify(builder).withNamedVolume("opensearch-data-000000000000-us-east-1-my-domain", "/usr/share/opensearch/data");
        assertEquals("opensearch-data-000000000000-us-east-1-my-domain", domain.getDockerVolumeName());
        assertEquals(VolumeOwnership.OPERATOR_NAMED, domain.getVolumeOwnership());
    }

    /**
     * A namespaced deployment composes the configured volume name with its namespace,
     * so two namespaced deployments sharing a Docker daemon and the same configured
     * base never converge on one volume for the same domain name.
     */
    @Test
    void startDomainMountsConfiguredNamedDataVolumeUnderTheResourceNamespace() {
        when(opensearch.dataVolume()).thenReturn(Optional.of("opensearch-data"));
        when(docker.resourceNamespace()).thenReturn(Optional.of("team-a"));

        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        verify(lifecycleManager).ensureUnmanagedVolume("opensearch-data-team-a-000000000000-us-east-1-my-domain");
        verify(builder).withNamedVolume("opensearch-data-team-a-000000000000-us-east-1-my-domain",
                "/usr/share/opensearch/data");
        assertEquals("opensearch-data-team-a-000000000000-us-east-1-my-domain", domain.getDockerVolumeName());
        assertEquals(VolumeOwnership.OPERATOR_NAMED, domain.getVolumeOwnership());
    }

    /**
     * A configured absolute path bind-mounts {@code <path>/<account-id>/<region>/<domain-name>}: per-domain
     * subdirectory, no named volume on the domain record, and the bind ownership
     * marker in place of a volume name.
     */
    @Test
    void startDomainBindsConfiguredHostDataPathPerDomain(@TempDir Path dataRoot) {
        when(opensearch.dataVolume()).thenReturn(Optional.of(dataRoot.toString()));

        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        String expectedBind = dataRoot.resolve("000000000000").resolve("us-east-1").resolve("my-domain")
                .toAbsolutePath().normalize().toString();
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).ensureBindDirectory(expectedBind,
                "opensearchproject/opensearch:2.11.0", "/usr/share/opensearch/data");
        order.verify(lifecycleManager).createAndStart(any());
        verify(builder).withBind(expectedBind, "/usr/share/opensearch/data");
        verify(builder, never()).withNamedVolume(anyString(), anyString());
        assertNull(domain.getDockerVolumeName());
        assertEquals(VolumeOwnership.OPERATOR_BIND, domain.getVolumeOwnership());
        // Kept, for the domain started again to find its data whatever the setting says then.
        assertEquals(expectedBind, domain.getDataDirectory());
    }

    /**
     * A namespaced deployment nests the configured bind path under a namespace
     * subdirectory, so two namespaced deployments sharing a Docker daemon host and
     * the same configured base never converge on one data directory for the same
     * domain name.
     */
    @Test
    void startDomainBindsConfiguredHostDataPathUnderTheResourceNamespace(@TempDir Path dataRoot) {
        when(opensearch.dataVolume()).thenReturn(Optional.of(dataRoot.toString()));
        when(docker.resourceNamespace()).thenReturn(Optional.of("team-a"));

        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        String expectedBind = dataRoot.resolve("team-a").resolve("000000000000").resolve("us-east-1").resolve("my-domain")
                .toAbsolutePath().normalize().toString();
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).ensureBindDirectory(expectedBind,
                "opensearchproject/opensearch:2.11.0", "/usr/share/opensearch/data");
        order.verify(lifecycleManager).createAndStart(any());
        verify(builder).withBind(expectedBind, "/usr/share/opensearch/data");
        verify(builder, never()).withNamedVolume(anyString(), anyString());
        assertNull(domain.getDockerVolumeName());
        assertEquals(VolumeOwnership.OPERATOR_BIND, domain.getVolumeOwnership());
    }

    @ParameterizedTest
    @CsvSource({
            "/srv/floci/opensearch, '', /srv/floci/opensearch/",
            "/srv/floci/opensearch, team-a, /srv/floci/opensearch/team-a/",
            "/srv/floci/opensearch/, '', /srv/floci/opensearch/",
            "/srv/floci/opensearch/, team-a, /srv/floci/opensearch/team-a/",
            "/, '', /",
            "/, team-a, /team-a/"
    })
    void startDomainPreservesLinuxDaemonBindPaths(String dataVolume, String namespace, String expectedPrefix) {
        when(opensearch.dataVolume()).thenReturn(Optional.of(dataVolume));
        when(docker.resourceNamespace()).thenReturn(Optional.of(namespace));
        Domain domain = domain("000000000000", "us-east-1");
        String expectedBind = expectedPrefix + "000000000000/us-east-1/my-domain";
        try (MockedStatic<ContainerStorageHelper> storageHelper =
                     mockStatic(ContainerStorageHelper.class,
                             withSettings().mockMaker(MockMakers.INLINE).defaultAnswer(CALLS_REAL_METHODS))) {
            storageHelper.when(() -> ContainerStorageHelper.ensureHostDir(anyString())).thenAnswer(invocation -> null);

            manager.startDomain(domain);

            if (Path.of("/").isAbsolute()) {
                storageHelper.verify(() -> ContainerStorageHelper.ensureHostDir(expectedBind));
            } else {
                storageHelper.verify(() -> ContainerStorageHelper.ensureHostDir(anyString()), never());
            }
        }

        verify(lifecycleManager).ensureBindDirectory(expectedBind,
                "opensearchproject/opensearch:2.11.0", "/usr/share/opensearch/data");
        verify(builder).withBind(expectedBind, "/usr/share/opensearch/data");
        verify(builder, never()).withNamedVolume(anyString(), anyString());
        verify(lifecycleManager, never()).ensureUnmanagedVolume(anyString());
        assertNull(domain.getDockerVolumeName());
        assertEquals(VolumeOwnership.OPERATOR_BIND, domain.getVolumeOwnership());
    }

    /**
     * A domain created on an operator-named volume and started again once that volume is no longer configured keeps
     * it, data included, and it stays the operator's: deleting the domain does not remove it.
     */
    @Test
    void aDomainStartedAgainKeepsItsOperatorNamedVolume() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeId("abc123");
        domain.setDockerVolumeName("opensearch-data-000000000000-us-east-1-my-domain");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_NAMED);

        manager.tryRestartDomain(domain);

        verify(lifecycleManager).ensureUnmanagedVolume("opensearch-data-000000000000-us-east-1-my-domain");
        verify(builder).withNamedVolume("opensearch-data-000000000000-us-east-1-my-domain", "/usr/share/opensearch/data");
        assertEquals("opensearch-data-000000000000-us-east-1-my-domain", domain.getDockerVolumeName());
        assertEquals(VolumeOwnership.OPERATOR_NAMED, domain.getVolumeOwnership());
        manager.removeDomainStorage(domain);
        verify(lifecycleManager, never()).removeVolume(anyString());
    }

    /** A domain started again keeps the operator-named volume its record names, whatever the setting names now. */
    @Test
    void aDomainStartedAgainKeepsItsOperatorNamedVolumeWhateverTheSettingSays() {
        when(opensearch.dataVolume()).thenReturn(Optional.of("other-data"));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setDockerVolumeName("opensearch-data-000000000000-us-east-1-my-domain");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_NAMED);

        manager.tryRestartDomain(domain);

        verify(builder).withNamedVolume("opensearch-data-000000000000-us-east-1-my-domain", "/usr/share/opensearch/data");
        verify(lifecycleManager, never()).ensureUnmanagedVolume("other-data-000000000000-us-east-1-my-domain");
        assertEquals("opensearch-data-000000000000-us-east-1-my-domain", domain.getDockerVolumeName());
    }

    /** A domain started again keeps the bind-mounted directory its record names, once the setting is gone too. */
    @Test
    void aDomainStartedAgainKeepsItsBindDirectory() {
        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_BIND);
        domain.setDataDirectory("/srv/opensearch/000000000000/us-east-1/my-domain");

        manager.tryRestartDomain(domain);

        verify(lifecycleManager).ensureBindDirectory("/srv/opensearch/000000000000/us-east-1/my-domain",
                "opensearchproject/opensearch:2.11.0", "/usr/share/opensearch/data");
        verify(builder).withBind("/srv/opensearch/000000000000/us-east-1/my-domain", "/usr/share/opensearch/data");
        verify(builder, never()).withNamedVolume(anyString(), anyString());
        assertEquals(VolumeOwnership.OPERATOR_BIND, domain.getVolumeOwnership());
    }

    /**
     * A domain whose record names a bind-mounted directory without its path, from before the path was kept, is not
     * started once the setting that named it is gone, rather than started on other, empty storage.
     */
    @Test
    void aDomainWhoseDirectoryIsNoLongerKnownIsNotStartedOnOtherStorage() {
        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_BIND);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> manager.tryRestartDomain(domain));

        assertTrue(refused.getMessage().contains("floci.services.opensearch.data-volume"), refused.getMessage());
        verify(lifecycleManager, never()).createAndStart(any());
    }

    /** A Floci-managed domain started again keeps its own volume, though a data volume is configured now. */
    @Test
    void aFlociManagedDomainStartedAgainKeepsItsVolume() {
        when(opensearch.dataVolume()).thenReturn(Optional.of("opensearch-data"));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setDockerVolumeName("floci-aws-opensearch-abc123");
        domain.setVolumeOwnership(VolumeOwnership.FLOCI_MANAGED);

        manager.tryRestartDomain(domain);

        verify(builder).withNamedVolume("floci-aws-opensearch-abc123", "/usr/share/opensearch/data");
        verify(lifecycleManager, never()).ensureUnmanagedVolume(anyString());
        assertEquals(VolumeOwnership.FLOCI_MANAGED, domain.getVolumeOwnership());
    }

    /** An operator-named volume is never deleted with the domain, whatever the storage policy. */
    @Test
    void removeDomainStorageRetainsOperatorNamedVolume() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeId("abc123");
        domain.setDockerVolumeName("opensearch-data-000000000000-us-east-1-my-domain");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_NAMED);

        manager.removeDomainStorage(domain);

        verify(lifecycleManager, never()).removeVolume(anyString());
    }

    /** A volume Floci derived itself, current prefix, is still removed as before. */
    @Test
    void removeDomainStorageRemovesFlociDerivedVolume() {
        when(storage.pruneVolumesOnDelete()).thenReturn(false);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeId("abc123");
        domain.setDockerVolumeName(
                ContainerStorageHelper.resourceName(config, "opensearch", "abc123", "my-domain"));

        manager.removeDomainStorage(domain);

        verify(lifecycleManager).removeVolume("floci-aws-opensearch-abc123");
    }

    /** A pre-migration record's legacy-named volume is as deletable as a current-prefix one. */
    @Test
    void removeDomainStorageRemovesLegacyDerivedVolume() {
        when(storage.pruneVolumesOnDelete()).thenReturn(false);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeId("abc123");
        domain.setDockerVolumeName(
                ContainerStorageHelper.legacyResourceName(config, "opensearch", "abc123", "my-domain"));

        manager.removeDomainStorage(domain);

        verify(lifecycleManager).removeVolume("floci-opensearch-abc123");
    }

    /**
     * A bind-backed domain mounts no named volume, so delete removes no Docker volume at
     * all, whatever the storage policy: a stale managed name on the record must not send
     * it after a volume the domain never mounted.
     */
    @Test
    void removeDomainStorageRemovesNoDockerVolumeForBindBackedDomain() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_BIND);

        manager.removeDomainStorage(domain);

        verify(lifecycleManager, never()).removeVolume(anyString());
    }

    @Test
    void removeDomainStorageRemovesLegacyRecordRegardlessOfConfiguredDataVolume() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(opensearch.dataVolume()).thenReturn(Optional.of("floci-opensearch"));

        Domain domain = domain("000000000000", "us-east-1");

        manager.removeDomainStorage(domain);

        verify(lifecycleManager).removeVolume("floci-opensearch-my-domain");
    }

    /**
     * The marker, not the spelling, decides: an operator-named volume is retained even
     * when its name is spelled exactly like the legacy name Floci derives for the same
     * domain.
     */
    @Test
    void removeDomainStorageRetainsOperatorNamedVolumeEvenWhenItMatchesTheLegacyDerivedName() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(opensearch.dataVolume()).thenReturn(Optional.of("floci-opensearch"));

        Domain domain = domain("000000000000", "us-east-1");
        domain.setDockerVolumeName("floci-opensearch-my-domain");
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_NAMED);

        manager.removeDomainStorage(domain);

        verify(lifecycleManager, never()).removeVolume(anyString());
    }

    /**
     * A managed volume is removed by its persisted name, not by names recomputed from
     * the configuration held at delete time: a resource-namespace change between
     * creation and deletion must not strand the volume under the prune policy.
     */
    @Test
    void removeDomainStorageRemovesManagedVolumeByPersistedNameWhenTheNamespaceChanged() {
        when(docker.resourceNamespace()).thenReturn(Optional.of("new-ns"));
        when(storage.pruneVolumesOnDelete()).thenReturn(false);

        Domain domain = domain("000000000000", "us-east-1");
        domain.setVolumeId("abc123");
        domain.setDockerVolumeName("floci-aws-opensearch-abc123");
        domain.setVolumeOwnership(VolumeOwnership.FLOCI_MANAGED);

        manager.removeDomainStorage(domain);

        verify(lifecycleManager).removeVolume("floci-aws-opensearch-abc123");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "team-a"})
    void configuredNamedStorageSeparatesAccountsAndRegionsAndReusesDomainIdentity(String namespace) {
        when(docker.resourceNamespace()).thenReturn(Optional.of(namespace));
        when(opensearch.dataVolume()).thenReturn(Optional.of("opensearch-data"));
        List<Domain> domains = List.of(domain("000000000000", "us-east-1"),
                domain("111111111111", "us-east-1"), domain("000000000000", "eu-west-1"),
                domain("000000000000", "us-east-1"));

        for (Domain domain : domains) {
            manager.startDomain(domain);
        }

        String prefix = namespace.isEmpty() ? "opensearch-data-" : "opensearch-data-team-a-";
        List<String> expectedNames = List.of(prefix + "000000000000-us-east-1-my-domain",
                prefix + "111111111111-us-east-1-my-domain", prefix + "000000000000-eu-west-1-my-domain",
                prefix + "000000000000-us-east-1-my-domain");
        assertEquals(expectedNames, domains.stream().map(Domain::getDockerVolumeName).toList());
        ArgumentCaptor<String> mounts = ArgumentCaptor.forClass(String.class);
        verify(builder, times(4)).withNamedVolume(mounts.capture(), anyString());
        assertEquals(expectedNames, mounts.getAllValues());
        verify(lifecycleManager, times(2)).ensureUnmanagedVolume(expectedNames.getFirst());
        verify(lifecycleManager).ensureUnmanagedVolume(expectedNames.get(1));
        verify(lifecycleManager).ensureUnmanagedVolume(expectedNames.get(2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "team-a"})
    void configuredBindStorageSeparatesAccountsAndRegionsAndReusesDomainIdentity(
            String namespace, @TempDir Path dataRoot) {
        when(docker.resourceNamespace()).thenReturn(Optional.of(namespace));
        when(opensearch.dataVolume()).thenReturn(Optional.of(dataRoot.toString()));
        List<Domain> domains = List.of(domain("000000000000", "us-east-1"),
                domain("111111111111", "us-east-1"), domain("000000000000", "eu-west-1"),
                domain("000000000000", "us-east-1"));

        for (Domain domain : domains) {
            manager.startDomain(domain);
        }

        Path root = dataRoot.resolve(namespace);
        List<Path> expectedPaths = List.of(root.resolve("000000000000/us-east-1/my-domain"),
                root.resolve("111111111111/us-east-1/my-domain"), root.resolve("000000000000/eu-west-1/my-domain"),
                root.resolve("000000000000/us-east-1/my-domain"));
        ArgumentCaptor<String> mounts = ArgumentCaptor.forClass(String.class);
        verify(builder, times(4)).withBind(mounts.capture(), anyString());
        assertEquals(expectedPaths.stream().map(path -> path.toAbsolutePath().normalize().toString()).toList(),
                mounts.getAllValues());
        for (Path path : expectedPaths) {
            assertTrue(Files.isDirectory(path));
        }
        verify(builder, never()).withNamedVolume(anyString(), anyString());
    }

    @Test
    void removeDomainStorageRemovesUnmarkedVolumeByPersistedNameWhenTheNamespaceChanged() {
        when(docker.resourceNamespace()).thenReturn(Optional.of("new-ns"));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setDockerVolumeName("floci-opensearch-old-ns-abc123");

        manager.removeDomainStorage(domain);

        verify(lifecycleManager).removeVolume("floci-opensearch-old-ns-abc123");
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void removeDomainStorageRetainsUnmarkedVolumeWhenPruningIsDisabled(String mode) {
        when(storage.mode()).thenReturn(mode);
        Domain domain = domain("000000000000", "us-east-1");
        domain.setDockerVolumeName("floci-opensearch-abc123");

        manager.removeDomainStorage(domain);

        verify(lifecycleManager, never()).removeVolume(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void removeDomainStorageRemovesUnmarkedVolumeWhenPruningIsEnabled(String mode) {
        when(storage.mode()).thenReturn(mode);
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        Domain domain = domain("000000000000", "us-east-1");
        domain.setDockerVolumeName("floci-opensearch-abc123");

        manager.removeDomainStorage(domain);

        verify(lifecycleManager).removeVolume("floci-opensearch-abc123");
    }

    @Test
    void startDomainReleasesPortAndDoesNotStartWhenBindPreparationFails(@TempDir Path dataRoot) {
        when(opensearch.dataVolume()).thenReturn(Optional.of(dataRoot.toString()));
        doThrow(new IllegalStateException("init failed")).when(lifecycleManager)
                .ensureBindDirectory(anyString(), anyString(), anyString());
        Domain domain = domain("000000000000", "us-east-1");

        assertThrows(IllegalStateException.class, () -> manager.startDomain(domain));

        verify(portAllocator).release(9400);
        verify(lifecycleManager, never()).createAndStart(any());
        assertNull(domain.getHostPort());
    }

    /**
     * Legacy host-path mode binds one directory per account and region, so two domains sharing
     * a name across regions (or accounts) never share one data directory, which would corrupt
     * both clusters.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "team-a"})
    void hostPathStorageSeparatesAccountsAndRegions(String namespace, @TempDir Path hostRoot) {
        when(storage.hostPersistentPath()).thenReturn(hostRoot.toString());
        when(docker.resourceNamespace()).thenReturn(Optional.of(namespace));
        List<Domain> domains = List.of(domain("000000000000", "us-east-1"),
                domain("111111111111", "us-east-1"), domain("000000000000", "eu-west-1"));
        for (Domain domain : domains) {
            domain.setRegion(AwsArnUtils.parse(domain.getArn()).region());
        }

        for (Domain domain : domains) {
            manager.startDomain(domain);
        }

        String prefix = namespace.isEmpty() ? "floci-aws-opensearch-" : "floci-aws-team-a-opensearch-";
        Path serviceRoot = namespace.isEmpty()
                ? hostRoot.resolve("opensearch")
                : hostRoot.resolve("team-a").resolve("opensearch");
        List<String> expectedBinds = List.of(
                serviceRoot.resolve(prefix + "000000000000-us-east-1-my-domain"),
                serviceRoot.resolve(prefix + "111111111111-us-east-1-my-domain"),
                serviceRoot.resolve(prefix + "000000000000-eu-west-1-my-domain"))
                .stream().map(path -> path.toAbsolutePath().normalize().toString()).toList();
        ArgumentCaptor<String> binds = ArgumentCaptor.forClass(String.class);
        verify(builder, times(3)).withBind(binds.capture(), anyString());
        assertEquals(expectedBinds, binds.getAllValues());
    }

    /**
     * A record persisted before the region marker keeps the bare-name directory while that
     * directory still exists, since that is where its data lives.
     */
    @Test
    void hostPathKeepsTheBareDirectoryForARecordPredatingTheRegionMarker(
            @TempDir Path hostRoot) throws IOException {
        when(storage.hostPersistentPath()).thenReturn(hostRoot.toString());
        Path legacyDir = hostRoot.resolve("opensearch").resolve("my-domain");
        Files.createDirectories(legacyDir);
        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        verify(builder).withBind(legacyDir.toAbsolutePath().normalize().toString(), "/usr/share/opensearch/data");
    }

    /** With no bare-name directory on disk, even a marker-less record starts on the scoped one. */
    @Test
    void hostPathUsesTheScopedDirectoryWhenNoBareDirectoryExists(@TempDir Path hostRoot) {
        when(storage.hostPersistentPath()).thenReturn(hostRoot.toString());
        Domain domain = domain("000000000000", "us-east-1");

        manager.startDomain(domain);

        verify(builder).withBind(hostRoot.resolve("opensearch")
                .resolve("floci-aws-opensearch-000000000000-us-east-1-my-domain")
                .toAbsolutePath().normalize().toString(), "/usr/share/opensearch/data");
        // Only an Elasticsearch domain's directory is prepared in this mode.
        verify(lifecycleManager, never()).ensureBindDirectory(anyString(), anyString(), anyString());
    }

    /** A Floci-managed and a configured volume are mounted where the image keeps its data, at each start. */
    @ParameterizedTest
    @CsvSource({
            "OpenSearch_2.19, /usr/share/opensearch/data",
            "Elasticsearch_7.10, /usr/share/elasticsearch/data",
            "Elasticsearch_7.1, /usr/share/elasticsearch/data"
    })
    void aVolumeIsMountedWhereTheEngineKeepsItsData(String engineVersion, String dataPath) {
        when(opensearch.defaultImage()).thenReturn(Optional.empty());
        Domain managed = domain("000000000000", "us-east-1");
        managed.setEngineVersion(engineVersion);
        managed.setDockerVolumeName("floci-aws-opensearch-abc123");
        Domain configured = domain("000000000000", "us-east-1");
        configured.setEngineVersion(engineVersion);

        manager.startDomain(managed);
        when(opensearch.dataVolume()).thenReturn(Optional.of("search-data"));
        manager.startDomain(configured);

        verify(builder).withNamedVolume("floci-aws-opensearch-abc123", dataPath);
        verify(builder).withNamedVolume("search-data-000000000000-us-east-1-my-domain", dataPath);

        manager.tryRestartDomain(managed);
        manager.tryRestartDomain(configured);

        verify(builder, times(2)).withNamedVolume("floci-aws-opensearch-abc123", dataPath);
        verify(builder, times(2)).withNamedVolume("search-data-000000000000-us-east-1-my-domain", dataPath);
        verify(builder, times(4)).withNamedVolume(anyString(), anyString());
    }

    /** A configured directory takes its owner from, and is bound at, the path the engine's image keeps its data in. */
    @ParameterizedTest
    @CsvSource({
            "OpenSearch_2.19, opensearchproject/opensearch:2.19.5, /usr/share/opensearch/data",
            "Elasticsearch_7.10, docker.elastic.co/elasticsearch/elasticsearch-oss:7.10.2, /usr/share/elasticsearch/data"
    })
    void aConfiguredDirectoryIsBoundWhereTheEngineKeepsItsData(String engineVersion, String image, String dataPath,
                                                               @TempDir Path dataRoot) {
        when(opensearch.defaultImage()).thenReturn(Optional.empty());
        when(opensearch.dataVolume()).thenReturn(Optional.of(dataRoot.toString()));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion(engineVersion);

        manager.startDomain(domain);

        String directory = domain.getDataDirectory();
        verify(lifecycleManager).ensureBindDirectory(directory, image, dataPath);
        verify(builder).withBind(directory, dataPath);

        manager.tryRestartDomain(domain);

        verify(lifecycleManager, times(2)).ensureBindDirectory(directory, image, dataPath);
        verify(builder, times(2)).withBind(directory, dataPath);
        verify(builder, times(2)).withBind(anyString(), anyString());
    }

    /** The Elasticsearch node exits on a host directory its user can't write, so that directory is prepared first. */
    @Test
    void anElasticsearchHostPathIsPreparedAndBoundWhereTheEngineKeepsItsData(@TempDir Path hostRoot) {
        when(opensearch.defaultImage()).thenReturn(Optional.empty());
        when(storage.hostPersistentPath()).thenReturn(hostRoot.toString());
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion("Elasticsearch_7.10");

        manager.startDomain(domain);

        String directory = hostRoot.resolve("opensearch")
                .resolve("floci-aws-opensearch-000000000000-us-east-1-my-domain")
                .toAbsolutePath().normalize().toString();
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).ensureBindDirectory(directory,
                "docker.elastic.co/elasticsearch/elasticsearch-oss:7.10.2", "/usr/share/elasticsearch/data");
        order.verify(lifecycleManager).createAndStart(any());
        verify(builder).withBind(directory, "/usr/share/elasticsearch/data");
    }

    /** One configured image runs for every engine version, so the image decides where the data is. */
    @ParameterizedTest
    @CsvSource({
            "Elasticsearch_7.10, opensearchproject/opensearch:2.11.0, /usr/share/opensearch/data",
            "Elasticsearch_7.10, elasticsearch.example.com:5000/search/opensearch:2.11.0, /usr/share/opensearch/data",
            "Elasticsearch_7.10, registry.example.com:5000/elasticsearch-oss:7.10.2, /usr/share/elasticsearch/data",
            "OpenSearch_1.3, registry.example.com:5000/elasticsearch-oss:7.10.2, /usr/share/elasticsearch/data"
    })
    void aConfiguredImageDecidesWhereTheDataIsMounted(String engineVersion, String image, String dataPath) {
        when(opensearch.defaultImage()).thenReturn(Optional.of(image));
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion(engineVersion);

        manager.startDomain(domain);

        verify(builder).withNamedVolume(anyString(), eq(dataPath));
    }

    /** An upgraded domain's next container opens the same volume, where OpenSearch keeps its data. */
    @Test
    void anElasticsearchDomainUpgradedToOpenSearchKeepsItsVolume() {
        when(opensearch.defaultImage()).thenReturn(Optional.empty());
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion("Elasticsearch_7.10");
        domain.setDockerVolumeName("floci-aws-opensearch-abc123");
        manager.startDomain(domain);

        domain.setEngineVersion("OpenSearch_1.3");
        manager.tryRestartDomain(domain);

        InOrder order = inOrder(builder);
        order.verify(builder).withNamedVolume("floci-aws-opensearch-abc123", "/usr/share/elasticsearch/data");
        order.verify(builder).withNamedVolume("floci-aws-opensearch-abc123", "/usr/share/opensearch/data");
    }

    /** A start shutdown overtakes removes the container it started and gives its port back. */
    @Test
    void aStartShutdownOvertakesRemovesItsContainer() {
        Domain domain = domain("000000000000", "us-east-1");
        when(lifecycleManager.createAndStart(any())).thenAnswer(start -> {
            manager.markShuttingDown();
            return new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                    9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 9200)));
        });

        assertThrows(OpenSearchDomainManager.ShuttingDownException.class, () -> manager.startDomain(domain));

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(9400);
        assertNull(domain.getContainerId());
    }

    /** Once shutdown is under way no container starts, and the refusal is not mistaken for a missing daemon. */
    @Test
    void noDomainStartsAfterShutdown() {
        manager.markShuttingDown();
        when(lifecycleManager.isDockerReachable()).thenReturn(false);

        assertThrows(OpenSearchDomainManager.ShuttingDownException.class,
                () -> manager.tryStartDomain(domain("000000000000", "us-east-1")));

        verify(lifecycleManager, never()).createAndStart(any());
    }

    /** The container a domain's record names is kept: its endpoint read afresh, its host port reserved again. */
    @Test
    void aRunningContainerIsKept() {
        Domain domain = domain("000000000000", "us-east-1");
        domain.setContainerId("old-id");
        domain.setEndpoint("http://172.17.0.2:9200");
        when(lifecycleManager.adopt(eq("old-id"), eq(List.of(9200)), any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("old-id",
                        Map.of(9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.9", 9200)),
                        Map.of(9200, 9411)));

        assertTrue(manager.adoptRunningDomain(domain));

        verify(portAllocator).markReserved(9411);
        assertEquals(9411, domain.getHostPort());
        assertEquals("http://172.17.0.9:9200", domain.getEndpoint());
        assertEquals("old-id", domain.getContainerId());
    }

    /**
     * No container is kept for a domain whose record names none, whose container is gone, which publishes no port, or
     * once shutdown is under way, before or while it is looked for.
     */
    @Test
    void aContainerThatCannotBeKeptIsNot() {
        Domain none = domain("000000000000", "us-east-1");
        assertFalse(manager.adoptRunningDomain(none));
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());

        Domain gone = domain("000000000000", "us-east-1");
        gone.setContainerId("gone-id");
        when(lifecycleManager.adopt(eq("gone-id"), any(), any()))
                .thenThrow(new IllegalStateException("No such container: gone-id"));
        assertFalse(manager.adoptRunningDomain(gone));

        Domain unpublished = domain("000000000000", "us-east-1");
        unpublished.setContainerId("unpublished-id");
        when(lifecycleManager.adopt(eq("unpublished-id"), any(), any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("unpublished-id",
                        Map.of(9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.9", 9200))));
        assertFalse(manager.adoptRunningDomain(unpublished));

        Domain overtaken = domain("000000000000", "us-east-1");
        overtaken.setContainerId("overtaken-id");
        when(lifecycleManager.adopt(eq("overtaken-id"), any(), any())).thenAnswer(adopt -> {
            manager.markShuttingDown();
            return new ContainerLifecycleManager.ContainerInfo("overtaken-id",
                    Map.of(9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.9", 9200)), Map.of(9200, 9412));
        });
        assertFalse(manager.adoptRunningDomain(overtaken));
        verify(portAllocator, never()).markReserved(Mockito.anyInt());
        assertEquals("overtaken-id", overtaken.getContainerId(), "shutdown still finds it by the ID its record names");

        Domain late = domain("000000000000", "us-east-1");
        late.setContainerId("late-id");
        assertFalse(manager.adoptRunningDomain(late));
        verify(lifecycleManager, never()).adopt(eq("late-id"), any(), any());
    }

    /** A deleted domain's container goes by its ID and under both name forms, each removal confirmed. */
    @Test
    void removingADeletedDomainsContainersConfirmsEach() {
        Domain domain = domain("000000000000", "us-east-1");
        domain.setContainerId("old-id");
        domain.setHostPort(9405);

        manager.removeDomainContainers(domain);

        String current = ContainerStorageHelper.resourceName(config, "opensearch", null,
                "000000000000-us-east-1-my-domain");
        ArgumentCaptor<String> removed = ArgumentCaptor.forClass(String.class);
        verify(lifecycleManager, times(3)).removeIfExistsStrict(removed.capture());
        assertEquals(List.of("old-id", current, ContainerStorageHelper.legacyDockerName(config, current)),
                removed.getAllValues());
        verify(portAllocator).release(9405);
        assertNull(domain.getContainerId());
        assertNull(domain.getHostPort());
    }

    /** A container Docker will not remove stays named in the record, for a later attempt. */
    @Test
    void aContainerDockerKeepsStaysNamed() {
        Domain domain = domain("000000000000", "us-east-1");
        domain.setContainerId("kept-id");
        doThrow(new IllegalStateException("Failed to remove stale container kept-id"))
                .when(lifecycleManager).removeIfExistsStrict("kept-id");

        assertThrows(IllegalStateException.class, () -> manager.removeDomainContainers(domain));

        assertEquals("kept-id", domain.getContainerId());
    }

    // Answers with the status and body "<status> <body>" gives.
    private static void respond(HttpExchange exchange, String statusAndBody) throws IOException {
        byte[] body = statusAndBody.substring(4).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(Integer.parseInt(statusAndBody.substring(0, 3)), body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    // The domain, with Docker placing the Security plugin's files when its container is created.
    private Domain runsThePlugin(Domain domain) {
        when(lifecycleManager.getDockerClient()).thenReturn(mock(DockerClient.class, RETURNS_DEEP_STUBS));
        when(lifecycleManager.createAndStart(any(ContainerSpec.class), ArgumentMatchers.<Consumer<String>>any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 9200))));
        return domain;
    }

    /**
     * Runs what a start does to a created container, from an image that holds, or not, a security configuration in its
     * plugin's own directory. Returns the client those copies go through.
     */
    private DockerClient startsContainersThatHoldASecurityConfigInThePluginDirectory(boolean pluginDirectory) {
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(lifecycleManager.createAndStart(any(ContainerSpec.class), ArgumentMatchers.<Consumer<String>>any()))
                .thenAnswer(invocation -> {
                    invocation.<Consumer<String>>getArgument(1).accept("container-id");
                    return new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                            9200, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 9200)));
                });
        CopyArchiveFromContainerCmd read = mock(CopyArchiveFromContainerCmd.class);
        when(dockerClient.copyArchiveFromContainerCmd("container-id",
                "/usr/share/opensearch/plugins/opensearch-security/securityconfig/config.yml")).thenReturn(read);
        if (pluginDirectory) {
            when(read.exec()).thenReturn(new ByteArrayInputStream(
                    RetryingTarCopier.singleFileTar("config.yml", new byte[0], 0644)));
        } else {
            when(read.exec()).thenThrow(new NotFoundException("Could not find the file"));
        }
        return dockerClient;
    }

    // An OpenSearch domain with fine-grained access control and an internal master user, created while it was opted in.
    private Domain fineGrainedDomain() {
        Domain domain = domain("000000000000", "us-east-1");
        domain.setEngineVersion("OpenSearch_2.19");
        AdvancedSecurityOptions.MasterUserOptions master = new AdvancedSecurityOptions.MasterUserOptions();
        master.setMasterUserName("master");
        AdvancedSecurityOptions options = new AdvancedSecurityOptions();
        options.setEnabled(true);
        options.setInternalUserDatabaseEnabled(true);
        options.setMasterUserOptions(master);
        domain.setAdvancedSecurityOptions(options);
        domain.setSecurityPluginMasterUser("master");
        domain.setMasterUserPasswordHash("$2y$12$abcdefghijklmnopqrstuuabcdefghijklmnopqrstuvwxyz01234");
        return domain;
    }

    private Domain domain(String accountId, String region) {
        Domain domain = new Domain();
        domain.setDomainName("my-domain");
        domain.setEngineVersion("OpenSearch_2.11");
        domain.setArn(AwsArnUtils.Arn.of("es", region, accountId, "domain/my-domain").toString());
        return domain;
    }
}
