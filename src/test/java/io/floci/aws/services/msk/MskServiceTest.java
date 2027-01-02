package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.ConfigurationInfo;
import io.floci.aws.services.msk.model.ConfigurationRevision;
import io.floci.aws.services.msk.model.ConfigurationRevisionDetail;
import io.floci.aws.services.msk.model.ConfigurationState;
import io.floci.aws.services.msk.model.CreateClusterRequest;
import io.floci.aws.services.msk.model.CreateClusterV2Request;
import io.floci.aws.services.msk.model.EbsStorageInfo;
import io.floci.aws.services.msk.model.EncryptionInTransit;
import io.floci.aws.services.msk.model.EncryptionInfo;
import io.floci.aws.services.msk.model.JmxExporter;
import io.floci.aws.services.msk.model.LoggingInfo;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskClusterPolicy;
import io.floci.aws.services.msk.model.MskConfiguration;
import io.floci.aws.services.msk.model.OpenMonitoring;
import io.floci.aws.services.msk.model.Prometheus;
import io.floci.aws.services.msk.model.ProvisionedRequest;
import io.floci.aws.services.msk.model.Rebalancing;
import io.floci.aws.services.msk.model.Sasl;
import io.floci.aws.services.msk.model.Scram;
import io.floci.aws.services.msk.model.Serverless;
import io.floci.aws.services.msk.model.StorageInfo;
import io.floci.aws.services.msk.model.VpcConfig;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MskServiceTest {

    private static final String POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Sid": "read", "Effect": "Allow",
              "Principal": {"AWS": "arn:aws:iam::000000000000:role/reader"},
              "Action": "kafka:DescribeClusterV2", "Resource": "*"}]}""";

    private MskService mskService;
    private StorageFactory storageFactory;
    private EmulatorConfig config;
    private RedpandaManager redpandaManager;
    private MskBrokerAddresses brokerAddresses;
    private EmulatorConfig.MskServiceConfig mskConfig;
    private RegionResolver regionResolver;
    // MskService's constructor creates the cluster backend first and the configuration backend
    // second; captured here so tests can seed raw entries directly into the configuration store
    // (e.g. to simulate a pre-revision-history persisted entry) without exposing it from MskService.
    private StorageBackend<String, MskConfiguration> configurationStorage;
    private StorageBackend<String, MskClusterPolicy> policyStorage;

    @BeforeEach
    void setUp() {
        storageFactory = Mockito.mock(StorageFactory.class);
        // A fresh backend per call - MskService now creates two (clusters, configurations),
        // and a shared instance would let configuration scans see cluster entries and vice versa.
        // The configuration backend is also captured by filename so tests can seed raw entries
        // into it directly (e.g. to simulate a pre-revision-history persisted entry).
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> {
                    AccountAwareStorageBackend<?> backend = AccountAwareStorageBackend.inMemory("000000000000");
                    if ("msk-configurations.json".equals(invocation.getArgument(1))) {
                        configurationStorage = (StorageBackend<String, MskConfiguration>) backend;
                    }
                    if ("msk-cluster-policies.json".equals(invocation.getArgument(1))) {
                        policyStorage = (StorageBackend<String, MskClusterPolicy>) backend;
                    }
                    return backend;
                });

        config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        mskConfig = Mockito.mock(EmulatorConfig.MskServiceConfig.class);

        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.msk()).thenReturn(mskConfig);
        when(mskConfig.mock()).thenReturn(true);
        when(config.defaultRegion()).thenReturn("us-east-1");

        redpandaManager = Mockito.mock(RedpandaManager.class);
        regionResolver = Mockito.mock(RegionResolver.class);
        when(regionResolver.getRegion()).thenReturn("us-east-1");
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        brokerAddresses = Mockito.mock(MskBrokerAddresses.class);
        mskService = new MskService(storageFactory, config, regionResolver, redpandaManager, brokerAddresses);
    }

    @Test
    void createCluster() {
        MskCluster cluster = mskService.createCluster("test-cluster");
        assertNotNull(cluster);
        assertEquals("test-cluster", cluster.getClusterName());
        assertEquals(ClusterState.ACTIVE, cluster.getState());
        assertTrue(cluster.getClusterArn().contains("test-cluster"));
    }

    @Test
    void createClusterPopulatesCurrentBrokerSoftwareInfoWithDefaultKafkaVersion() {
        MskCluster cluster = mskService.createCluster("test-cluster");
        assertNotNull(cluster.getCurrentBrokerSoftwareInfo());
        assertEquals("3.6.0", cluster.getCurrentBrokerSoftwareInfo().getKafkaVersion());
    }

    @Test
    void createClusterEchoesRequestedKafkaVersion() {
        MskCluster cluster = mskService.createCluster("test-cluster", "3.5.1");
        assertNotNull(cluster.getCurrentBrokerSoftwareInfo());
        assertEquals("3.5.1", cluster.getCurrentBrokerSoftwareInfo().getKafkaVersion());
    }

    @Test
    void describeCluster() {
        MskCluster created = mskService.createCluster("test-cluster");
        MskCluster described = mskService.describeCluster(created.getClusterArn());
        assertEquals(created.getClusterArn(), described.getClusterArn());
    }

    @Test
    void listClusters() {
        mskService.createCluster("cluster-1");
        mskService.createCluster("cluster-2");
        List<MskCluster> clusters = mskService.listClusters();
        assertEquals(2, clusters.size());
    }

    @Test
    void sameClusterNameIsAllowedInDifferentRegionsAndListsOnlyCurrentRegion() {
        MskCluster east = mskService.createCluster("shared-name");

        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        MskCluster west = mskService.createCluster("shared-name");

        assertNotEquals(east.getClusterArn(), west.getClusterArn());
        assertTrue(east.getClusterArn().contains(":us-east-1:"));
        assertTrue(west.getClusterArn().contains(":eu-west-1:"));
        assertEquals(List.of(west), mskService.listClusters());

        when(regionResolver.getRegion()).thenReturn("us-east-1");
        assertEquals(List.of(east), mskService.listClusters());
    }

    @Test
    void legacyClusterWithoutResourceRegionRemainsVisibleAfterRegionalIsolation() {
        MskCluster legacy = mskService.createCluster("legacy-cluster");
        legacy.setResourceRegion(null);

        when(regionResolver.getRegion()).thenReturn("eu-west-1");

        assertEquals(List.of(legacy), mskService.listClusters());
        assertEquals(legacy, mskService.describeCluster(legacy.getClusterArn()));
    }

    @Test
    void sameClusterNameIsRejectedWithinOneRegion() {
        mskService.createCluster("shared-name");

        AwsException error = assertThrows(AwsException.class, () -> mskService.createCluster("shared-name"));

        assertEquals("ConflictException", error.getErrorCode());
    }

    @Test
    void clusterCannotBeDescribedOrDeletedFromAnotherRegion() {
        MskCluster east = mskService.createCluster("regional-cluster");

        when(regionResolver.getRegion()).thenReturn("eu-west-1");

        assertThrows(AwsException.class, () -> mskService.describeCluster(east.getClusterArn()));
        assertThrows(AwsException.class, () -> mskService.deleteCluster(east.getClusterArn()));
        assertEquals(0, mskService.listClusters().size());
    }

    @Test
    void configurationsAreRegionalLikeClusters() {
        MskConfiguration east = mskService.createConfiguration("shared-config", "desc", List.of("3.6.0"), "props");

        when(regionResolver.getRegion()).thenReturn("eu-west-1");
        // The same name is free in another region, and each region lists and reads only its own.
        MskConfiguration west = mskService.createConfiguration("shared-config", "desc", List.of("3.6.0"), "props");
        assertEquals(List.of(west), mskService.listConfigurations(null, null).items());
        AwsException describe = assertThrows(AwsException.class,
                () -> mskService.describeConfiguration(east.getArn()));
        assertEquals("BadRequestException", describe.getErrorCode());
        assertThrows(AwsException.class, () -> mskService.listTagsForResource(east.getArn()));

        when(regionResolver.getRegion()).thenReturn("us-east-1");
        assertEquals(List.of(east), mskService.listConfigurations(null, null).items());
        assertEquals(east, mskService.describeConfiguration(east.getArn()));
    }

    @Test
    void deleteCluster() {
        MskCluster cluster = mskService.createCluster("test-cluster");
        mskService.deleteCluster(cluster.getClusterArn());
        assertTrue(mskService.listClusters().isEmpty());
    }

    @Test
    void createClusterStaysCreatingWhileBrokerStarts() {
        MskCluster cluster = startingCluster("docker-cluster");

        assertEquals("localhost:9092", mskService.getBootstrapBrokers(cluster.getClusterArn()));
        assertEquals(ClusterState.CREATING, cluster.getState());
        assertEquals(ClusterState.CREATING,
                mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    @Test
    void createClusterWithoutDockerDaemonStillReachesActive() {
        // tryStartContainer() returns false when no Docker daemon is reachable. The cluster
        // record is metadata, so the create still succeeds, reaches ACTIVE, and reports a
        // placeholder bootstrap address until a daemon appears.
        when(config.services().msk().mock()).thenReturn(false);
        Mockito.doReturn(false).when(redpandaManager).tryStartContainer(Mockito.any());

        MskCluster cluster = mskService.createCluster("no-docker-cluster");

        assertEquals(ClusterState.ACTIVE, cluster.getState());
        assertEquals("localhost:9092", cluster.getBootstrapBrokers());
        assertEquals("no-docker-cluster",
                mskService.describeCluster(cluster.getClusterArn()).getClusterName());
    }

    @Test
    void createClusterPersistsRequestMetadata() {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName("meta-cluster");
        request.setKafkaVersion("3.5.1");
        request.setNumberOfBrokerNodes(3);

        BrokerNodeGroupInfo nodeGroup = new BrokerNodeGroupInfo();
        nodeGroup.setInstanceType("kafka.m5.large");
        nodeGroup.setClientSubnets(List.of("subnet-aaa", "subnet-bbb"));
        nodeGroup.setSecurityGroups(List.of("sg-111"));
        request.setBrokerNodeGroupInfo(nodeGroup);

        EncryptionInTransit encryptionInTransit = new EncryptionInTransit();
        encryptionInTransit.setClientBroker("TLS");
        encryptionInTransit.setInCluster(true);
        EncryptionInfo encryptionInfo = new EncryptionInfo();
        encryptionInfo.setEncryptionInTransit(encryptionInTransit);
        request.setEncryptionInfo(encryptionInfo);

        Sasl sasl = new Sasl();
        Scram scram = new Scram();
        scram.setEnabled(true);
        sasl.setScram(scram);
        ClientAuthentication clientAuthentication = new ClientAuthentication();
        clientAuthentication.setSasl(sasl);
        request.setClientAuthentication(clientAuthentication);

        request.setEnhancedMonitoring("PER_BROKER");
        request.setLoggingInfo(new LoggingInfo());
        ConfigurationInfo configurationInfo = new ConfigurationInfo();
        configurationInfo.setArn("arn:aws:kafka:us-east-1:123456789012:configuration/conf/1");
        configurationInfo.setRevision(2L);
        request.setConfigurationInfo(configurationInfo);
        request.setTags(Map.of("Environment", "example"));

        MskCluster cluster = mskService.createCluster(request);

        assertEquals(3, cluster.getNumberOfBrokerNodes());
        assertEquals("kafka.m5.large", cluster.getBrokerNodeGroupInfo().getInstanceType());
        assertEquals(List.of("subnet-aaa", "subnet-bbb"), cluster.getBrokerNodeGroupInfo().getClientSubnets());
        assertEquals(List.of("sg-111"), cluster.getBrokerNodeGroupInfo().getSecurityGroups());
        assertEquals("TLS", cluster.getEncryptionInfo().getEncryptionInTransit().getClientBroker());
        assertTrue(cluster.getEncryptionInfo().getEncryptionInTransit().getInCluster());
        assertTrue(cluster.getClientAuthentication().getSasl().getScram().getEnabled());
        assertEquals("PER_BROKER", cluster.getEnhancedMonitoring());
        assertNotNull(cluster.getLoggingInfo());
        assertEquals("arn:aws:kafka:us-east-1:123456789012:configuration/conf/1",
                cluster.getCurrentBrokerSoftwareInfo().getConfigurationArn());
        assertEquals(2L, cluster.getCurrentBrokerSoftwareInfo().getConfigurationRevision());
        assertEquals("example", cluster.getTags().get("Environment"));

        MskCluster described = mskService.describeCluster(cluster.getClusterArn());
        assertEquals(3, described.getNumberOfBrokerNodes());
        assertEquals("kafka.m5.large", described.getBrokerNodeGroupInfo().getInstanceType());
        assertEquals("example", described.getTags().get("Environment"));
    }

    @Test
    void createClusterV2MergesTopLevelTagsAndProvisionedFields() {
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("v2-meta-cluster");
        request.setTags(Map.of("Team", "data"));

        ProvisionedRequest provisioned = new ProvisionedRequest();
        provisioned.setKafkaVersion("3.4.0");
        provisioned.setNumberOfBrokerNodes(5);
        BrokerNodeGroupInfo nodeGroup = new BrokerNodeGroupInfo();
        nodeGroup.setInstanceType("kafka.t3.small");
        nodeGroup.setClientSubnets(List.of("subnet-ccc"));
        provisioned.setBrokerNodeGroupInfo(nodeGroup);
        request.setProvisioned(provisioned);

        MskCluster cluster = mskService.createCluster(request);

        assertEquals("v2-meta-cluster", cluster.getClusterName());
        assertEquals("3.4.0", cluster.getCurrentBrokerSoftwareInfo().getKafkaVersion());
        assertEquals(5, cluster.getNumberOfBrokerNodes());
        assertEquals("kafka.t3.small", cluster.getBrokerNodeGroupInfo().getInstanceType());
        assertEquals(List.of("subnet-ccc"), cluster.getBrokerNodeGroupInfo().getClientSubnets());
        assertEquals("data", cluster.getTags().get("Team"));
    }

    @Test
    void createClusterV2MapsProvisionedConfigurationOntoCurrentBrokerSoftwareInfo() {
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("v2-configuration-cluster");

        ProvisionedRequest provisioned = new ProvisionedRequest();
        provisioned.setKafkaVersion("3.6.0");
        ConfigurationInfo configurationInfo = new ConfigurationInfo();
        configurationInfo.setArn("arn:aws:kafka:us-east-1:123456789012:configuration/conf/9");
        configurationInfo.setRevision(4L);
        provisioned.setConfigurationInfo(configurationInfo);
        request.setProvisioned(provisioned);

        MskCluster cluster = mskService.createCluster(request);

        assertEquals("arn:aws:kafka:us-east-1:123456789012:configuration/conf/9",
                cluster.getCurrentBrokerSoftwareInfo().getConfigurationArn());
        assertEquals(4L, cluster.getCurrentBrokerSoftwareInfo().getConfigurationRevision());
    }

    @Test
    void createClusterV2PersistsOpenMonitoringStorageModeAndRebalancing() {
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("v2-open-monitoring-cluster");

        JmxExporter jmxExporter = new JmxExporter();
        jmxExporter.setEnabledInBroker(true);
        Prometheus prometheus = new Prometheus();
        prometheus.setJmxExporter(jmxExporter);
        OpenMonitoring openMonitoring = new OpenMonitoring();
        openMonitoring.setPrometheus(prometheus);
        Rebalancing rebalancing = new Rebalancing();
        rebalancing.setStatus("PAUSED");

        ProvisionedRequest provisioned = new ProvisionedRequest();
        provisioned.setKafkaVersion("3.6.0");
        provisioned.setOpenMonitoring(openMonitoring);
        provisioned.setStorageMode("TIERED");
        provisioned.setRebalancing(rebalancing);
        request.setProvisioned(provisioned);

        MskCluster cluster = mskService.createCluster(request);

        assertTrue(cluster.getOpenMonitoring().getPrometheus().getJmxExporter().getEnabledInBroker());
        assertEquals("TIERED", cluster.getStorageMode());
        assertEquals("PAUSED", cluster.getRebalancing().getStatus());
    }

    @Test
    void createClusterAppliesServerSideDefaultsWhenMembersAreAbsent() {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName("defaults-cluster");
        request.setKafkaVersion("3.6.0");

        MskCluster cluster = mskService.createCluster(request);

        assertEquals("DEFAULT", cluster.getEnhancedMonitoring());
        assertEquals("TLS", cluster.getEncryptionInfo().getEncryptionInTransit().getClientBroker());
        assertTrue(cluster.getEncryptionInfo().getEncryptionInTransit().getInCluster());
    }

    @Test
    void createClusterDefaultsClientBrokerWhenOnlySomeEncryptionMembersAreAbsent() {
        EncryptionInfo onlyEncryptionInfo = new EncryptionInfo();
        CreateClusterRequest withoutTransit = new CreateClusterRequest();
        withoutTransit.setClusterName("partial-encryption-no-transit-cluster");
        withoutTransit.setKafkaVersion("3.6.0");
        withoutTransit.setEncryptionInfo(onlyEncryptionInfo);

        MskCluster withoutTransitCluster = mskService.createCluster(withoutTransit);

        assertEquals("TLS", withoutTransitCluster.getEncryptionInfo().getEncryptionInTransit().getClientBroker());
        assertTrue(withoutTransitCluster.getEncryptionInfo().getEncryptionInTransit().getInCluster());

        EncryptionInTransit onlyInCluster = new EncryptionInTransit();
        onlyInCluster.setInCluster(false);
        EncryptionInfo withoutClientBroker = new EncryptionInfo();
        withoutClientBroker.setEncryptionInTransit(onlyInCluster);
        CreateClusterRequest noClientBroker = new CreateClusterRequest();
        noClientBroker.setClusterName("partial-encryption-no-client-broker-cluster");
        noClientBroker.setKafkaVersion("3.6.0");
        noClientBroker.setEncryptionInfo(withoutClientBroker);

        MskCluster withoutClientBrokerCluster = mskService.createCluster(noClientBroker);

        assertEquals("TLS", withoutClientBrokerCluster.getEncryptionInfo().getEncryptionInTransit().getClientBroker());
        assertFalse(withoutClientBrokerCluster.getEncryptionInfo().getEncryptionInTransit().getInCluster());
    }

    @Test
    void createClusterDoesNotOverrideExplicitlyRequestedEncryptionInTransit() {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName("explicit-encryption-cluster");
        request.setKafkaVersion("3.6.0");
        EncryptionInTransit inTransit = new EncryptionInTransit();
        inTransit.setClientBroker("PLAINTEXT");
        inTransit.setInCluster(false);
        EncryptionInfo encryptionInfo = new EncryptionInfo();
        encryptionInfo.setEncryptionInTransit(inTransit);
        request.setEncryptionInfo(encryptionInfo);

        MskCluster cluster = mskService.createCluster(request);

        assertEquals("PLAINTEXT", cluster.getEncryptionInfo().getEncryptionInTransit().getClientBroker());
        assertFalse(cluster.getEncryptionInfo().getEncryptionInTransit().getInCluster());
    }

    // MskCluster is the shape WalStorage/PersistentStorage/HybridStorage write. All three build
    // their mapper the same way this test does - JavaTimeModule and a date format, no view or
    // mixin - so a @JsonIgnore on the model hides the field from the store, not just from the
    // API: a restart would come back with no bootstrap brokers (breaking GetBootstrapBrokers
    // and the Pipes Kafka source) and no container or volume ID (orphaning the Docker
    // resources). Responses stay clean through MskController's views instead - see
    // MskControllerIntegrationTest#describeClusterDoesNotLeakInternalFields.
    @Test
    void clusterSurvivesTheStorageMapperRoundTripWithItsInternalFields() throws Exception {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName("persistence-cluster");
        request.setKafkaVersion("3.6.0");
        request.setNumberOfBrokerNodes(3);
        request.setTags(Map.of("Environment", "example"));
        MskCluster cluster = mskService.createCluster(request);
        cluster.setContainerId("container-abc");

        ObjectMapper storageMapper = StorageJson.mapper();
        MskCluster reloaded = storageMapper.readValue(storageMapper.writeValueAsString(cluster), MskCluster.class);

        assertEquals(cluster.getBootstrapBrokers(), reloaded.getBootstrapBrokers());
        assertNotNull(reloaded.getBootstrapBrokers());
        assertEquals("container-abc", reloaded.getContainerId());
        assertEquals(cluster.getVolumeId(), reloaded.getVolumeId());
        assertNotNull(reloaded.getVolumeId());
        assertEquals(cluster.getAccountId(), reloaded.getAccountId());
        assertNotNull(reloaded.getAccountId());
        assertEquals(cluster.getResourceRegion(), reloaded.getResourceRegion());
        assertNotNull(reloaded.getResourceRegion());

        // and the client-facing metadata survives too
        assertEquals(3, reloaded.getNumberOfBrokerNodes());
        assertEquals("example", reloaded.getTags().get("Environment"));
        assertEquals("3.6.0", reloaded.getCurrentBrokerSoftwareInfo().getKafkaVersion());
    }

    @Test
    void createConfiguration() {
        MskConfiguration configuration = mskService.createConfiguration(
                "test-config", "a test config", List.of("3.6.0"), "auto.create.topics.enable=true");

        assertNotNull(configuration);
        assertEquals("test-config", configuration.getName());
        assertEquals(ConfigurationState.ACTIVE, configuration.getState());
        assertTrue(configuration.getArn().contains("test-config"));
        assertNotNull(configuration.getLatestRevision());
        assertEquals(1L, configuration.getLatestRevision().getRevision());
        assertEquals("auto.create.topics.enable=true",
                configuration.getServerPropertiesByRevision().get(1L));
    }

    @Test
    void createConfigurationRejectsMissingName() {
        assertThrows(AwsException.class, () ->
                mskService.createConfiguration(null, "desc", List.of("3.6.0"), "props"));
    }

    @Test
    void createConfigurationRejectsInvalidNamePattern() {
        assertThrows(AwsException.class, () ->
                mskService.createConfiguration("bad name!", "desc", List.of("3.6.0"), "props"));
    }

    @Test
    void createConfigurationRejectsMissingServerProperties() {
        assertThrows(AwsException.class, () ->
                mskService.createConfiguration("test-config", "desc", List.of("3.6.0"), null));
    }

    @Test
    void createConfigurationAcceptsEmptyServerProperties() {
        // A zero-length blob means "no property overrides" - Gruntwork's msk module joins a
        // map that defaults to {} and creates aws_msk_configuration unconditionally.
        MskConfiguration configuration = mskService.createConfiguration(
                "empty-props-config", "desc", List.of("3.6.0"), "");

        assertEquals("", configuration.getServerPropertiesByRevision().get(1L));
        assertEquals(ConfigurationState.ACTIVE, configuration.getState());
    }

    @Test
    void createConfigurationAcceptsNonEmptyServerProperties() {
        MskConfiguration configuration = mskService.createConfiguration(
                "props-config", "desc", List.of("3.6.0"), "num.partitions=3");

        assertEquals("num.partitions=3", configuration.getServerPropertiesByRevision().get(1L));
    }

    @Test
    void createConfigurationRejectsDuplicateName() {
        mskService.createConfiguration("test-config", "desc", List.of("3.6.0"), "props");
        assertThrows(AwsException.class, () ->
                mskService.createConfiguration("test-config", "desc", List.of("3.6.0"), "props"));
    }

    @Test
    void describeConfiguration() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props");
        MskConfiguration described = mskService.describeConfiguration(created.getArn());
        assertEquals(created.getArn(), described.getArn());
    }

    @Test
    void describeConfigurationUnknownArnThrowsBadRequest() {
        // Real MSK uses BadRequestException with this message for unknown configuration ARNs;
        // terraform-provider-aws substring-matches it to detect a deleted configuration.
        AwsException ex = assertThrows(AwsException.class, () ->
                mskService.describeConfiguration("arn:aws:kafka:us-east-1:000000000000:configuration/missing/id"));
        assertEquals("BadRequestException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Configuration ARN does not exist"));
    }

    @Test
    void listConfigurations() {
        mskService.createConfiguration("config-1", "desc", List.of("3.6.0"), "props");
        mskService.createConfiguration("config-2", "desc", List.of("3.6.0"), "props");
        List<MskConfiguration> configurations = mskService.listConfigurations(null, null).items();
        assertEquals(2, configurations.size());
    }

    @Test
    void listConfigurationsPaginatesWithMaxResultsAndNextToken() {
        mskService.createConfiguration("config-1", "desc", List.of("3.6.0"), "props");
        mskService.createConfiguration("config-2", "desc", List.of("3.6.0"), "props");
        mskService.createConfiguration("config-3", "desc", List.of("3.6.0"), "props");

        PaginatedResult<MskConfiguration> firstPage = mskService.listConfigurations(2, null);
        assertEquals(2, firstPage.items().size());
        assertNotNull(firstPage.nextToken());

        PaginatedResult<MskConfiguration> secondPage = mskService.listConfigurations(2, firstPage.nextToken());
        assertEquals(1, secondPage.items().size());
        assertNull(secondPage.nextToken());
    }

    @Test
    void listConfigurationsRejectsMaxResultsAboveLimit() {
        assertThrows(AwsException.class, () -> mskService.listConfigurations(101, null));
    }

    @Test
    void listConfigurationsRejectsZeroMaxResults() {
        // AWS declares MaxResults with a minimum of 1; 0 is a real out-of-range value, not a
        // synonym for "omitted" (that's represented by null instead).
        AwsException ex = assertThrows(AwsException.class, () -> mskService.listConfigurations(0, null));
        assertEquals("BadRequestException", ex.getErrorCode());
    }

    @Test
    void listConfigurationsRejectsInvalidNextToken() {
        assertThrows(AwsException.class, () -> mskService.listConfigurations(null, "not-a-valid-token!!"));
    }

    @Test
    void deleteConfiguration() {
        MskConfiguration configuration = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props");
        mskService.deleteConfiguration(configuration.getArn());
        assertTrue(mskService.listConfigurations(null, null).items().isEmpty());
    }

    @Test
    void describeConfigurationAfterDeleteThrowsBadRequest() {
        MskConfiguration configuration = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props");
        mskService.deleteConfiguration(configuration.getArn());

        AwsException ex = assertThrows(AwsException.class, () ->
                mskService.describeConfiguration(configuration.getArn()));
        assertEquals("BadRequestException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("Configuration ARN does not exist"));
    }

    @Test
    void updateConfiguration() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "v1 desc", List.of("3.6.0"), "auto.create.topics.enable=true");

        MskConfiguration updated = mskService.updateConfiguration(
                created.getArn(), "v2 desc", "auto.create.topics.enable=false");

        assertEquals(2L, updated.getLatestRevision().getRevision());
        assertEquals("v2 desc", updated.getLatestRevision().getDescription());
        // Revision 1 is untouched - update appends, it doesn't overwrite.
        assertEquals("auto.create.topics.enable=true", updated.getServerPropertiesByRevision().get(1L));
        assertEquals("auto.create.topics.enable=false", updated.getServerPropertiesByRevision().get(2L));
        assertEquals(2, updated.getRevisions().size());
    }

    @Test
    void updateConfigurationRejectsMissingServerProperties() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props");
        assertThrows(AwsException.class, () ->
                mskService.updateConfiguration(created.getArn(), "desc", null));
    }

    @Test
    void updateConfigurationAcceptsEmptyServerProperties() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "num.partitions=3");

        MskConfiguration updated = mskService.updateConfiguration(created.getArn(), "cleared", "");

        assertEquals(2L, updated.getLatestRevision().getRevision());
        assertEquals("", updated.getServerPropertiesByRevision().get(2L));
    }

    @Test
    void updateConfigurationAcceptsNonEmptyServerProperties() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "");

        MskConfiguration updated = mskService.updateConfiguration(
                created.getArn(), "desc", "num.partitions=3");

        assertEquals("num.partitions=3", updated.getServerPropertiesByRevision().get(2L));
    }

    @Test
    void updateConfigurationUnknownArnThrowsBadRequest() {
        AwsException ex = assertThrows(AwsException.class, () ->
                mskService.updateConfiguration(
                        "arn:aws:kafka:us-east-1:000000000000:configuration/missing/id", "desc", "props"));
        assertEquals("BadRequestException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Configuration ARN does not exist"));
    }

    @Test
    void listConfigurationRevisions() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props-v1");
        mskService.updateConfiguration(created.getArn(), "desc v2", "props-v2");
        mskService.updateConfiguration(created.getArn(), "desc v3", "props-v3");

        List<ConfigurationRevision> revisions =
                mskService.listConfigurationRevisions(created.getArn(), null, null).items();
        assertEquals(3, revisions.size());
        assertEquals(1L, revisions.get(0).getRevision());
        assertEquals(3L, revisions.get(2).getRevision());
    }

    @Test
    void listConfigurationRevisionsPaginates() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props-v1");
        mskService.updateConfiguration(created.getArn(), "desc v2", "props-v2");
        mskService.updateConfiguration(created.getArn(), "desc v3", "props-v3");

        PaginatedResult<ConfigurationRevision> firstPage =
                mskService.listConfigurationRevisions(created.getArn(), 2, null);
        assertEquals(2, firstPage.items().size());
        assertNotNull(firstPage.nextToken());

        PaginatedResult<ConfigurationRevision> secondPage =
                mskService.listConfigurationRevisions(created.getArn(), 2, firstPage.nextToken());
        assertEquals(1, secondPage.items().size());
        assertEquals(3L, secondPage.items().getFirst().getRevision());
    }

    @Test
    void describeConfigurationRevisionReturnsServerPropertiesForThatRevision() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props-v1");
        mskService.updateConfiguration(created.getArn(), "desc v2", "props-v2");

        ConfigurationRevisionDetail rev1 = mskService.describeConfigurationRevision(created.getArn(), 1L);
        assertEquals("props-v1", rev1.getServerProperties());
        assertEquals("desc", rev1.getDescription());

        ConfigurationRevisionDetail rev2 = mskService.describeConfigurationRevision(created.getArn(), 2L);
        assertEquals("props-v2", rev2.getServerProperties());
        assertEquals("desc v2", rev2.getDescription());
    }

    @Test
    void describeConfigurationRevisionNotFoundThrows() {
        MskConfiguration created = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "props");
        assertThrows(AwsException.class, () ->
                mskService.describeConfigurationRevision(created.getArn(), 99L));
    }

    // StorageBackend persists this model via plain Jackson serialization (PersistentStorage,
    // HybridStorage, WalStorage all call ObjectMapper#writeValue on it directly), so
    // serverProperties must round-trip through JSON or persistent/hybrid/wal storage modes
    // silently discard the broker configuration on reload.
    @Test
    void configurationServerPropertiesSurvivesJsonRoundTrip() throws Exception {
        MskConfiguration configuration = mskService.createConfiguration(
                "test-config", "desc", List.of("3.6.0"), "auto.create.topics.enable=true");

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String json = mapper.writeValueAsString(configuration);
        MskConfiguration restored = mapper.readValue(json, MskConfiguration.class);

        assertEquals("auto.create.topics.enable=true",
                restored.getServerPropertiesByRevision().get(1L));
    }

    // A configuration persisted by the pre-revision-history schema stored "latestRevision" and
    // a flat "serverProperties" instead of a revision list. Both are mapped back onto revision 1
    // as it loads - otherwise the entry would come back with getLatestRevision() == null, and
    // AWS marks Configuration's LatestRevision required, so DescribeConfiguration and
    // ListConfigurations would emit a required member as an explicit null for it.
    @Test
    void preRevisionHistorySchemaMigratesOntoRevisionOne() throws Exception {
        String oldSchemaJson = """
                {
                  "arn": "arn:aws:kafka:us-east-1:000000000000:configuration/legacy/id",
                  "name": "legacy",
                  "description": "desc",
                  "kafkaVersions": ["3.6.0"],
                  "state": "ACTIVE",
                  "creationTime": 1700000000,
                  "latestRevision": {"revision": 1, "creationTime": 1700000000, "description": "desc"},
                  "serverProperties": "auto.create.topics.enable=true"
                }
                """;

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        MskConfiguration restored = mapper.readValue(oldSchemaJson, MskConfiguration.class);

        assertEquals("legacy", restored.getName());
        assertNotNull(restored.getLatestRevision());
        assertEquals(1L, restored.getLatestRevision().getRevision());
        assertEquals("desc", restored.getLatestRevision().getDescription());
        assertEquals(1, restored.getRevisions().size());
        assertEquals("auto.create.topics.enable=true",
                restored.getServerPropertiesByRevision().get(1L));
    }

    // Jackson calls the two legacy setters in whatever order the keys sit in the file, so the
    // migration cannot assume "serverProperties" is read before "latestRevision". Same fixture
    // as above with the two keys swapped.
    @Test
    void preRevisionHistorySchemaMigratesRegardlessOfKeyOrder() throws Exception {
        String oldSchemaJson = """
                {
                  "serverProperties": "auto.create.topics.enable=true",
                  "latestRevision": {"revision": 1, "creationTime": 1700000000, "description": "desc"},
                  "arn": "arn:aws:kafka:us-east-1:000000000000:configuration/legacy/id",
                  "name": "legacy",
                  "kafkaVersions": ["3.6.0"],
                  "state": "ACTIVE",
                  "creationTime": 1700000000
                }
                """;

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        MskConfiguration restored = mapper.readValue(oldSchemaJson, MskConfiguration.class);

        assertEquals(1, restored.getRevisions().size());
        assertEquals("auto.create.topics.enable=true",
                restored.getServerPropertiesByRevision().get(1L));
    }

    // serverPropertiesByRevision is a ConcurrentHashMap, which rejects null values, and
    // DescribeConfigurationRevision base64-encodes what it finds without a null check - so a
    // legacy entry missing serverProperties has to migrate to an empty string, not a null.
    @Test
    void preRevisionHistorySchemaWithoutServerPropertiesMigratesToEmptyProperties() throws Exception {
        String oldSchemaJson = """
                {
                  "arn": "arn:aws:kafka:us-east-1:000000000000:configuration/legacy/id",
                  "name": "legacy",
                  "kafkaVersions": ["3.6.0"],
                  "state": "ACTIVE",
                  "creationTime": 1700000000,
                  "latestRevision": {"revision": 1, "creationTime": 1700000000}
                }
                """;

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        MskConfiguration restored = mapper.readValue(oldSchemaJson, MskConfiguration.class);

        assertEquals(1L, restored.getLatestRevision().getRevision());
        assertEquals("", restored.getServerPropertiesByRevision().get(1L));
    }

    // The migration adds setters for the two old key names; it must not also start writing them
    // back out, or a file saved today would load as a legacy entry tomorrow.
    @Test
    void migrationDoesNotReintroduceLegacyKeysOnSerialization() throws Exception {
        MskConfiguration created = mskService.createConfiguration(
                "round-trip", "v1", List.of("3.6.0"), "props-v1");

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String json = mapper.writeValueAsString(created);

        assertFalse(json.contains("latestRevision"));
        assertFalse(json.contains("legacyServerProperties"));
        assertFalse(json.contains("legacyRevisionNumber"));
        // The per-revision map keeps its own name; only the flat legacy key must be gone.
        assertTrue(json.contains("serverPropertiesByRevision"));
    }

    // The whole point of the migration: a pre-revision-history entry is updatable again rather
    // than being rejected for the rest of its life.
    @Test
    void updateConfigurationOnMigratedPreRevisionHistoryEntryAppendsRevisionTwo() throws Exception {
        String oldSchemaJson = """
                {
                  "arn": "arn:aws:kafka:us-east-1:000000000000:configuration/legacy/id",
                  "name": "legacy",
                  "kafkaVersions": ["3.6.0"],
                  "state": "ACTIVE",
                  "creationTime": 1700000000,
                  "latestRevision": {"revision": 1, "creationTime": 1700000000},
                  "serverProperties": "props"
                }
                """;
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        MskConfiguration legacy = mapper.readValue(oldSchemaJson, MskConfiguration.class);
        // Seed the service's own backing store directly - the point of this test is what
        // happens when MskService reads back an already-persisted legacy entry, not what
        // happens to an object that was merely deserialized in isolation.
        configurationStorage.put(legacy.getArn(), legacy);

        MskConfiguration updated = mskService.updateConfiguration(legacy.getArn(), "new desc", "new-props");

        assertEquals(2L, updated.getLatestRevision().getRevision());
        assertEquals(2, updated.getRevisions().size());
        // Revision 1's migrated properties survive the update rather than being overwritten.
        assertEquals("props", updated.getServerPropertiesByRevision().get(1L));
        assertEquals("new-props", updated.getServerPropertiesByRevision().get(2L));
    }

    // Nothing the emulator has ever written looks like this, but the guard in
    // updateConfiguration still has to hold for a store that carries no revision data at all -
    // hand-edited, or an entry whose latestRevision was explicitly null.
    @Test
    void updateConfigurationWithNoRevisionDataAtAllStillThrowsInsteadOfNpe() throws Exception {
        String noRevisionJson = """
                {
                  "arn": "arn:aws:kafka:us-east-1:000000000000:configuration/legacy/id",
                  "name": "legacy",
                  "kafkaVersions": ["3.6.0"],
                  "state": "ACTIVE",
                  "creationTime": 1700000000,
                  "latestRevision": null
                }
                """;
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        MskConfiguration broken = mapper.readValue(noRevisionJson, MskConfiguration.class);
        assertNull(broken.getLatestRevision());
        configurationStorage.put(broken.getArn(), broken);

        AwsException ex = assertThrows(AwsException.class, () -> {
            mskService.updateConfiguration(broken.getArn(), "new desc", "new-props");
        });
        assertEquals("BadRequestException", ex.getErrorCode());
    }

    @Test
    void concurrentUpdatesProduceDistinctRevisionsWithoutOverwritingServerProperties() throws InterruptedException {
        MskConfiguration created = mskService.createConfiguration(
                "concurrent-config", "v0", List.of("3.6.0"), "props-v0");

        int updates = 16;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        for (int i = 0; i < updates; i++) {
            int idx = i;
            pool.submit(() -> mskService.updateConfiguration(created.getArn(), "v" + idx, "props-" + idx));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "updates did not finish");

        MskConfiguration finalState = mskService.describeConfiguration(created.getArn());
        List<Long> revisionNumbers = finalState.getRevisions().stream()
                .map(ConfigurationRevision::getRevision).toList();

        assertEquals(1 + updates, revisionNumbers.size(), "revision count");
        assertEquals(revisionNumbers.size(), new HashSet<>(revisionNumbers).size(),
                "duplicate revision numbers were assigned");
        for (long revision : revisionNumbers) {
            assertNotNull(finalState.getServerPropertiesByRevision().get(revision),
                    "revision " + revision + " lost its serverProperties");
        }
    }

    // ── Tags ─────────────────────────────────────────────────────────────────────────────

    @Test
    void tagAndUntagResourceWorkOnClusters() {
        MskCluster cluster = mskService.createCluster("tagged-cluster");
        mskService.tagResource(cluster.getClusterArn(), Map.of("Environment", "example"));
        assertEquals("example", mskService.listTagsForResource(cluster.getClusterArn()).get("Environment"));

        mskService.untagResource(cluster.getClusterArn(), List.of("Environment"));
        assertTrue(mskService.listTagsForResource(cluster.getClusterArn()).isEmpty());
    }

    // AWS tags no MSK configuration and refuses its ARN on the tag operations; configuration-tags keeps Floci's
    // earlier tagging of them.
    @Test
    void configurationTagsAreRefusedUnlessOptedIn() {
        MskConfiguration configuration = mskService.createConfiguration(
                "tagged-config", "d", List.of("3.6.0"), "auto.create.topics.enable=true");
        String arn = configuration.getArn();
        for (Runnable call : List.<Runnable>of(() -> mskService.tagResource(arn, Map.of("Owner", "platform")),
                () -> mskService.untagResource(arn, List.of("Owner")), () -> mskService.listTagsForResource(arn))) {
            AwsException refused = assertThrows(AwsException.class, call::run);
            assertEquals("BadRequestException", refused.getErrorCode());
            assertEquals("Invalid input resource arn", refused.getMessage());
            assertEquals(400, refused.getHttpStatus());
        }

        when(config.services().msk().configurationTags()).thenReturn(true);
        mskService.tagResource(arn, Map.of("Owner", "platform"));
        assertEquals("platform", mskService.listTagsForResource(arn).get("Owner"));
        mskService.untagResource(arn, List.of("Owner"));
        assertTrue(mskService.listTagsForResource(arn).isEmpty());
    }

    // createCluster stores whatever map the request carried, which for an immutable Map.of would
    // reject an in-place putAll - the tag write has to copy instead.
    @Test
    void tagResourceCanExtendAnImmutableTagMapSetAtCreateTime() {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName("immutable-tags-cluster");
        request.setTags(Map.of("Environment", "example"));
        MskCluster cluster = mskService.createCluster(request);

        mskService.tagResource(cluster.getClusterArn(), Map.of("Team", "data"));

        Map<String, String> tags = mskService.listTagsForResource(cluster.getClusterArn());
        assertEquals("example", tags.get("Environment"));
        assertEquals("data", tags.get("Team"));
    }

    @Test
    void tagOperationsOnAnUnknownArnAreNotFound() {
        String missing = "arn:aws:kafka:us-east-1:000000000000:cluster/nope/id";
        assertThrows(AwsException.class, () -> mskService.listTagsForResource(missing));
        assertThrows(AwsException.class, () -> mskService.tagResource(missing, Map.of("a", "b")));
        assertThrows(AwsException.class, () -> mskService.untagResource(missing, List.of("a")));
    }

    @Test
    void configurationKeepsTagsAndAccountIdAcrossTheStorageMapperRoundTrip() throws Exception {
        when(config.services().msk().configurationTags()).thenReturn(true);
        MskConfiguration configuration = mskService.createConfiguration(
                "persisted-config", "d", List.of("3.6.0"), "auto.create.topics.enable=true");
        mskService.tagResource(configuration.getArn(), Map.of("Owner", "platform"));
        MskConfiguration tagged = mskService.describeConfiguration(configuration.getArn());

        ObjectMapper storageMapper = StorageJson.mapper();
        MskConfiguration reloaded = storageMapper.readValue(
                storageMapper.writeValueAsString(tagged), MskConfiguration.class);

        assertEquals("platform", reloaded.getTags().get("Owner"));
        assertEquals(tagged.getAccountId(), reloaded.getAccountId());
        assertNotNull(reloaded.getAccountId());
    }

    // ── CreateCluster validation ─────────────────────────────────────────────────────────

    @Test
    void createClusterRejectsAMissingOrOversizedClusterName() {
        CreateClusterRequest noName = new CreateClusterRequest();
        noName.setKafkaVersion("3.6.0");
        assertThrows(AwsException.class, () -> mskService.createCluster(noName));

        CreateClusterRequest longName = new CreateClusterRequest();
        longName.setClusterName("c".repeat(65));
        assertThrows(AwsException.class, () -> mskService.createCluster(longName));
    }

    @Test
    void createClusterRejectsOnlyNonsensicalBrokerCountsAndOutOfRangeVolumeSize() {
        // No upper bound: the SDK model says 15, but the REST reference documents no maximum and
        // the quota page allows 30 (ZooKeeper) / 60 (KRaft), adjustable upward.
        CreateClusterRequest manyBrokers = new CreateClusterRequest();
        manyBrokers.setClusterName("many-brokers");
        manyBrokers.setNumberOfBrokerNodes(30);
        assertEquals(30, mskService.createCluster(manyBrokers).getNumberOfBrokerNodes());

        CreateClusterRequest tooFew = new CreateClusterRequest();
        tooFew.setClusterName("too-few");
        tooFew.setNumberOfBrokerNodes(0);
        assertThrows(AwsException.class, () -> mskService.createCluster(tooFew));

        CreateClusterRequest badVolume = new CreateClusterRequest();
        badVolume.setClusterName("bad-volume");
        EbsStorageInfo ebs = new EbsStorageInfo();
        ebs.setVolumeSize(16385);
        StorageInfo storageInfo = new StorageInfo();
        storageInfo.setEbsStorageInfo(ebs);
        BrokerNodeGroupInfo nodeGroup = new BrokerNodeGroupInfo();
        nodeGroup.setStorageInfo(storageInfo);
        badVolume.setBrokerNodeGroupInfo(nodeGroup);
        assertThrows(AwsException.class, () -> mskService.createCluster(badVolume));
    }

    @Test
    void createClusterRejectsUnknownEnumValuesButAcceptsTheDocumentedOnes() {
        CreateClusterRequest bad = new CreateClusterRequest();
        bad.setClusterName("bad-monitoring");
        bad.setEnhancedMonitoring("SOMETIMES");
        assertThrows(AwsException.class, () -> mskService.createCluster(bad));

        CreateClusterRequest good = new CreateClusterRequest();
        good.setClusterName("good-monitoring");
        good.setEnhancedMonitoring("PER_TOPIC_PER_PARTITION");
        good.setStorageMode("TIERED");
        assertEquals("PER_TOPIC_PER_PARTITION", mskService.createCluster(good).getEnhancedMonitoring());
    }

    // ── Serverless ───────────────────────────────────────────────────────────────────────

    @Test
    void createClusterV2CreatesAServerlessClusterWithoutProvisionedMetadata() {
        VpcConfig vpcConfig = new VpcConfig();
        vpcConfig.setSubnetIds(List.of("subnet-aaa"));
        Serverless serverless = new Serverless();
        serverless.setVpcConfigs(List.of(vpcConfig));

        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("serverless-cluster");
        request.setServerless(serverless);

        MskCluster cluster = mskService.createCluster(request);

        assertTrue(mskService.isServerless(cluster));
        assertEquals("SERVERLESS", cluster.getClusterType());
        assertEquals(List.of("subnet-aaa"), cluster.getServerless().getVpcConfigs().get(0).getSubnetIds());
        assertNull(cluster.getBrokerNodeGroupInfo());
        assertNull(cluster.getCurrentBrokerSoftwareInfo());
        assertEquals(0, cluster.getNumberOfBrokerNodes());
    }

    @Test
    void v1ReadsExcludeServerlessClusters() {
        Serverless serverless = new Serverless();
        serverless.setVpcConfigs(List.of(new VpcConfig()));
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("serverless-cluster");
        request.setServerless(serverless);
        MskCluster serverlessCluster = mskService.createCluster(request);

        mskService.createCluster("provisioned-cluster");

        assertThrows(AwsException.class, () -> mskService.describeClusterV1(serverlessCluster.getClusterArn()));
        assertEquals(2, mskService.listClusters().size());
        assertEquals(1, mskService.listProvisionedClusters().size());
        assertEquals("provisioned-cluster", mskService.listProvisionedClusters().get(0).getClusterName());
    }

    @Test
    void createClusterV2RejectsBothProvisionedAndServerless() {
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("both-shapes");
        request.setProvisioned(new ProvisionedRequest());
        request.setServerless(new Serverless());

        assertThrows(AwsException.class, () -> mskService.createCluster(request));
    }

    @Test
    void createServerlessClusterWithoutDockerDaemonStillReachesActive() {
        when(config.services().msk().mock()).thenReturn(false);
        Mockito.doThrow(new RuntimeException("Cannot connect to the Docker daemon"))
                .when(redpandaManager).startContainer(Mockito.any());
        Mockito.doReturn(false).when(redpandaManager).tryStartContainer(Mockito.any());

        Serverless serverless = new Serverless();
        serverless.setVpcConfigs(List.of(new VpcConfig()));
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("no-docker-serverless");
        request.setServerless(serverless);

        MskCluster cluster = mskService.createCluster(request);

        assertEquals(ClusterState.ACTIVE, cluster.getState());
        assertEquals("localhost:9092", cluster.getBootstrapBrokers());
        assertEquals(ClusterState.ACTIVE,
                mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    private MskCluster startingCluster(String name) {
        when(config.services().msk().mock()).thenReturn(false);
        Mockito.doAnswer(invocation -> {
            invocation.getArgument(0, MskCluster.class).setBootstrapBrokers("localhost:9092");
            return true;
        }).when(redpandaManager).tryStartContainer(Mockito.any());
        return mskService.createCluster(name);
    }

    private MskCluster runningCluster(String name) {
        MskCluster cluster = startingCluster(name);
        cluster.setState(ClusterState.ACTIVE);
        return cluster;
    }

    @Test
    void restoreStartsAClustersBrokerAgainAndReportsItActiveOnceItAnswers() {
        MskCluster cluster = runningCluster("restored");
        Mockito.doAnswer(invocation -> {
            MskCluster restored = invocation.getArgument(0, MskCluster.class);
            assertEquals(ClusterState.REBOOTING_BROKER, restored.getState());
            restored.setBootstrapBrokers("localhost:9093");
            return true;
        }).when(redpandaManager).tryStartContainer(Mockito.any());

        mskService.restorePersistedRuntime().join();

        MskCluster restored = mskService.describeCluster(cluster.getClusterArn());
        assertEquals("localhost:9093", restored.getBootstrapBrokers());
        assertEquals(ClusterState.REBOOTING_BROKER, restored.getState());
        when(redpandaManager.isReady(Mockito.any())).thenReturn(true);
        mskService.checkReadiness(restored);
        assertEquals(ClusterState.ACTIVE, mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    @Test
    void restoreTriesEveryClusterAndFailsTheOnesWhoseBrokerDoesNotStart() {
        MskCluster broken = runningCluster("broken");
        assertEquals("localhost:9092", mskService.getBootstrapBrokers(broken.getClusterArn()));
        MskCluster healthy = runningCluster("healthy");
        Mockito.doAnswer(invocation -> {
            if ("broken".equals(invocation.getArgument(0, MskCluster.class).getClusterName())) {
                throw new IllegalStateException("no space left");
            }
            return true;
        }).when(redpandaManager).tryStartContainer(Mockito.any());

        assertThrows(CompletionException.class, () -> mskService.restorePersistedRuntime().join());

        assertEquals(ClusterState.FAILED, mskService.describeCluster(broken.getClusterArn()).getState());
        assertEquals(ClusterState.REBOOTING_BROKER, mskService.describeCluster(healthy.getClusterArn()).getState());
        assertNoBootstrapBrokers(broken, "FAILED");
        assertEquals("localhost:9092", mskService.getBootstrapBrokers(healthy.getClusterArn()));
    }

    @Test
    void restoreStartsNoBrokerInMockMode() {
        mskService.createCluster("mocked");

        mskService.restorePersistedRuntime().join();

        Mockito.verify(redpandaManager, Mockito.never()).tryStartContainer(Mockito.any());
        assertEquals(ClusterState.ACTIVE, mskService.listClusters().getFirst().getState());
    }

    @Test
    void aShutdownDuringTheRestoreStartsNoFurtherBroker() {
        runningCluster("stopped");
        mskService.shutdown();
        Mockito.clearInvocations(redpandaManager);

        mskService.restorePersistedRuntime().join();

        Mockito.verify(redpandaManager, Mockito.never()).tryStartContainer(Mockito.any());
    }

    @Test
    void aRestoreWithoutDockerFailsAClusterThatHadABroker() {
        MskCluster cluster = runningCluster("no-docker");
        cluster.setContainerId("broker");
        Mockito.doReturn(false).when(redpandaManager).tryStartContainer(Mockito.any());

        assertThrows(CompletionException.class, () -> mskService.restorePersistedRuntime().join());

        assertEquals(ClusterState.FAILED, mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    @Test
    void aRestoreWithoutDockerKeepsAClusterCreatedWithoutABrokerActive() {
        MskCluster cluster = runningCluster("metadata-only");
        Mockito.doReturn(false).when(redpandaManager).tryStartContainer(Mockito.any());

        mskService.restorePersistedRuntime().join();

        assertEquals(ClusterState.ACTIVE, mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    @Test
    void aRestoreThatFailsAfterItsBrokerStartedRemovesTheBroker() {
        MskCluster cluster = runningCluster("half-started");
        Mockito.doAnswer(invocation -> {
            invocation.getArgument(0, MskCluster.class).setContainerId("new-broker");
            throw new IllegalStateException("no log stream");
        }).when(redpandaManager).tryStartContainer(Mockito.any());

        assertThrows(CompletionException.class, () -> mskService.restorePersistedRuntime().join());

        Mockito.verify(redpandaManager).stopContainer(cluster);
        assertEquals(ClusterState.FAILED, mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    @Test
    void aRestoredClusterWhoseBrokerExitsBeforeItAnswersIsFailed() {
        MskCluster cluster = runningCluster("exited");
        mskService.restorePersistedRuntime().join();
        when(redpandaManager.hasBrokerExited(Mockito.any())).thenReturn(true);

        mskService.checkReadiness(cluster);

        assertEquals(ClusterState.FAILED, mskService.describeCluster(cluster.getClusterArn()).getState());
    }

    @Test
    void aClusterDeletedWhileItsBrokerIsAskedIsNotStoredBack() {
        MskCluster cluster = runningCluster("deleted");
        mskService.restorePersistedRuntime().join();
        when(redpandaManager.isReady(Mockito.any())).thenAnswer(invocation -> {
            mskService.deleteCluster(cluster.getClusterArn());
            return true;
        });

        mskService.checkReadiness(cluster);

        assertTrue(mskService.listClusters().isEmpty());
    }

    @Test
    void restoreStartsTheBrokerOfAClusterStoredWithoutAnAccount() {
        String arn = "arn:aws:kafka:us-east-1:000000000000:cluster/older/7d0f1c9e-0000-0000-0000-000000000000-1";
        MskCluster older = new MskCluster(arn, "older", "3.6.0");
        older.setState(ClusterState.ACTIVE);
        InMemoryStorage<String, MskCluster> raw = new InMemoryStorage<>();
        raw.put(arn, older);
        Mockito.doReturn(new AccountAwareStorageBackend<>(raw, null, "000000000000")).when(storageFactory)
                .create(Mockito.anyString(), Mockito.eq("msk-clusters.json"), Mockito.any());
        when(config.services().msk().mock()).thenReturn(false);
        Mockito.doReturn(true).when(redpandaManager).tryStartContainer(Mockito.any());
        MskService restarted = new MskService(storageFactory, config, regionResolver, redpandaManager,
                brokerAddresses);

        restarted.restorePersistedRuntime().join();

        Mockito.verify(redpandaManager).tryStartContainer(older);
        assertEquals(ClusterState.REBOOTING_BROKER,
                restarted.getClusterForAccount("000000000000", arn).orElseThrow().getState());
    }

    @Test
    void restoreServesAMonitoredClustersBrokersInItsVpcAgain() {
        brokersRun();
        when(redpandaManager.startNodeExporter(Mockito.any())).thenReturn("exporter-1", "exporter-2");
        when(redpandaManager.siblingBroker(Mockito.any()))
                .thenReturn(Optional.of(new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4")),
                        Optional.of(new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.9")));
        when(brokerAddresses.inVpc(Mockito.any())).thenReturn(true);
        MskCluster cluster = mskService.createCluster(monitoredRequest("monitored", 2, List.of("subnet-aaa")));

        mskService.restorePersistedRuntime().join();

        assertEquals("exporter-2", mskService.describeCluster(cluster.getClusterArn()).getNodeExporterContainerId());
        Mockito.verify(brokerAddresses).serve(Mockito.any(), Mockito.eq("172.17.0.9"));
    }

    @Test
    void aResetDuringTheRestoreStartsNoFurtherBroker() {
        runningCluster("first");
        runningCluster("second");
        Mockito.clearInvocations(redpandaManager);
        Mockito.doAnswer(invocation -> {
            mskService.beforeReset();
            return true;
        }).when(redpandaManager).tryStartContainer(Mockito.any());

        mskService.restorePersistedRuntime().join();

        Mockito.verify(redpandaManager, Mockito.times(1)).tryStartContainer(Mockito.any());
    }

    @Test
    void aResetDiscardsTheRelaysARestoreServedAfterTheTeardownRemovedThem() {
        MskCluster cluster = runningCluster("served");
        mskService.restorePersistedRuntime().join();

        mskService.beforeReset();

        InOrder order = Mockito.inOrder(brokerAddresses, redpandaManager);
        order.verify(brokerAddresses).discard(cluster);
        order.verify(redpandaManager).stopContainer(cluster);
    }

    // ── ListNodes and open monitoring ────────────────────────────────────────────────────

    // Catches: brokers listed without the subnet, name and address a scraper's configuration is written from.
    @Test
    void listNodesReportsEachBrokerWithItsSubnetNameAndServedAddress() {
        MskCluster cluster = mskService.createCluster(monitoredRequest("nodes-cluster", 3,
                List.of("subnet-aaa", "subnet-bbb")));
        when(brokerAddresses.address(Mockito.any(), Mockito.eq(2))).thenReturn(Optional.of("10.0.1.21"));

        PaginatedResult<MskService.BrokerNode> page = mskService.listNodes(cluster.getClusterArn(), null, null);

        assertEquals(List.of(1, 2, 3), page.items().stream().map(MskService.BrokerNode::brokerId).toList());
        assertEquals(List.of("subnet-aaa", "subnet-bbb", "subnet-aaa"),
                page.items().stream().map(MskService.BrokerNode::clientSubnet).toList());
        assertEquals(MskBrokerAddresses.brokerHost(cluster, 1), page.items().getFirst().endpoint());
        assertNull(page.items().getFirst().address(), "a broker not served in its VPC has no address there");
        assertEquals("10.0.1.21", page.items().get(1).address());
        assertNull(page.nextToken());
    }

    // Catches: a page token ordering broker 10 before broker 2, which skips or repeats brokers across pages.
    @Test
    void listNodesPagesThroughBrokersInIdOrder() {
        MskCluster cluster = mskService.createCluster(monitoredRequest("paged-cluster", 12, List.of("subnet-aaa")));

        List<Integer> seen = new ArrayList<>();
        String token = null;
        do {
            PaginatedResult<MskService.BrokerNode> page = mskService.listNodes(cluster.getClusterArn(), 5, token);
            page.items().forEach(node -> seen.add(node.brokerId()));
            token = page.nextToken();
        } while (token != null);

        assertEquals(IntStream.rangeClosed(1, 12).boxed().toList(), seen);
    }

    // Catches: a serverless cluster listed as having brokers, or a page size the model forbids accepted.
    @Test
    void listNodesRefusesAServerlessClusterAndAPageSizeOutOfRange() {
        CreateClusterV2Request serverlessRequest = new CreateClusterV2Request();
        serverlessRequest.setClusterName("serverless-nodes");
        serverlessRequest.setServerless(new Serverless());
        MskCluster serverless = mskService.createCluster(serverlessRequest);
        MskCluster provisioned = mskService.createCluster(monitoredRequest("sized-cluster", 1, List.of("subnet-aaa")));

        AwsException refused = assertThrows(AwsException.class,
                () -> mskService.listNodes(serverless.getClusterArn(), null, null));
        assertEquals("BadRequestException", refused.getErrorCode());
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> mskService.listNodes(provisioned.getClusterArn(), 101, null)).getErrorCode());
    }

    // Catches: open monitoring stored but no node exporter run, its brokers left out of their VPC, or a deleted
    // cluster's relays outliving its broker.
    @Test
    void aClusterWhoseOpenMonitoringRunsTheNodeExporterServesItsBrokersInTheirVpcUntilDeleted() {
        brokersRun();
        when(redpandaManager.startNodeExporter(Mockito.any())).thenReturn("exporter-1");
        when(redpandaManager.siblingBroker(Mockito.any()))
                .thenReturn(Optional.of(new RedpandaManager.SiblingBroker("broker", 9092, "172.17.0.4")));
        when(brokerAddresses.inVpc(Mockito.any())).thenReturn(true);

        MskCluster cluster = mskService.createCluster(monitoredRequest("monitored", 2, List.of("subnet-aaa")));

        assertEquals("exporter-1", cluster.getNodeExporterContainerId());
        Mockito.verify(brokerAddresses).serve(cluster, "172.17.0.4");
        mskService.deleteCluster(cluster.getClusterArn());
        InOrder order = Mockito.inOrder(brokerAddresses, redpandaManager);
        order.verify(brokerAddresses).discard(Mockito.any());
        order.verify(redpandaManager).stopContainer(Mockito.any());
    }

    // Catches: a reset wiping the clusters' records while their brokers and node exporters keep running, with nothing
    // left that names their containers.
    @Test
    void aResetStopsEveryClustersBrokerAndItsNodeExporterBeforeItsRecordGoes() {
        mskService.createCluster("mocked");
        mskService.beforeReset();
        Mockito.verify(redpandaManager, Mockito.never()).stopContainer(Mockito.any());

        brokersRun();
        when(redpandaManager.startNodeExporter(Mockito.any())).thenReturn("exporter-1");
        MskCluster monitored = mskService.createCluster(monitoredRequest("monitored", 1, List.of("subnet-aaa")));
        MskCluster plain = mskService.createCluster("plain");

        mskService.beforeReset();

        Mockito.verify(redpandaManager).stopContainer(Mockito.argThat(cluster -> cluster != null
                && monitored.getClusterArn().equals(cluster.getClusterArn())
                && "exporter-1".equals(cluster.getNodeExporterContainerId())));
        Mockito.verify(redpandaManager).stopContainer(Mockito.argThat(cluster -> cluster != null
                && plain.getClusterArn().equals(cluster.getClusterArn())));
    }

    // Catches: a node exporter started for a cluster that did not ask for one, or a failed one failing the cluster.
    @Test
    void aClusterRunsNoNodeExporterUnlessAskedAndOneThatFailsLeavesTheClusterServingKafka() {
        brokersRun();
        CreateClusterRequest plain = monitoredRequest("plain", 1, List.of("subnet-aaa"));
        plain.setOpenMonitoring(null);
        mskService.createCluster(plain);
        Mockito.verify(redpandaManager, Mockito.never()).startNodeExporter(Mockito.any());

        when(redpandaManager.startNodeExporter(Mockito.any())).thenThrow(new IllegalStateException("no image"));
        MskCluster cluster = mskService.createCluster(monitoredRequest("failing", 1, List.of("subnet-aaa")));

        assertNull(cluster.getNodeExporterContainerId());
        assertNotNull(mskService.describeCluster(cluster.getClusterArn()));
        Mockito.verify(brokerAddresses, Mockito.never()).serve(Mockito.any(), Mockito.anyString());
    }

    /**
     * A cluster's policy is kept under a version, and replaced only by a put naming that version: a put without one or
     * with one no longer current is refused, so it cannot drop a change made since the policy was read.
     */
    @Test
    void aClusterPolicyIsReplacedOnlyByAPutNamingItsCurrentVersion() {
        String clusterArn = mskService.createCluster("with-policy").getClusterArn();
        assertEquals("BadRequestException",
                assertThrows(AwsException.class, () -> mskService.putClusterPolicy(clusterArn, "", POLICY))
                        .getErrorCode());
        assertTrue(policyStorage.get(clusterArn).isEmpty());
        String first = mskService.putClusterPolicy(clusterArn, null, POLICY);

        assertTrue(first.matches("K[A-Z0-9]{13}"), first);
        MskClusterPolicy kept = mskService.getClusterPolicy(clusterArn);
        assertEquals(POLICY, kept.getPolicy());
        assertEquals(first, kept.getCurrentVersion());
        assertEquals("BadRequestException",
                assertThrows(AwsException.class, () -> mskService.putClusterPolicy(clusterArn, null, POLICY))
                        .getErrorCode());
        assertThrows(AwsException.class, () -> mskService.putClusterPolicy(clusterArn, "K0000000000000", POLICY));

        String second = mskService.putClusterPolicy(clusterArn, first, POLICY);
        assertNotEquals(first, second);
        assertEquals(second, mskService.getClusterPolicy(clusterArn).getCurrentVersion());
        assertEquals(second, mskService.clusterPolicyForAccount("000000000000", clusterArn).orElseThrow()
                .getCurrentVersion());
        assertThrows(AwsException.class, () -> mskService.putClusterPolicy(clusterArn, first, POLICY));
    }

    /** A cluster policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void aClusterPolicyKeepsItsPrincipalsByUniqueId(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        mskService.useIamService(fixture.iam());
        String clusterArn = mskService.createCluster("kept-policy").getClusterArn();
        String policy = KeptPrincipalFixture.policy("kafka:DescribeClusterV2", "*");
        mskService.putClusterPolicy(clusterArn, null, policy);

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, mskService.policyAsKept(mskService.getClusterPolicy(clusterArn)));
        assertEquals(kept, mskService.clusterPolicyForAccount("000000000000", clusterArn).orElseThrow().getPolicy());
    }

    /** A put naming the version of a policy deleted since it was read is refused, and leaves the cluster without one. */
    @Test
    void aPutNamingTheVersionOfADeletedPolicyIsRefused() {
        String clusterArn = mskService.createCluster("policy-deleted-under-a-put").getClusterArn();
        String read = mskService.putClusterPolicy(clusterArn, null, POLICY);
        mskService.deleteClusterPolicy(clusterArn);

        AwsException error = assertThrows(AwsException.class,
                () -> mskService.putClusterPolicy(clusterArn, read, POLICY));

        assertEquals("BadRequestException", error.getErrorCode());
        assertTrue(policyStorage.get(clusterArn).isEmpty());
    }

    // Catches: a serverless cluster keeping a policy with kafka-cluster actions, which the AMP user guide says it does
    // not accept, or a provisioned cluster or one of other actions refused alike.
    @Test
    void aServerlessClusterDoesNotAcceptAPolicyWithKafkaClusterActions() {
        Serverless serverless = new Serverless();
        serverless.setVpcConfigs(List.of(new VpcConfig()));
        CreateClusterV2Request request = new CreateClusterV2Request();
        request.setClusterName("serverless-policy");
        request.setServerless(serverless);
        String serverlessArn = mskService.createCluster(request).getClusterArn();
        String provisionedArn = mskService.createCluster("provisioned-policy").getClusterArn();
        String connect = POLICY.replace("\"kafka:DescribeClusterV2\"",
                "[\"kafka:DescribeClusterV2\", \"kafka-cluster:Connect\"]");
        String everything = POLICY.replace("\"Action\": \"kafka:DescribeClusterV2\"",
                "\"NotAction\": \"kafka:*\"");
        // IAM reads an action whatever the case of its letters.
        String capitalized = POLICY.replace("\"kafka:DescribeClusterV2\"", "\"Kafka-Cluster:Connect\"");

        for (String policy : List.of(connect, everything, capitalized)) {
            AwsException error = assertThrows(AwsException.class,
                    () -> mskService.putClusterPolicy(serverlessArn, null, policy), policy);
            assertEquals("BadRequestException", error.getErrorCode());
            assertTrue(error.getMessage().contains("kafka-cluster"), error.getMessage());
        }
        assertTrue(policyStorage.get(serverlessArn).isEmpty());
        mskService.putClusterPolicy(serverlessArn, null, POLICY);
        mskService.putClusterPolicy(provisionedArn, null, connect);
    }

    @Test
    void aClusterWithoutAPolicyAnswersNotFoundAndADeleteRemovesIt() {
        String clusterArn = mskService.createCluster("policy-deleted").getClusterArn();
        assertEquals("NotFoundException",
                assertThrows(AwsException.class, () -> mskService.getClusterPolicy(clusterArn)).getErrorCode());
        assertEquals("NotFoundException",
                assertThrows(AwsException.class, () -> mskService.deleteClusterPolicy(clusterArn)).getErrorCode());

        mskService.putClusterPolicy(clusterArn, null, POLICY);
        mskService.deleteClusterPolicy(clusterArn);
        assertThrows(AwsException.class, () -> mskService.getClusterPolicy(clusterArn));
        mskService.putClusterPolicy(clusterArn, null, POLICY);
        assertEquals("NotFoundException", assertThrows(AwsException.class,
                () -> mskService.putClusterPolicy("arn:aws:kafka:us-east-1:000000000000:cluster/none/x", null, POLICY))
                .getErrorCode());
    }

    @Test
    void deletingAClusterDeletesItsPolicy() {
        String clusterArn = mskService.createCluster("policy-with-cluster").getClusterArn();
        mskService.putClusterPolicy(clusterArn, null, POLICY);

        mskService.deleteCluster(clusterArn);

        assertTrue(policyStorage.get(clusterArn).isEmpty());
    }

    /**
     * A policy MSK keeps is a policy document of at most 20 KB whose statements each have an effect, an action element
     * and a principal element, with no role ARN holding a wildcard as a principal, which it refuses as not valid. The
     * AMP guide's policy granting every scraper of the account, a wildcard principal with the conditions that narrow
     * it, is kept.
     */
    @Test
    void aClusterPolicyIsRefusedWhenNotValidOrOver20Kb() {
        String clusterArn = mskService.createCluster("policy-refused").getClusterArn();
        String wildcardRole = POLICY.replace("\"arn:aws:iam::000000000000:role/reader\"",
                "\"arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/Scraper_*\"");
        List<String> notPolicies = List.of("{\"Statement\": {}}", "{\"Statement\": [1]}", "{\"Statement\": [null]}",
                POLICY + " {}",
                "{\"Statement\": [\"not-a-statement\"]}", POLICY.replace("\"Effect\": \"Allow\",", ""),
                POLICY.replace("\"Allow\"", "\"Maybe\""), POLICY.replace("\"Action\"", "\"Actions\""),
                POLICY.replace("\"Principal\"", "\"Principals\""));
        List<String> refusals = new ArrayList<>(List.of("not json", "[]", "{}", "{\"Statement\": []}", wildcardRole));
        refusals.addAll(notPolicies);
        for (String refused : refusals) {
            AwsException error = assertThrows(AwsException.class,
                    () -> mskService.putClusterPolicy(clusterArn, null, refused), refused);
            assertEquals("BadRequestException", error.getErrorCode(), refused);
            assertEquals(MskClusterPolicies.NOT_VALID, error.getMessage(), refused);
        }
        String large = POLICY.replace("\"Sid\": \"read\"",
                "\"Sid\": \"" + "r".repeat(MskClusterPolicies.MAX_BYTES) + "\"");
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> mskService.putClusterPolicy(clusterArn, null, large)).getErrorCode());
        assertThrows(AwsException.class, () -> mskService.putClusterPolicy(clusterArn, null, null));

        String everyScraper = """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "*"},
                  "Action": "kafka-cluster:Connect", "Resource": "%s",
                  "Condition": {"StringEquals": {"aws:PrincipalAccount": "000000000000"},
                    "ArnLike": {"aws:PrincipalArn": "arn:aws:iam::000000000000:role/aws-service-role/\
                scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_*"}}}]}""".formatted(clusterArn);
        assertEquals(mskService.putClusterPolicy(clusterArn, null, everyScraper),
                mskService.getClusterPolicy(clusterArn).getCurrentVersion());
        assertEquals(everyScraper, mskService.getClusterPolicy(clusterArn).getPolicy());
    }

    private void brokersRun() {
        when(mskConfig.mock()).thenReturn(false);
        when(redpandaManager.tryStartContainer(Mockito.any())).thenReturn(true);
    }

    private static CreateClusterRequest monitoredRequest(String name, int brokers, List<String> clientSubnets) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName(name);
        request.setKafkaVersion("3.6.0");
        request.setNumberOfBrokerNodes(brokers);
        BrokerNodeGroupInfo nodeGroup = new BrokerNodeGroupInfo();
        nodeGroup.setInstanceType("kafka.m5.large");
        nodeGroup.setClientSubnets(clientSubnets);
        request.setBrokerNodeGroupInfo(nodeGroup);
        request.setOpenMonitoring(MskBrokerAddressesTest.nodeExporterInBroker());
        return request;
    }

    @Test
    void createAnswersWhileTheBrokerImageIsDownloadedAndADeleteMeanwhileStartsNoBroker() throws Exception {
        CountDownLatch downloaded = new CountDownLatch(1);
        CompletableFuture<Thread> background = new CompletableFuture<>();
        when(redpandaManager.isReady(Mockito.any())).thenReturn(true);
        MskCluster cluster = createWhileImageIsDownloaded("pulled", () -> {
            background.complete(Thread.currentThread());
            assertTrue(downloaded.await(10, TimeUnit.SECONDS), "the download was never released");
        });

        assertEquals(ClusterState.CREATING, cluster.getState());
        mskService.checkReadiness(cluster);
        assertEquals(ClusterState.CREATING, cluster.getState(), "nothing runs for it yet");
        try {
            assertNoBootstrapBrokers(cluster, "CREATING");
            mskService.deleteCluster(cluster.getClusterArn());
        } finally {
            downloaded.countDown();
        }

        assertTrue(background.get(10, TimeUnit.SECONDS).join(Duration.ofSeconds(10)), "the start never ended");
        assertTrue(mskService.listClusters().isEmpty());
        Mockito.verify(redpandaManager, Mockito.never()).tryStartContainer(Mockito.any());
    }

    @Test
    void createStartsTheBrokerOnceItsImageIsDownloaded() {
        MskCluster cluster = createWhileImageIsDownloaded("pulled-ready", () -> { });

        Mockito.verify(redpandaManager, Mockito.timeout(10_000)).tryStartContainer(cluster);
    }

    @Test
    void createWhoseBrokerImageCannotBeDownloadedFails() {
        MskCluster cluster = createWhileImageIsDownloaded("unpulled", () -> {
            throw new IllegalStateException("no such image");
        });

        await().atMost(10, TimeUnit.SECONDS).until(() -> mskService.describeCluster(cluster.getClusterArn())
                .getState() == ClusterState.FAILED);
        assertNoBootstrapBrokers(cluster, "FAILED");
    }

    private void assertNoBootstrapBrokers(MskCluster cluster, String state) {
        AwsException error = assertThrows(AwsException.class,
                () -> mskService.getBootstrapBrokers(cluster.getClusterArn()));
        assertEquals(400, error.getHttpStatus());
        assertEquals("BadRequestException", error.getErrorCode());
        assertEquals("You can't get bootstrap broker nodes for a cluster in " + state + " state.", error.getMessage());
    }

    private interface Download {
        void run() throws Exception;
    }

    private MskCluster createWhileImageIsDownloaded(String name, Download download) {
        when(config.services().msk().mock()).thenReturn(false);
        when(redpandaManager.needsImagePull(Mockito.any())).thenReturn(true);
        Mockito.doReturn(true).when(redpandaManager).tryStartContainer(Mockito.any());
        Mockito.doAnswer(invocation -> {
            download.run();
            return null;
        }).when(redpandaManager).pullImages(Mockito.any());
        return mskService.createCluster(name);
    }
}
