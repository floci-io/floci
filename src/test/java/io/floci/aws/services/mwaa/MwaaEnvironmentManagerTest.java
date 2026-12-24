package io.floci.aws.services.mwaa;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.NetworkSettings;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import com.sun.net.httpserver.SimpleFileServer.OutputLevel;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.mwaa.model.DagFile;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.aws.services.mwaa.model.TeamConfig;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.Closeable;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class MwaaEnvironmentManagerTest {

    private ContainerLifecycleManager lifecycleManager;
    private ContainerDetector containerDetector;
    private MwaaEnvironmentManager manager;
    private EmulatorConfig.MwaaServiceConfig mwaaConfig;
    private Ec2Service ec2Service;
    private EmulatorConfig config;
    private MwaaLogShipper logShipper;
    private MwaaExecutionRole executionRole;
    private DockerHostResolver dockerHostResolver;
    private EmbeddedDnsServer embeddedDnsServer;
    private final Closeable logReader = () -> { };

    @BeforeEach
    void setUp() {
        EmulatorConfig.DockerConfig dockerConfig = Mockito.mock(EmulatorConfig.DockerConfig.class);
        when(dockerConfig.imageRegistryBase()).thenReturn(Optional.empty());
        when(dockerConfig.logMaxSize()).thenReturn("10m");
        when(dockerConfig.logMaxFile()).thenReturn("3");

        mwaaConfig = Mockito.mock(EmulatorConfig.MwaaServiceConfig.class);
        when(mwaaConfig.dockerNetwork()).thenReturn(Optional.empty());
        when(mwaaConfig.defaultPostgresImage()).thenReturn("postgres:16-alpine");

        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        when(servicesConfig.mwaa()).thenReturn(mwaaConfig);
        when(dockerConfig.network()).thenReturn(Optional.empty());

        config = Mockito.mock(EmulatorConfig.class);
        when(config.docker()).thenReturn(dockerConfig);
        when(config.services()).thenReturn(servicesConfig);
        when(config.defaultRegion()).thenReturn("us-east-1");

        dockerHostResolver = Mockito.mock(DockerHostResolver.class);
        embeddedDnsServer = Mockito.mock(EmbeddedDnsServer.class);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        ContainerBuilder containerBuilder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);

        lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        DockerClient docker = dockerTakingCopies();
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        containerDetector = Mockito.mock(ContainerDetector.class);

        LaunchedContainerAwsEnv awsEnv = Mockito.mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(eq("us-east-1"), any(), any(), anyString())).thenReturn(List.of(
                "AWS_DEFAULT_REGION=us-east-1",
                "AWS_ACCESS_KEY_ID=test",
                "AWS_SECRET_ACCESS_KEY=test",
                "AWS_ENDPOINT_URL=http://localhost:4566"));
        when(awsEnv.sdkBaselineEnv(eq("eu-west-1"), any(), any(), anyString())).thenReturn(List.of(
                "AWS_DEFAULT_REGION=eu-west-1",
                "AWS_ACCESS_KEY_ID=test",
                "AWS_SECRET_ACCESS_KEY=test",
                "AWS_ENDPOINT_URL=http://localhost:4566"));

        ec2Service = Mockito.mock(Ec2Service.class);
        Mockito.doAnswer(invocation -> {
            invocation.getArgument(1, Runnable.class).run();
            return null;
        }).when(ec2Service).runWithSubnetReferencesHeld(any(), any());
        logShipper = Mockito.mock(MwaaLogShipper.class);
        when(logShipper.follow(any(), any())).thenReturn(logReader);
        when(logShipper.followSince(any(), any(), any(), any())).thenReturn(logReader);
        executionRole = Mockito.mock(MwaaExecutionRole.class);
        when(executionRole.current(any())).thenReturn(Optional.empty());
        manager = new MwaaEnvironmentManager(containerBuilder, lifecycleManager, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"), awsEnv, ec2Service, logShipper, executionRole);
    }

    private static DockerClient dockerTakingCopies() {
        DockerClient docker = Mockito.mock(DockerClient.class);
        CopyArchiveToContainerCmd copies = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(docker.copyArchiveToContainerCmd(anyString())).thenReturn(copies);
        return docker;
    }

    /** Docker answers an inspect of the container: present, or gone once it has been removed. */
    private InspectContainerCmd dockerInspecting(String container, boolean present) {
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd(container)).thenReturn(inspect);
        if (present) {
            when(inspect.exec()).thenReturn(Mockito.mock(InspectContainerResponse.class));
        } else {
            when(inspect.exec()).thenThrow(new NotFoundException("No such container: " + container));
        }
        return inspect;
    }

    private Environment environmentInSubnets(String... subnetIds) {
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of(subnetIds));
        network.setSecurityGroupIds(List.of("sg-1"));
        Environment environment = new Environment();
        environment.setName("vpc-env");
        environment.setAccountId("000000000000");
        environment.setNetworkConfiguration(network);
        return environment;
    }

    private void subnetInVpc(String subnetId, String vpcId) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setVpcId(vpcId);
        subnet.setCidrBlock("172.31.0.0/20");
        when(ec2Service.describeSubnets("us-east-1", List.of(subnetId), Map.of())).thenReturn(List.of(subnet));
        when(ec2Service.effectiveSubnetCidr(anyString(), eq("us-east-1"), eq(subnetId)))
                .thenReturn(Optional.of("172.31.0.0/20"));
    }

    private void airflowContainerStarts() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
        when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenReturn(new ContainerInfo(
                "airflow-container-id", Map.of(8080, new EndpointInfo("172.18.0.5", 8080))));
    }

    @Test
    void anEnvironmentInAVpcJoinsItsNetworkBeforeAirflowStartsAndGivesTheAddressBackOnDelete() {
        airflowContainerStarts();
        subnetInVpc("subnet-a", "vpc-1");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.20"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "airflow-container-id", "172.31.0.20"))
                .thenReturn(Optional.of("floci-vpc-1"));
        Environment environment = environmentInSubnets("subnet-a", "subnet-b");

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);
        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());
        assertTrue(manager.holdsSubnet("000000000000", "us-east-1", "subnet-a"));
        assertTrue(manager.holdsVpc("000000000000", "us-east-1", "vpc-1"));
        assertFalse(manager.holdsSubnet("111111111111", "us-east-1", "subnet-a"));
        dockerInspecting("airflow-container-id", false);
        manager.stopEnvironment(environment);
        assertFalse(manager.holdsSubnet("000000000000", "us-east-1", "subnet-a"));

        InOrder order = Mockito.inOrder(lifecycleManager, ec2Service);
        order.verify(lifecycleManager).create(any());
        order.verify(ec2Service).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "airflow-container-id",
                "172.31.0.20");
        order.verify(lifecycleManager).startCreated(eq("airflow-container-id"), any());
        order.verify(lifecycleManager).stopAndRemove("airflow-container-id", logReader);
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.20");
    }

    @Test
    void anAddressTheVpcNetworkRefusesIsGivenBackAndAirflowStillStarts() {
        airflowContainerStarts();
        subnetInVpc("subnet-a", "vpc-1");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.21"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "airflow-container-id", "172.31.0.21"))
                .thenReturn(Optional.empty());

        manager.startAirflowContainer(environmentInSubnets("subnet-a"), "2.10.5", "172.18.0.9", "db-secret-pw",
                null, null, null);

        verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.21");
        verify(lifecycleManager).startCreated(eq("airflow-container-id"), any());
    }

    @Test
    void aFailedStartGivesTheVpcAddressBackAfterRemovingTheContainer() {
        airflowContainerStarts();
        subnetInVpc("subnet-a", "vpc-1");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.22"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "airflow-container-id", "172.31.0.22"))
                .thenReturn(Optional.of("floci-vpc-1"));
        when(lifecycleManager.startCreated(eq("airflow-container-id"), any()))
                .thenThrow(new RuntimeException("start failed"));
        dockerInspecting("airflow-container-id", false);

        assertThrows(RuntimeException.class, () -> manager.startAirflowContainer(environmentInSubnets("subnet-a"),
                "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null));

        InOrder order = Mockito.inOrder(lifecycleManager, ec2Service);
        order.verify(lifecycleManager).removeIfExists("airflow-container-id");
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.22");
    }

    @Test
    void aContainerDockerFailedToRemoveKeepsItsVpcAddress() {
        airflowContainerStarts();
        subnetInVpc("subnet-a", "vpc-1");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.24"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "airflow-container-id", "172.31.0.24"))
                .thenReturn(Optional.of("floci-vpc-1"));
        Environment environment = environmentInSubnets("subnet-a");
        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);
        dockerInspecting("airflow-container-id", true);

        manager.stopEnvironment(environment);

        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());
        assertTrue(manager.holdsSubnet("000000000000", "us-east-1", "subnet-a"));
    }

    @Test
    void aContainerKeptAcrossARestartReclaimsItsVpcAddress() {
        subnetInVpc("subnet-a", "vpc-1");
        Environment environment = environmentInSubnets("subnet-a");
        environment.setArn("arn:aws:airflow:us-east-1:000000000000:environment/vpc-env");
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
        InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
        NetworkSettings settings = Mockito.mock(NetworkSettings.class);
        when(dockerClient.inspectContainerCmd(manager.airflowContainerName(environment)))
                .thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getId()).thenReturn("kept-container-id");
        when(response.getNetworkSettings()).thenReturn(settings);
        when(settings.getNetworks()).thenReturn(Map.of(
                "floci-mwaa", new ContainerNetwork().withIpv4Address("172.18.0.5"),
                "floci-vpc-1", new ContainerNetwork().withIpv4Address("172.31.0.30")));
        when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.30")).thenReturn(true);

        manager.reclaimVpcAddress(environment);

        verify(ec2Service).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.30");
        verify(ec2Service, never()).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.18.0.5");
        assertTrue(manager.holdsSubnet("000000000000", "us-east-1", "subnet-a"));
    }

    @Test
    void aContainerAnOlderFlociNamedReclaimsItsVpcAddressAndADockerThatCannotSayThrows() {
        subnetInVpc("subnet-a", "vpc-1");
        Environment environment = environmentInSubnets("subnet-a");
        environment.setArn("arn:aws:airflow:us-east-1:000000000000:environment/vpc-env");
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        String current = manager.airflowContainerName(environment);
        String legacy = ContainerStorageHelper.legacyDockerName(config, current);
        InspectContainerCmd missing = Mockito.mock(InspectContainerCmd.class);
        when(missing.exec()).thenThrow(new NotFoundException("No such container: " + current));
        InspectContainerCmd kept = Mockito.mock(InspectContainerCmd.class);
        InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
        NetworkSettings settings = Mockito.mock(NetworkSettings.class);
        when(dockerClient.inspectContainerCmd(current)).thenReturn(missing);
        when(dockerClient.inspectContainerCmd(legacy)).thenReturn(kept);
        when(kept.exec()).thenReturn(response);
        when(response.getId()).thenReturn("legacy-container-id");
        when(response.getNetworkSettings()).thenReturn(settings);
        when(settings.getNetworks()).thenReturn(Map.of(
                "floci-vpc-1", new ContainerNetwork().withIpv4Address("172.31.0.31")));
        when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.31")).thenReturn(true);

        manager.reclaimVpcAddress(environment);

        verify(ec2Service).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.31");
        when(dockerClient.inspectContainerCmd(current)).thenThrow(new IllegalStateException("daemon unreachable"));
        assertThrows(IllegalStateException.class, () -> manager.reclaimVpcAddress(environment));
    }

    @Test
    void anEnvironmentOutsideAnyVpcEc2KnowsStaysOnItsOwnNetwork() {
        airflowContainerStarts();
        when(ec2Service.describeSubnets("us-east-1", List.of("subnet-unknown"), Map.of())).thenReturn(List.of());

        manager.startAirflowContainer(environmentInSubnets("subnet-unknown"), "2.10.5", "172.18.0.9",
                "db-secret-pw", null, null, null);
        Environment withoutNetwork = new Environment();
        withoutNetwork.setName("no-vpc-env");
        manager.startAirflowContainer(withoutNetwork, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);

        verify(ec2Service, never()).allocateVpcPrivateIp(any(), any(), any());
        verify(ec2Service, never()).attachContainerToVpc(any(), any(), any(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private ContainerSpec startAirflowAndCaptureSpec(boolean runningInContainer) {
        return startAirflowAndCaptureSpec(runningInContainer, null);
    }

    private ContainerSpec startAirflowAndCaptureSpec(boolean runningInContainer, byte[] startupScriptContent) {
        return startAirflowAndCaptureSpec(runningInContainer, startupScriptContent, null);
    }

    @SuppressWarnings("unchecked")
    private ContainerSpec startAirflowAndCaptureSpec(boolean runningInContainer, byte[] startupScriptContent,
                                                     byte[] requirementsContent) {
        when(containerDetector.isRunningInContainer()).thenReturn(runningInContainer);
        when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
        ContainerInfo info = new ContainerInfo("airflow-container-id",
                Map.of(8080, new EndpointInfo("172.18.0.5", 8080)));
        when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenReturn(info);

        Environment environment = new Environment();
        environment.setName("my-env");

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", startupScriptContent,
                requirementsContent, null);

        ArgumentCaptor<ContainerSpec> captor = ArgumentCaptor.forClass(ContainerSpec.class);
        Mockito.verify(lifecycleManager).create(captor.capture());
        Mockito.verify(lifecycleManager).startCreated(eq("airflow-container-id"), any());

        assertEquals("airflow-container-id", environment.getAirflowContainerId());
        assertEquals("172.18.0.5", environment.getAirflowInternalHost());
        assertEquals(8080, environment.getAirflowInternalPort());
        return captor.getValue();
    }

    @Test
    void startAirflowContainerLabelsContainerWithResourceIdentity() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);

        assertEquals(Map.of(
                "io.floci", "aws",
                "io.floci.service", "mwaa",
                "io.floci.resource-id", "my-env",
                "io.floci.account", "000000000000",
                "io.floci.region", "us-east-1"),
                spec.labels());
    }

    @Test
    void airflowImageTagSubstitutesTheRequestedVersion() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);
        // Real Amazon MWAA runs 2.10.x on Python 3.11, not 3.12.
        assertEquals("apache/airflow:2.10.5-python3.11", spec.image());
    }

    @Test
    void pythonTagForMatchesRealMwaasAirflowPythonPairing() {
        // Every version through 2.10.x runs Python 3.11 on real Amazon MWAA.
        assertEquals("python3.11", MwaaEnvironmentManager.pythonTagFor("2.7.2"));
        assertEquals("python3.11", MwaaEnvironmentManager.pythonTagFor("2.8.4"));
        assertEquals("python3.11", MwaaEnvironmentManager.pythonTagFor("2.9.3"));
        assertEquals("python3.11", MwaaEnvironmentManager.pythonTagFor("2.10.5"));
        // 2.11.0 onward, and every 3.x release, runs Python 3.12.
        assertEquals("python3.12", MwaaEnvironmentManager.pythonTagFor("2.11.0"));
        assertEquals("python3.12", MwaaEnvironmentManager.pythonTagFor("2.11.2"));
        assertEquals("python3.12", MwaaEnvironmentManager.pythonTagFor("3.0.6"));
    }

    @Test
    void airflowConfigurationOptionsEnvTranslatesSectionDotKeyToAirflowDoubleUnderscoreFormat() {
        assertEquals(List.of("AIRFLOW__CORE__DAGS_ARE_PAUSED_AT_CREATION=false"),
                MwaaEnvironmentManager.airflowConfigurationOptionsEnv(
                        Map.of("core.dags_are_paused_at_creation", "false"), "2.10.5"));
    }

    @Test
    void airflowConfigurationOptionsEnvSkipsAKeyMissingTheSectionDotKeySeparator() {
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(
                Map.of("not_dotted", "value"), "2.10.5"));
    }

    @Test
    void airflowConfigurationOptionsEnvSkipsAnEmptySectionOrKey() {
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(
                Map.of(".key", "value", "section.", "value"), "2.10.5"));
    }

    @Test
    void airflowConfigurationOptionsEnvSkipsAnEntryThatWouldOverrideFlociOwnedWiring() {
        // core.executor -> AIRFLOW__CORE__EXECUTOR, one of Floci's own mandatory (LocalExecutor)
        // vars. A configuration option request doesn't get to override that.
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(
                Map.of("core.executor", "CeleryExecutor"), "2.10.5"));
    }

    /** They choose the metrics that reach CloudWatch; Airflow sends all of them, as on Amazon MWAA. */
    @Test
    void metricsOptionsDoNotReachAirflow() {
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(
                Map.of("metrics.metrics_block_list", "scheduler", "metrics.statsd_host", "elsewhere"), "2.10.5"));
        String script = MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", true, false, Set.of());
        assertTrue(script.contains("export AIRFLOW__METRICS__STATSD_HOST=\"$_FLOCI_ORIG_AIRFLOW__METRICS__STATSD_HOST\""),
                script);
        assertTrue(script.contains(MwaaStatsdCollector.serveCommand()), script);
    }

    @Test
    void airflowConfigurationOptionsEnvHandlesANullOrEmptyMap() {
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(null, "2.10.5"));
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(Map.of(), "2.10.5"));
    }

    @Test
    void startAirflowContainerAppliesConfiguredAirflowConfigurationOptions() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
        when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenReturn(
                new ContainerInfo("airflow-container-id", Map.of(8080, new EndpointInfo("172.18.0.5", 8080))));

        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setAirflowConfigurationOptions(Map.of(
                "core.dags_are_paused_at_creation", "false",
                "core.executor", "CeleryExecutor"));

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);

        ArgumentCaptor<ContainerSpec> captor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(captor.capture());
        assertTrue(captor.getValue().env().contains("AIRFLOW__CORE__DAGS_ARE_PAUSED_AT_CREATION=false"));
        // The colliding entry must not have replaced Floci's own required executor setting.
        assertTrue(captor.getValue().env().contains("AIRFLOW__CORE__EXECUTOR=LocalExecutor"));
        assertFalse(captor.getValue().env().contains("AIRFLOW__CORE__EXECUTOR=CeleryExecutor"));
    }

    @Test
    void theGeneratedAdminPasswordIsKeptOnTheEnvironmentForWebLogins() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
        when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenReturn(new ContainerInfo(
                "airflow-container-id", Map.of(8080, new EndpointInfo("172.18.0.5", 8080))));
        Environment environment = new Environment();
        environment.setName("my-env");

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);

        ArgumentCaptor<ContainerSpec> captor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(captor.capture());
        assertNotNull(environment.getAirflowAdminPassword());
        assertTrue(captor.getValue().env().contains("_AIRFLOW_WWW_USER_PASSWORD=" + environment.getAirflowAdminPassword()));
        assertTrue(captor.getValue().env().contains("_AIRFLOW_WWW_USER_USERNAME=admin"));
        assertTrue(captor.getValue().env().contains("AIRFLOW__FAB__AUTH_RATE_LIMITED=False"));
    }

    @Test
    void theSignInRateLimitIsOffInTheSectionEachVersionReadsUnlessAnOptionSetsIt() {
        assertEquals(List.of("AIRFLOW__WEBSERVER__AUTH_RATE_LIMITED=False"),
                MwaaEnvironmentManager.signInRateLimitEnv("2.8.4", null));
        assertEquals(List.of("AIRFLOW__FAB__AUTH_RATE_LIMITED=False"),
                MwaaEnvironmentManager.signInRateLimitEnv("2.9.2", Map.of()));
        assertEquals(List.of(), MwaaEnvironmentManager.signInRateLimitEnv("2.10.5",
                Map.of("fab.auth_rate_limited", "True")));
        assertEquals(List.of(), MwaaEnvironmentManager.signInRateLimitEnv("2.10.5",
                Map.of("webserver.auth_rate_limited", "True")));
    }

    @Test
    void airflowEnvVarsWireTheResolvedPostgresDsn() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);

        assertTrue(spec.env().contains("AIRFLOW__CORE__EXECUTOR=LocalExecutor"));
        assertTrue(spec.env().contains("AIRFLOW__CORE__LOAD_EXAMPLES=false"));
        assertTrue(spec.env().stream().anyMatch(e -> e.startsWith("AIRFLOW__DATABASE__SQL_ALCHEMY_CONN=")
                && e.contains("172.18.0.9") && e.contains("db-secret-pw")));
        assertTrue(spec.env().stream().anyMatch(e -> e.startsWith("AIRFLOW__CORE__FERNET_KEY=")));
        assertTrue(spec.env().stream().anyMatch(e -> e.startsWith("AIRFLOW__WEBSERVER__SECRET_KEY=")));
        assertTrue(spec.env().stream().anyMatch(e -> e.startsWith("_AIRFLOW_WWW_USER_USERNAME=")));
        assertTrue(spec.env().stream().anyMatch(e -> e.startsWith("_AIRFLOW_WWW_USER_PASSWORD=")));
    }

    @Test
    void airflowContainerGetsPointedBackAtFlociForItsOwnAwsSdkCalls() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);

        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://localhost:4566"),
                "DAG code's own boto3 calls must target Floci, not real AWS");
        assertTrue(spec.env().contains("AWS_DEFAULT_REGION=us-east-1"));
    }

    @Test
    void airflowContainerUsesTheEnvironmentRegionForItsOwnAwsSdkCalls() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
        when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenReturn(
                new ContainerInfo("airflow-container-id", Map.of(8080, new EndpointInfo("172.18.0.5", 8080))));

        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setArn("arn:aws:airflow:eu-west-1:111111111111:environment/my-env");

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);

        ArgumentCaptor<ContainerSpec> captor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(captor.capture());
        assertTrue(captor.getValue().env().contains("AWS_DEFAULT_REGION=eu-west-1"));
    }

    @Test
    void entrypointAndCmdOverrideTheStockImageDefaults() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);

        assertEquals(List.of("sh", "-c"), spec.entrypoint());
        assertEquals(1, spec.cmd().size());
        String script = spec.cmd().get(0);
        assertTrue(script.contains("airflow db migrate"));
        assertTrue(script.contains("airflow users create"));
        assertTrue(script.contains("(while true; do airflow triggerer; "));
        assertTrue(script.contains("(while true; do airflow scheduler; "));
        assertTrue(script.contains("exec airflow webserver"));
        // migrate/user-create must precede the background triggerer and scheduler, not run inside
        // their background chain.
        assertTrue(script.indexOf("airflow db migrate") < script.indexOf("airflow triggerer"));
        assertTrue(script.indexOf("airflow db migrate") < script.indexOf("airflow scheduler; "));
    }

    private static SessionCredential roleSession(String accessKeyId) {
        return new SessionCredential(accessKeyId, "role-secret", "role-token",
                "arn:aws:iam::000000000000:role/airflow", Instant.parse("2026-12-23T12:00:00Z"), null, "000000000000");
    }

    /** Floci on the host is host.docker.internal, and Floci in a container a name its own DNS answers. */
    @Test
    void theContainerResolvesFlocisHost() {
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        EmulatorConfig.DnsConfig dns = Mockito.mock(EmulatorConfig.DnsConfig.class);
        when(config.dns()).thenReturn(dns);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.startCreated(anyString(), any())).thenReturn(new ContainerInfo("container-id", Map.of()));
        Environment environment = new Environment();
        environment.setName("reach-env");

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(List.of("host.docker.internal:host-gateway"), spec.getValue().extraHosts());
        assertEquals(List.of("172.18.0.2"), spec.getValue().dnsServers());
    }

    @Test
    void theContainerServesItsRolesSessionInsteadOfKeys() {
        when(executionRole.current(any())).thenReturn(Optional.of(roleSession("ASIAFIRST")));
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.startCreated(anyString(), any())).thenReturn(new ContainerInfo("container-id", Map.of()));
        Environment environment = new Environment();
        environment.setName("role-env");

        manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertTrue(spec.getValue().env().contains("AWS_CONTAINER_CREDENTIALS_FULL_URI=http://127.0.0.1:51679/"));
        assertTrue(spec.getValue().env().stream().noneMatch(entry -> entry.startsWith("AWS_ACCESS_KEY_ID=")
                || entry.startsWith("AWS_SECRET_ACCESS_KEY=") || entry.contains("role-secret")));
        assertEquals("ASIAFIRST", environment.getExecutionRoleKeyId());
        String script = spec.getValue().cmd().getLast();
        assertTrue(script.indexOf("/tmp/mwaa-role-session.json 51679") > 0
                && script.indexOf("/tmp/mwaa-role-session.json 51679") < script.indexOf("/startup.sh"));
        assertFalse(script.contains("export AWS_ACCESS_KEY_ID="), "the startup script's own keys are kept");
        assertTrue(script.contains("export AWS_CONTAINER_CREDENTIALS_FULL_URI="));
        int wait = script.indexOf("while [ ! -f /tmp/mwaa-role-session.served ]");
        assertTrue(wait > script.indexOf("server.serve_forever()") && wait < script.indexOf("/startup.sh"),
                "the startup script may call AWS at once");
    }

    @Test
    void theSessionIsHandedAgainOnceItRotated() {
        Environment environment = new Environment();
        environment.setName("role-env");
        environment.setAirflowContainerId("container-id");
        when(executionRole.current(environment)).thenReturn(Optional.of(roleSession("ASIASECOND")));
        DockerClient docker = lifecycleManager.getDockerClient();

        manager.renewExecutionRoleSession(environment);
        verify(docker, never()).copyArchiveToContainerCmd(anyString());

        environment.setExecutionRoleKeyId("ASIAFIRST");
        manager.renewExecutionRoleSession(environment);
        manager.renewExecutionRoleSession(environment);
        verify(docker, times(1)).copyArchiveToContainerCmd("container-id");
        assertEquals("ASIASECOND", environment.getExecutionRoleKeyId());

        when(executionRole.current(environment)).thenReturn(Optional.empty());
        manager.renewExecutionRoleSession(environment);
        assertEquals("ASIASECOND", environment.getExecutionRoleKeyId());
    }

    @Test
    void aSessionReadBeforeAnUpdateIsNotCopiedIntoTheContainerThatReplacedIt() {
        Environment environment = new Environment();
        environment.setName("role-env");
        environment.setAirflowContainerId("old-container");
        environment.setExecutionRoleKeyId("ASIAFIRST");
        when(executionRole.current(environment)).thenAnswer(call -> {
            environment.setAirflowContainerId("new-container");
            environment.setExecutionRoleKeyId("ASIANEWROLE");
            return Optional.of(roleSession("ASIASECOND"));
        });

        manager.renewExecutionRoleSession(environment);

        verify(lifecycleManager.getDockerClient(), never()).copyArchiveToContainerCmd("new-container");
        assertEquals("ASIANEWROLE", environment.getExecutionRoleKeyId());
    }

    /** Airflow reads {@code --password -secret} as two options, and then creates no admin. */
    @Test
    void theAdminPasswordMayStartWithADash() {
        for (String version : List.of("2.10.5", "3.0.6")) {
            String script = MwaaEnvironmentManager.airflowBootstrapScript(version, true, false, Set.of());

            assertTrue(script.contains(" --password=\"$_AIRFLOW_WWW_USER_PASSWORD\" "), script);
        }
    }

    @Test
    void bootstrapScriptInstallsRequirementsAfterTheStartupScriptAndBeforeAirflowStarts() {
        String script = MwaaEnvironmentManager.airflowBootstrapScript("2.10.5", true, false, Set.of());

        int pluginsIdx = script.indexOf("if [ -f /tmp/mwaa-plugins.zip ]; then python3 -c ");
        int startupIdx = script.indexOf("/startup.sh");
        int saveEnvIdx = script.indexOf("(umask 077; export -p > /tmp/mwaa-startup.env)");
        int installIdx = script.indexOf("if [ -f /tmp/mwaa-requirements.txt ]; then sh /tmp/mwaa-install-requirements.sh"
                + " || ");
        int migrateIdx = script.indexOf("airflow db migrate");

        assertTrue(pluginsIdx >= 0 && saveEnvIdx >= 0 && installIdx >= 0);
        assertTrue(pluginsIdx < startupIdx, "the startup script and requirements.txt may use the plugins");
        assertTrue(startupIdx < saveEnvIdx && saveEnvIdx < installIdx && installIdx < migrateIdx,
                "real MWAA runs the startup script, then installs requirements, then starts Airflow");
    }

    @Test
    void requirementsInstallScriptKeepsTheStartupExportsLimitsPipAndRecordsItsExitCode() {
        String script = MwaaEnvironmentManager.requirementsInstallScript("2.10.5");

        assertTrue(script.startsWith("if [ -f /tmp/mwaa-startup.env ]; then . /tmp/mwaa-startup.env; fi\n"));
        assertTrue(script.contains("if ! timeout 30 python3 -c '"));
        assertTrue(script.contains("timeout 900 python -m pip install --no-cache-dir \"$@\" -r /tmp/mwaa-requirements.txt\n"));
        assertTrue(script.contains("echo \"$code\" > /tmp/mwaa-requirements.exit\n"));
        assertTrue(script.endsWith("exit \"$code\"\n"));
    }

    @Test
    void requirementsReinstallCopiesTheFileAndRunsTheInstallScript() throws Exception {
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        CopyArchiveToContainerCmd copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, "airflow-container-id", 0,
                "", "");
        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setAirflowContainerId("airflow-container-id");
        environment.setAirflowVersion("2.10.5");

        manager.installRequirements(environment, "boto3\n".getBytes(StandardCharsets.UTF_8));

        verify(copyCmd, times(2)).withRemotePath("/tmp");
        assertEquals(List.of(List.of("sh", "/tmp/mwaa-install-requirements.sh")), commands);
    }

    @Test
    void lastRequirementsInstallExitCodeReadsWhatTheInstallScriptRecorded() {
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setAirflowContainerId("airflow-container-id");

        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, "airflow-container-id", 0,
                "1\n", "");

        assertEquals(1, manager.lastRequirementsInstallExitCode(environment));
        assertEquals(List.of(List.of("cat", "/tmp/mwaa-requirements.exit")), commands);
    }

    @Test
    void lastRequirementsInstallExitCodeIsUnknownWhenNothingWasRecorded() {
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setAirflowContainerId("airflow-container-id");
        ContainerExecStubs.completeEveryExec(dockerClient, "airflow-container-id", 1, "",
                "cat: /tmp/mwaa-requirements.exit: No such file or directory\n");

        assertNull(manager.lastRequirementsInstallExitCode(environment));
    }

    @Test
    void bootstrapScriptSourcesAnOptionalStartupScriptBeforeMigrating() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);
        String script = spec.cmd().get(0);

        assertTrue(script.contains("if [ -f /startup.sh ]; then . /startup.sh || exit 1; fi"));
        assertTrue(script.indexOf("/startup.sh") < script.indexOf("airflow db migrate"),
                "the startup script must run before migration, matching real MWAA's ordering");
    }

    // Coverage for supplying startup-script bytes now lives in the ContainerFileInjection nested
    // class below, where the DockerClient is actually mocked — the copy must succeed for the
    // create -> inject -> start sequence to continue (see startupScriptInjectionFailurePreventsThe-
    // ContainerFromStarting for the failure path this class didn't previously test).

    @Test
    void namedVolumesMountDagsAndLogs() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);

        List<String> targets = spec.mounts().stream().map(Mount::getTarget).toList();
        assertTrue(targets.contains("/opt/airflow/dags"));
        assertTrue(targets.contains("/opt/airflow/logs"));
        assertTrue(spec.env().contains("AIRFLOW_HOME=/usr/local/airflow"));
        assertTrue(spec.mounts().stream().map(Mount::getSource).anyMatch(s -> s.endsWith("-dags")));
        assertTrue(spec.mounts().stream().map(Mount::getSource).anyMatch(s -> s.endsWith("-logs")));
    }

    @Test
    void nativeModeAllocatesADynamicHostPortForTheWebserver() {
        ContainerSpec spec = startAirflowAndCaptureSpec(false);

        assertTrue(spec.exposedPorts().contains(8080));
        assertTrue(spec.portBindings().containsKey(8080));
        assertEquals(0, spec.portBindings().get(8080), "0 is the dynamic-allocation sentinel");
    }

    @Test
    void containerModePublishesNoHostPortForTheWebserver() {
        ContainerSpec spec = startAirflowAndCaptureSpec(true);

        assertTrue(spec.exposedPorts().contains(8080));
        assertFalse(spec.portBindings().containsKey(8080));
    }

    @Test
    void containerNamingAppliesTheConfiguredResourceNamespace() {
        EmulatorConfig.DockerConfig dockerConfig = Mockito.mock(EmulatorConfig.DockerConfig.class);
        when(dockerConfig.resourceNamespace()).thenReturn(Optional.of("ns1"));
        EmulatorConfig namespacedConfig = Mockito.mock(EmulatorConfig.class);
        when(namespacedConfig.docker()).thenReturn(dockerConfig);

        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setAccountId("000000000000");
        environment.setArn("arn:aws:airflow:us-east-1:000000000000:environment/my-env");
        MwaaEnvironmentManager namespaced = namingManager(namespacedConfig,
                new RegionResolver("us-east-1", "000000000000"));

        assertEquals("floci-aws-ns1-mwaa-000000000000.us-east-1.my-env-db",
                namespaced.dbContainerName(environment));
        assertEquals("floci-aws-ns1-mwaa-000000000000.us-east-1.my-env-airflow",
                namespaced.airflowContainerName(environment));
    }

    @Test
    void anEnvironmentWithoutAnArnIsNamedInTheConfiguredDefaultRegion() {
        EmulatorConfig.DockerConfig dockerConfig = Mockito.mock(EmulatorConfig.DockerConfig.class);
        when(dockerConfig.resourceNamespace()).thenReturn(Optional.empty());
        EmulatorConfig chinaConfig = Mockito.mock(EmulatorConfig.class);
        when(chinaConfig.docker()).thenReturn(dockerConfig);
        MwaaEnvironmentManager china = namingManager(chinaConfig, new RegionResolver("cn-north-1", "000000000000"));

        Environment environment = new Environment();
        environment.setName("my-env");
        environment.setAccountId("000000000000");

        assertEquals("floci-aws-mwaa-000000000000.cn-north-1.my-env-db", china.dbContainerName(environment));
        environment.setArn("arn:aws:airflow:eu-west-1:000000000000:environment/my-env");
        assertEquals("floci-aws-mwaa-000000000000.eu-west-1.my-env-db", china.dbContainerName(environment));
    }

    /** A manager over {@code namingConfig} and {@code regionResolver}, for naming its containers. */
    private MwaaEnvironmentManager namingManager(EmulatorConfig namingConfig, RegionResolver regionResolver) {
        return new MwaaEnvironmentManager(null, lifecycleManager, containerDetector, namingConfig, regionResolver,
                null, ec2Service, logShipper, executionRole);
    }

    @Test
    void scopedContainerNamesDifferForSameNameEnvironments() {
        Environment eastEnvironment = new Environment();
        eastEnvironment.setName("shared-name");
        eastEnvironment.setAccountId("111111111111");
        eastEnvironment.setArn("arn:aws:airflow:us-east-1:111111111111:environment/shared-name");

        Environment westEnvironment = new Environment();
        westEnvironment.setName("shared-name");
        westEnvironment.setAccountId("222222222222");
        westEnvironment.setArn("arn:aws:airflow:eu-west-1:222222222222:environment/shared-name");

        assertNotEquals(manager.dbContainerName(eastEnvironment), manager.dbContainerName(westEnvironment));
        assertNotEquals(manager.airflowContainerName(eastEnvironment), manager.airflowContainerName(westEnvironment));
    }

    @Test
    void healthCheckRequiresMetadatabaseSchedulerAndTriggererHealthy() {
        String allHealthy = "{\"metadatabase\": {\"status\": \"healthy\"}, \"scheduler\": {\"status\": \"healthy\"}, "
                + "\"triggerer\": {\"latest_triggerer_heartbeat\": \"2026-11-15T00:40:57+00:00\", \"status\": \"healthy\"}}";
        String noTriggerer = "{\"metadatabase\": {\"status\": \"healthy\"}, \"scheduler\": {\"status\": \"healthy\"}, "
                + "\"triggerer\": {\"latest_triggerer_heartbeat\": null, \"status\": null}}";

        assertTrue(MwaaEnvironmentManager.isHealthy(allHealthy, "2.10.5", true));
        assertFalse(MwaaEnvironmentManager.isHealthy(noTriggerer, "2.10.5", true));
        assertTrue(MwaaEnvironmentManager.isHealthy(noTriggerer, "2.10.5", false));
    }

    @Test
    void anEnvironmentWithItsTriggererTurnedOffStartsNone() {
        assertTrue(MwaaEnvironmentManager.isTriggererEnabled(null));
        assertTrue(MwaaEnvironmentManager.isTriggererEnabled(Map.of("mwaa.triggerer_enabled", "True")));
        assertFalse(MwaaEnvironmentManager.isTriggererEnabled(Map.of("mwaa.triggerer_enabled", "False")));

        String script = MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", false, false, Set.of());
        assertFalse(script.contains("airflow triggerer"), script);
        assertTrue(script.contains("(while true; do airflow dag-processor; "), script);
        assertTrue(script.contains("(while true; do airflow scheduler; "), script);
        assertTrue(script.endsWith("; echo '[floci-step] webserver'\nexec airflow api-server"), script);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"boto3|true|IMAGE", "# -c in a comment|true|IMAGE",
            "boto3|false|https://raw.githubusercontent.com/apache/airflow/constraints-2.10.5/constraints-3.11.txt",
            "--constraint \"/usr/local/airflow/dags/constraints.txt\"|true|", "-c constraints.txt|false|",
            "-r constrained.txt|true|", "--requirement=nested.txt|true|", "-r ./requirements.txt|true|IMAGE",
            "-r missing.txt|true|IMAGE",
            "-r ${REQUIREMENTS_HOME}/constrained.txt|true|", "-r ${NOT_SET}/constrained.txt|true|IMAGE",
            "'-r \\\nconstrained.txt'|true|", "'# note \\\n-c own.txt'|true|",
            "-r ${REQUIREMENTS_URL}/nested.txt|true|",
            "-r ${REQUIREMENTS_URL}/missing.txt|true|IMAGE"})
    void requirementsWithoutAConstraintGetTheirAirflowVersionsOne(String requirement, boolean inImage, String expected,
                                                                  @TempDir Path dir) throws Exception {
        Path requirements = Files.writeString(dir.resolve("requirements.txt"), "requests\n" + requirement + "\n");
        Files.writeString(dir.resolve("constrained.txt"), "-c own.txt\nboto3\n");
        Files.writeString(dir.resolve("nested.txt"), "-r requirements.txt\n-r \"constrained.txt\"  # ours\n");
        Path constraints = dir.resolve("constraints.txt");
        if (inImage) {
            Files.writeString(constraints, "");
        }
        // The script with its paths in the test's folder, and pip replaced by what prints its arguments.
        String script = "timeout() { shift; if [ \"$1\" = python3 ]; then \"$@\"; else echo \"$@\"; fi; }\n"
                + MwaaEnvironmentManager.requirementsInstallScript("2.10.5")
                .replace("/tmp/mwaa-requirements.txt", requirements.toString())
                .replace("/home/airflow/constraints.txt", constraints.toString())
                .replace("/tmp/mwaa-startup.env", dir.resolve("startup.env").toString())
                .replace("/tmp/mwaa-requirements.exit", dir.resolve("exit").toString());

        ProcessBuilder shell = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        shell.environment().put("REQUIREMENTS_HOME", dir.toString());
        HttpServer files = SimpleFileServer.createFileServer(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), dir.toRealPath(), OutputLevel.NONE);
        files.start();
        String output;
        try {
            shell.environment().put("REQUIREMENTS_URL", "http://127.0.0.1:" + files.getAddress().getPort());
            Process run = shell.start();
            output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, run.waitFor(), output);
        } finally {
            files.stop(0);
        }
        String constraint = expected == null ? "" : "--constraint "
                + ("IMAGE".equals(expected) ? constraints : expected) + " ";
        assertEquals("python -m pip install --no-cache-dir " + constraint
                + "-r " + requirements + "\n", output);
    }

    @Test
    void pluginsAreUnpackedWithTheirPermissionsAtEveryStart(@TempDir Path dir) throws Exception {
        Path archive = dir.resolve("plugins.zip");
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(archive)) {
            for (Map.Entry<String, Integer> file : Map.of("module.py", 0444, "bin/run", 0755).entrySet()) {
                ZipArchiveEntry entry = new ZipArchiveEntry(file.getKey());
                entry.setUnixMode(file.getValue());
                zip.putArchiveEntry(entry);
                zip.write(file.getKey().getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        Path folder = dir.resolve("plugins");

        assertEquals(0, unpackPlugins(archive, folder));
        assertEquals(0, unpackPlugins(archive, folder));

        assertEquals("module.py", Files.readString(folder.resolve("module.py")));
        assertEquals("r--r--r--",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.resolve("module.py"))));
        assertEquals("rwxr-xr-x",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.resolve("bin/run"))));
    }

    @Test
    void aPluginsFileThatIsNoArchiveFailsTheContainersStart(@TempDir Path dir) throws Exception {
        Path broken = Files.writeString(dir.resolve("plugins.zip"), "broken");

        assertNotEquals(0, unpackPlugins(broken, dir.resolve("plugins")));
        assertTrue(MwaaEnvironmentManager.airflowBootstrapScript("2.10.5", true, false, Set.of()).contains(
                MwaaEnvironmentManager.unpackPluginsCommand("/tmp/mwaa-plugins.zip", "/opt/airflow/plugins")
                        + " || exit 1; fi\n"));
    }

    private static int unpackPlugins(Path archive, Path folder) throws Exception {
        return new ProcessBuilder("sh", "-c",
                MwaaEnvironmentManager.unpackPluginsCommand(archive.toString(), folder.toString()))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    @Test
    void airflow3AlsoNeedsItsDagProcessorHealthyAndMovedTheHealthEndpoint() {
        String others = "{\"metadatabase\":{\"status\":\"healthy\"},\"scheduler\":{\"status\":\"healthy\"},"
                + "\"triggerer\":{\"status\":\"healthy\"},\"dag_processor\":";

        assertTrue(MwaaEnvironmentManager.isHealthy(others + "{\"status\":\"healthy\"}}", "3.3.1", true));
        assertFalse(MwaaEnvironmentManager.isHealthy(others + "{\"status\":null}}", "3.3.1", true));
        assertEquals("/api/v2/monitor/health", MwaaEnvironmentManager.healthPath("3.0.6"));
        assertEquals("/health", MwaaEnvironmentManager.healthPath("2.11.2"));
    }

    @Test
    void airflow3RunsItsApiServerAndADagProcessorInsteadOfTheWebserver() {
        String script = MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", true, false, Set.of());

        assertTrue(script.endsWith("; echo '[floci-step] webserver'\nexec airflow api-server"), script);
        assertTrue(script.contains("(while true; do airflow scheduler; "));
        assertTrue(script.contains("(while true; do airflow triggerer; "));
        assertTrue(script.contains("(while true; do airflow dag-processor; "));
        assertTrue(script.indexOf("airflow users create") < script.indexOf("airflow dag-processor"));
        assertFalse(MwaaEnvironmentManager.airflowBootstrapScript("2.11.2", true, false, Set.of())
                .contains("dag-processor"));
    }

    @Test
    void airflow3GetsItsApiServersSettingsAndAirflow2Its() {
        List<String> names = MwaaEnvironmentManager.webserverEnv("3.3.1", Map.of(), false).stream()
                .map(entry -> entry.substring(0, entry.indexOf('='))).toList();

        assertEquals(List.of("AIRFLOW__API__SECRET_KEY", "AIRFLOW__API_AUTH__JWT_SECRET",
                "AIRFLOW__CORE__AUTH_MANAGER", "AIRFLOW__CORE__EXECUTION_API_SERVER_URL",
                "AIRFLOW__API_AUTH__JWT_EXPIRATION_TIME", "AIRFLOW__FAB__CACHE_TTL", "AIRFLOW__FAB__AUTH_BACKENDS"),
                names);
        List<String> set = MwaaEnvironmentManager.webserverEnv("3.3.1",
                Map.of("fab.cache_ttl", "30", "fab.auth_backends", "session"), false);
        assertTrue(set.stream().noneMatch(entry -> entry.startsWith("AIRFLOW__FAB__")), set.toString());
        assertTrue(MwaaEnvironmentManager.webserverEnv("3.3.1", null, false)
                .contains("AIRFLOW__API_AUTH__JWT_EXPIRATION_TIME=43200"));
        assertFalse(MwaaEnvironmentManager.webserverEnv("3.3.1", Map.of("api_auth.jwt_expiration_time", "60"), false)
                .contains("AIRFLOW__API_AUTH__JWT_EXPIRATION_TIME=43200"));
        List<String> airflow2 = MwaaEnvironmentManager.webserverEnv("2.11.2", null, false);
        assertEquals(1, airflow2.size());
        assertTrue(airflow2.getFirst().startsWith("AIRFLOW__WEBSERVER__SECRET_KEY="));
    }

    @Test
    void identityCenterGetsTheAuthManagerThatKeepsTeamsApart() {
        assertTrue(MwaaEnvironmentManager.webserverEnv("3.3.1", null, true)
                .contains("AIRFLOW__CORE__AUTH_MANAGER=mwaa_auth_manager.MwaaAuthManager"));
    }

    @Test
    void eachTeamIsADagBundleBesideTheSharedOne() {
        assertEquals(List.of(), MwaaEnvironmentManager.teamsEnv(Set.of()));
        assertEquals(List.of("AIRFLOW__CORE__MULTI_TEAM=True", "AIRFLOW__DAG_PROCESSOR__DAG_BUNDLE_CONFIG_LIST=["
                + "{\"name\":\"dags-folder\",\"classpath\":\"airflow.dag_processing.bundles.local.LocalDagBundle\","
                + "\"kwargs\":{}},"
                + "{\"name\":\"team-ml-ops\",\"classpath\":\"airflow.dag_processing.bundles.local.LocalDagBundle\","
                + "\"team_name\":\"ml-ops\",\"kwargs\":{\"path\":\"/opt/airflow/teams/ml-ops\"}}]"),
                MwaaEnvironmentManager.teamsEnv(Set.of("ml-ops")));
    }

    @Test
    void airflowKnowsTheTeamsBeforeItReadsTheirDags() {
        String script = MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", true, false, Set.of("ml-ops"));

        assertTrue(script.contains("mkdir -p /opt/airflow/teams/ml-ops\nairflow db migrate && airflow teams sync && "),
                script);
        assertTrue(script.contains("export AIRFLOW__CORE__MULTI_TEAM=\"$_FLOCI_ORIG_AIRFLOW__CORE__MULTI_TEAM\""));
        assertFalse(MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", true, false, Set.of()).contains("team"));
    }

    @Test
    void eachVersionProtectsOnlyTheVariablesItsContainerHas() {
        // Restoring one the container does not have would leave Airflow 2 with an empty auth manager.
        assertFalse(MwaaEnvironmentManager.airflowBootstrapScript("2.11.2", true, false, Set.of())
                .contains("AIRFLOW__CORE__AUTH_MANAGER"));
        assertTrue(MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", true, false, Set.of()).contains(
                "export AIRFLOW__CORE__AUTH_MANAGER=\"$_FLOCI_ORIG_AIRFLOW__CORE__AUTH_MANAGER\""));
        assertEquals(List.of(), MwaaEnvironmentManager.airflowConfigurationOptionsEnv(
                Map.of("api_auth.jwt_secret", "mine"), "3.3.1"));
        assertEquals(List.of("AIRFLOW__API_AUTH__JWT_SECRET=mine"),
                MwaaEnvironmentManager.airflowConfigurationOptionsEnv(Map.of("api_auth.jwt_secret", "mine"), "2.11.2"));
    }

    @Test
    void healthCheckRequiresBothMetadatabaseAndSchedulerHealthy() {
        String bothHealthy = "{\"metadatabase\":{\"status\":\"healthy\"},\"scheduler\":{\"status\":\"healthy\"}}";
        assertTrue(MwaaEnvironmentManager.healthySection(bothHealthy, "metadatabase"));
        assertTrue(MwaaEnvironmentManager.healthySection(bothHealthy, "scheduler"));

        String schedulerUnhealthy = "{\"metadatabase\":{\"status\":\"healthy\"},\"scheduler\":{\"status\":\"unhealthy\"}}";
        assertTrue(MwaaEnvironmentManager.healthySection(schedulerUnhealthy, "metadatabase"));
        assertFalse(MwaaEnvironmentManager.healthySection(schedulerUnhealthy, "scheduler"));
    }

    @Test
    void bootstrapScriptSnapshotsAndRestoresProtectedVarsAroundTheStartupScript() {
        String script = MwaaEnvironmentManager.airflowBootstrapScript("2.10.5", true, false, Set.of());

        int snapshotIdx = script.indexOf("_FLOCI_ORIG_AIRFLOW__CORE__FERNET_KEY=\"$AIRFLOW__CORE__FERNET_KEY\"");
        int startupIdx = script.indexOf("/startup.sh");
        int restoreIdx = script.indexOf("export AIRFLOW__CORE__FERNET_KEY=\"$_FLOCI_ORIG_AIRFLOW__CORE__FERNET_KEY\"");

        assertTrue(snapshotIdx >= 0, "must snapshot the original value before the startup script can touch it");
        assertTrue(restoreIdx >= 0, "must re-export the snapshotted value after the startup script runs");
        assertTrue(snapshotIdx < startupIdx && startupIdx < restoreIdx,
                "ordering must be snapshot -> startup script -> restore, so an override can't survive");

        // Spot-check a Floci-specific (non-AWS-reserved) var too, since a script accidentally
        // clobbering AWS_ENDPOINT_URL would break the AWS-SDK-redirection this environment depends on.
        assertTrue(script.contains("_FLOCI_ORIG_AWS_ENDPOINT_URL=\"$AWS_ENDPOINT_URL\""));
        assertTrue(script.contains("export AWS_ENDPOINT_URL=\"$_FLOCI_ORIG_AWS_ENDPOINT_URL\""));
    }

    /** Sudoers-grant and startup-script injection, verified against a mocked DockerClient — mirrors
     *  EksClusterManagerTest's InjectEcrRegistryMirror nested class for the same kind of assertion. */
    @Nested
    class ContainerFileInjection {

        private DockerClient dockerClient;
        private CopyArchiveToContainerCmd copyCmd;

        @BeforeEach
        void setUpDockerClient() {
            dockerClient = Mockito.mock(DockerClient.class);
            copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
        }

        private void failCopiesTo(String remotePath) {
            CopyArchiveToContainerCmd failing = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(failing.exec()).thenThrow(new RuntimeException("docker cp failed"));
            when(copyCmd.withRemotePath(remotePath)).thenReturn(failing);
        }

        /** Without the link Airflow has no home to start in; the sudoers grant is only best-effort. */
        @Test
        void aMissingAirflowHomeLinkStopsTheStartAndAMissingSudoersGrantDoesNot() {
            failCopiesTo("/etc/sudoers.d");
            startAirflowAndCaptureSpec(false, null);
            failCopiesTo("/usr/local");
            Environment environment = new Environment();
            environment.setName("my-env");

            assertThrows(RuntimeException.class, () -> manager.startAirflowContainer(
                    environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, null));

            verify(lifecycleManager).removeIfExists("airflow-container-id");
            verify(lifecycleManager, times(1)).startCreated(anyString(), any());
        }

        @Test
        void sudoersGrantIsAlwaysInjectedEvenWithoutAStartupScript() {
            startAirflowAndCaptureSpec(false, null);

            verify(copyCmd).withRemotePath("/etc/sudoers.d");
            verify(copyCmd).withRemotePath("/usr/local");
            verify(copyCmd, times(2)).exec();
        }

        @Test
        void startupScriptIsInjectedInAdditionToTheSudoersGrantWhenProvided() {
            startAirflowAndCaptureSpec(false, "export FOO=bar\n".getBytes());

            verify(copyCmd).withRemotePath("/etc/sudoers.d");
            verify(copyCmd).withRemotePath("/");
            verify(copyCmd, times(3)).exec();
        }

        @Test
        void requirementsAreInjectedBeforeTheContainerStartsWhenProvided() {
            startAirflowAndCaptureSpec(false, null, "boto3\n".getBytes(StandardCharsets.UTF_8));

            verify(copyCmd).withRemotePath("/etc/sudoers.d");
            verify(copyCmd, times(2)).withRemotePath("/tmp");
            verify(copyCmd, times(4)).exec();
        }

        @Test
        void aPluginsFileThatCannotBeCopiedPreventsTheContainerFromStarting() {
            failCopiesTo("/tmp");
            when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
            Environment environment = new Environment();
            environment.setName("my-env");

            assertThrows(IllegalStateException.class, () -> manager.startAirflowContainer(
                    environment, "2.10.5", "172.18.0.9", "db-secret-pw", null, null, new byte[] {1}));

            verify(lifecycleManager).removeIfExists("airflow-container-id");
            verify(lifecycleManager, never()).startCreated(anyString(), any());
        }

        @Test
        void requirementsInjectionFailurePreventsTheContainerFromStarting() {
            failCopiesTo("/tmp");
            when(lifecycleManager.create(any())).thenReturn("airflow-container-id");

            Environment environment = new Environment();
            environment.setName("my-env");

            assertThrows(IllegalStateException.class, () -> manager.startAirflowContainer(
                    environment, "2.10.5", "172.18.0.9", "db-secret-pw", null,
                    "boto3\n".getBytes(StandardCharsets.UTF_8), null));

            verify(lifecycleManager).removeIfExists("airflow-container-id");
            verify(lifecycleManager, never()).startCreated(anyString(), any());
        }

        @Test
        void startupScriptInjectionFailurePreventsTheContainerFromStarting() {
            failCopiesTo("/");
            when(lifecycleManager.create(any())).thenReturn("airflow-container-id");

            Environment environment = new Environment();
            environment.setName("my-env");

            assertThrows(IllegalStateException.class, () -> manager.startAirflowContainer(
                    environment, "2.10.5", "172.18.0.9", "db-secret-pw", "export FOO=bar\n".getBytes(), null, null));

            verify(lifecycleManager).removeIfExists("airflow-container-id");
            verify(lifecycleManager, never()).startCreated(anyString(), any());
        }
    }

    /** Crash detection the readiness poller relies on to stop waiting on dead containers, verified
     *  against a mocked DockerClient (mirrors BatchDockerRunnerTest's deep-stub style). */
    @Nested
    class ContainerExitDetection {

        private DockerClient dockerClient;

        @BeforeEach
        void setUpDockerClient() {
            dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        }

        private Environment environmentWithContainers(String dbContainerId, String airflowContainerId) {
            Environment environment = new Environment();
            environment.setName("my-env");
            environment.setDbContainerId(dbContainerId);
            environment.setAirflowContainerId(airflowContainerId);
            return environment;
        }

        @Test
        void reportsNotExitedWhileBothContainersAreStillRunning() {
            when(dockerClient.inspectContainerCmd("db-container-id").exec().getState().getRunning())
                    .thenReturn(true);
            when(dockerClient.inspectContainerCmd("airflow-container-id").exec().getState().getRunning())
                    .thenReturn(true);

            assertFalse(manager.hasAnyContainerExited(environmentWithContainers("db-container-id", "airflow-container-id")));
        }

        @Test
        void reportsExitedOnceTheAirflowContainerHasStopped() {
            when(dockerClient.inspectContainerCmd("db-container-id").exec().getState().getRunning())
                    .thenReturn(true);
            when(dockerClient.inspectContainerCmd("airflow-container-id").exec().getState().getRunning())
                    .thenReturn(false);

            assertTrue(manager.hasAnyContainerExited(environmentWithContainers("db-container-id", "airflow-container-id")));
        }

        @Test
        void reportsExitedOnceTheSiblingPostgresContainerHasStopped() {
            // Airflow itself keeps running when Postgres dies underneath it, it just never reports
            // metadatabase healthy, so this must be detected independently of the Airflow
            // container's own running state.
            when(dockerClient.inspectContainerCmd("db-container-id").exec().getState().getRunning())
                    .thenReturn(false);
            when(dockerClient.inspectContainerCmd("airflow-container-id").exec().getState().getRunning())
                    .thenReturn(true);

            assertTrue(manager.hasAnyContainerExited(environmentWithContainers("db-container-id", "airflow-container-id")));
        }

        @Test
        void reportsExitedWhenEitherContainerHasBeenRemoved() {
            when(dockerClient.inspectContainerCmd("db-container-id").exec().getState().getRunning())
                    .thenReturn(true);
            when(dockerClient.inspectContainerCmd("airflow-container-id").exec())
                    .thenThrow(new NotFoundException("no such container"));

            assertTrue(manager.hasAnyContainerExited(environmentWithContainers("db-container-id", "airflow-container-id")));
        }

        @Test
        void reportsNotExitedWhenNeitherContainerHasBeenCreatedYet() {
            assertFalse(manager.hasAnyContainerExited(new Environment()));
        }

        @Test
        void reportsNotExitedWhenTheDockerDaemonInspectFailsForAnUnrelatedReason() {
            // Anything other than NotFoundException is inconclusive, not "the container is gone" -
            // must not propagate, since the readiness poller shares one loop across every CREATING
            // environment and a thrown exception here would starve every other environment's check
            // for this poll tick, not just this one's.
            when(dockerClient.inspectContainerCmd("db-container-id").exec().getState().getRunning())
                    .thenReturn(true);
            when(dockerClient.inspectContainerCmd("airflow-container-id").exec())
                    .thenThrow(new RuntimeException("docker daemon connection reset"));

            assertFalse(manager.hasAnyContainerExited(environmentWithContainers("db-container-id", "airflow-container-id")));
        }
    }

    /**
     * Explicit DeleteEnvironment tears down through {@code stopEnvironment}. The shutdown
     * retention option is decided by {@link MwaaService#shutdown()} and must not turn a Delete
     * into metadata removal that leaves the containers running.
     */
    @Test
    void stopEnvironmentRemovesContainersEvenWhenShutdownRetentionIsEnabled() {
        when(mwaaConfig.keepRunningOnShutdown()).thenReturn(true);
        Environment environment = new Environment();
        environment.setName("deleted-env");
        environment.setAirflowContainerId("airflow-container-id");
        environment.setDbContainerId("db-container-id");

        manager.stopEnvironment(environment);

        Mockito.verify(lifecycleManager).stopAndRemove("airflow-container-id", null);
        Mockito.verify(lifecycleManager).stopAndRemove("db-container-id", null);
    }

    @Test
    void runAirflowCliRunsTheAirflowCommandInTheAirflowContainer() throws Exception {
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, "airflow-container-id", 2,
                "dag1\n", "warning\n");

        ContainerExec.Result result = manager.runAirflowCli("airflow-container-id", "2.10.5", "dags list");

        assertEquals(List.of(List.of("airflow", "dags", "list")), commands);
        assertEquals(2, result.exitCode());
        assertEquals("dag1\n", result.stdout());
        assertEquals("warning\n", result.stderr());
    }

    @Nested
    class AirflowCli {

        private static final String AIRFLOW_ID = "airflow-container-id";
        private DockerClient dockerClient;

        @BeforeEach
        void stubDocker() {
            dockerClient = Mockito.mock(DockerClient.class);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        }

        @Test
        void shellSyntaxInACliCommandReachesAirflowAsPlainArguments() throws Exception {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "dags list ; touch /tmp/pwned $(id) `id` | cat > /tmp/out");

            assertEquals(List.of(List.of("airflow", "dags", "list", ";", "touch", "/tmp/pwned", "$(id)", "`id`",
                    "|", "cat", ">", "/tmp/out")), commands);
        }

        @Test
        void unsupportedCommandsNeverReachTheAirflowContainer() throws Exception {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            for (String command : List.of("users list", "users create", "db shell", "config get-value",
                    "webserver", "scheduler", "celery worker", "dags unknown", "dags", "")) {
                ContainerExec.Result result = manager.runAirflowCli(AIRFLOW_ID, "2.10.5", command);
                assertEquals(1, result.exitCode(), command);
                assertTrue(result.stderr().contains("not supported"), command);
            }
            assertEquals(List.of(), commands);
        }

        @Test
        void allowsEverySupportedMwaaCliCommand() {
            for (String command : List.of(
                    "cheat-sheet", "version", "connections add", "connections delete",
                    "dags backfill", "dags delete", "dags list", "dags list-import-errors",
                    "dags list-jobs", "dags list-runs", "dags next-execution", "dags pause",
                    "dags report", "dags reserialize", "dags show", "dags state", "dags test",
                    "dags trigger", "dags unpause", "db clean", "providers behaviours",
                    "providers get", "providers hooks", "providers links", "providers list",
                    "providers notifications", "providers secrets", "providers triggerer",
                    "providers widgets", "roles add-perms", "roles create", "roles del-perms",
                    "roles list", "tasks clear", "tasks failed-deps", "tasks list", "tasks render",
                    "tasks run", "tasks state", "tasks states-for-dag-run", "tasks test",
                    "variables delete", "variables get", "variables list", "variables set")) {
                assertTrue(MwaaEnvironmentManager.isSupportedCliCommand(List.of(command.split(" ")), "2.8.1"), command);
            }
        }

        @Test
        void airflow3HasItsOwnListOfSupportedCommands() {
            for (String command : List.of(
                    "assets details", "assets list", "assets materialize", "backfill create", "cheat-sheet",
                    "connections add", "connections delete", "dags delete", "dags list", "dags list-jobs",
                    "dags list-import-errors", "dags list-runs", "dags next-execution", "dags pause",
                    "dags report", "dags reserialize", "dags show", "dags state", "dags test", "dags trigger",
                    "dags unpause", "db clean", "providers behaviours", "providers get", "providers hooks",
                    "providers links", "providers list", "providers notifications", "providers secrets",
                    "providers triggers", "providers widgets", "tasks clear", "tasks failed-deps", "tasks list",
                    "tasks render", "tasks state", "tasks states-for-dag-run", "tasks test", "variables delete",
                    "variables get", "variables set", "variables list", "version")) {
                assertTrue(MwaaEnvironmentManager.isSupportedCliCommand(List.of(command.split(" ")), "3.0.6"), command);
            }
            for (String command : List.of("dags backfill", "roles list", "tasks run", "providers triggerer")) {
                assertFalse(MwaaEnvironmentManager.isSupportedCliCommand(List.of(command.split(" ")), "3.0.6"), command);
            }
            assertFalse(MwaaEnvironmentManager.isSupportedCliCommand(List.of("assets", "list"), "2.11.2"));
        }

        @Test
        void providersNotificationsNeedsAirflow28() throws Exception {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            ContainerExec.Result refused = manager.runAirflowCli(AIRFLOW_ID, "2.7.2", "providers notifications");
            manager.runAirflowCli(AIRFLOW_ID, "2.7.2", "providers triggerer");
            manager.runAirflowCli(AIRFLOW_ID, "2.8.1", "providers notifications");

            assertEquals(1, refused.exitCode());
            assertTrue(refused.stderr().contains("not supported"));
            assertEquals(List.of(List.of("airflow", "providers", "triggerer"),
                    List.of("airflow", "providers", "notifications")), commands);
        }

        @Test
        void quotedCliArgumentsReachAirflowWhole() throws Exception {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "dags trigger -c '{\"key\": \"a b\"}' my_dag");
            manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "variables set greeting \"say \\\"hi\\\" to $USER\" ''");
            manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "variables get two\\ words");

            assertEquals(List.of(
                    List.of("airflow", "dags", "trigger", "-c", "{\"key\": \"a b\"}", "my_dag"),
                    List.of("airflow", "variables", "set", "greeting", "say \"hi\" to $USER", ""),
                    List.of("airflow", "variables", "get", "two words")), commands);
        }

        @Test
        void backslashNewlineJoinsTheTextOnEitherSide() throws Exception {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "variables set greeting hel\\\nlo \"wor\\\nld\"");

            assertEquals(List.of(List.of("airflow", "variables", "set", "greeting", "hello", "world")), commands);
        }

        @Test
        void onlySpacesTabsAndNewlinesSeparateArguments() throws Exception {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "variables\tset\ngreeting hello\u2003world");

            assertEquals(List.of(List.of("airflow", "variables", "set", "greeting", "hello\u2003world")), commands);
        }

        @Test
        void unterminatedQuoteIsRejectedWithoutRunningAnything() {
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, AIRFLOW_ID, 0, "", "");

            assertThrows(IllegalArgumentException.class,
                    () -> manager.runAirflowCli(AIRFLOW_ID, "2.10.5", "dags trigger -c '{\"key\": 1}"));
            assertEquals(List.of(), commands);
        }
    }

    @Nested
    class Restart {

        private static final String[] SECRETS = {
                "AIRFLOW__DATABASE__SQL_ALCHEMY_CONN="
                        + "postgresql+psycopg2://airflow:running-db-pw@172.18.0.9:5432/airflow",
                "AIRFLOW__CORE__FERNET_KEY=running-fernet-key",
                "_AIRFLOW_WWW_USER_PASSWORD=running-admin-pw"};

        private Environment environment;
        private DockerClient docker;

        @BeforeEach
        void anEnvironment() {
            environment = new Environment();
            environment.setName("my-env");
            environment.setAirflowVersion("2.10.3");
            docker = dockerTakingCopies();
            when(lifecycleManager.getDockerClient()).thenReturn(docker);
            // Docker has no container of any name a test does not give one.
            when(docker.inspectContainerCmd(anyString())).thenAnswer(invocation -> Mockito.mock(
                    InspectContainerCmd.class, missing -> {
                        throw new NotFoundException("No such container: " + invocation.getArgument(0));
                    }));
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.of(Set.of()));
        }

        private void withSavedSecrets() {
            environment.setDbPassword("saved-db-pw");
            environment.setFernetKey("saved-fernet-key");
            environment.setAirflowAdminPassword("saved-admin-pw");
        }

        /** A container Docker has under {@code name}, started with {@code env}. */
        private void survivor(String name, String id, boolean running, String... env) {
            InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class, Mockito.RETURNS_DEEP_STUBS);
            when(response.getId()).thenReturn(id);
            when(response.getState().getRunning()).thenReturn(running);
            when(response.getConfig().getEnv()).thenReturn(env);
            InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
            when(inspect.exec()).thenReturn(response);
            Mockito.doReturn(inspect).when(docker).inspectContainerCmd(name);
        }

        /** Docker answers no inspect of any container. */
        private void dockerCannotSay() {
            when(docker.inspectContainerCmd(anyString())).thenThrow(new IllegalStateException("daemon unreachable"));
        }

        private String legacy(String name) {
            return ContainerStorageHelper.legacyDockerName(config, name);
        }

        private String airflowName() {
            return manager.airflowContainerName(environment);
        }

        private String dbName() {
            return manager.dbContainerName(environment);
        }

        private ContainerSpec createdSpec() {
            ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
            verify(lifecycleManager).create(spec.capture());
            return spec.getValue();
        }

        @Test
        void aRestartedAirflowGetsTheSecretsItsDatabaseWasSetUpWith() {
            withSavedSecrets();
            when(containerDetector.isRunningInContainer()).thenReturn(false);
            when(lifecycleManager.create(any())).thenReturn("airflow-container-id");
            when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenReturn(new ContainerInfo(
                    "airflow-container-id", Map.of(8080, new EndpointInfo("172.18.0.5", 8080))));

            manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "saved-db-pw", null, null, null);

            ContainerSpec spec = createdSpec();
            assertTrue(spec.env().contains("AIRFLOW__CORE__FERNET_KEY=saved-fernet-key"));
            assertTrue(spec.env().contains("_AIRFLOW_WWW_USER_PASSWORD=saved-admin-pw"));
            assertEquals("saved-fernet-key", environment.getFernetKey());
            assertEquals("saved-admin-pw", environment.getAirflowAdminPassword());
        }

        @Test
        void aNewEnvironmentStartsOnEmptyVolumesWithSecretsOfItsOwn() {
            withSavedSecrets();
            when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop here"));

            assertThrows(IllegalStateException.class,
                    () -> manager.startEnvironment(environment, "2.10.5", null, null, null));

            InOrder inOrder = Mockito.inOrder(lifecycleManager);
            for (String volume : List.of(dbName(), airflowName() + "-dags", airflowName() + "-logs")) {
                inOrder.verify(lifecycleManager).removeVolumeStrict(volume);
                inOrder.verify(lifecycleManager).removeVolumeStrict(legacy(volume));
            }
            inOrder.verify(lifecycleManager).ensureVolume(dbName());
            assertNotEquals("saved-db-pw", environment.getDbPassword());
            assertNotEquals("saved-fernet-key", environment.getFernetKey());
            assertNotEquals("saved-admin-pw", environment.getAirflowAdminPassword());
        }

        @Test
        void aRestartKeepsTheVolumesAndTheSecretsTheDatabaseWasSetUpWith() {
            withSavedSecrets();
            Set<String> volumes = Set.of(dbName());
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.of(volumes));
            when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop here"));

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            ContainerSpec spec = createdSpec();
            assertTrue(spec.env().contains("POSTGRES_PASSWORD=saved-db-pw"));
            assertEquals(List.of(dbName()), spec.mounts().stream().map(Mount::getSource).toList());
            verify(lifecycleManager).ensureVolume(dbName());
            verify(lifecycleManager, never()).removeVolumeStrict(anyString());
            verify(lifecycleManager, never()).removeVolume(anyString());
            assertEquals("saved-fernet-key", environment.getFernetKey());
        }

        @Test
        void aRestartUsesTheVolumeAnOlderFlociLeftWhenOnlyThatOneIsThere() {
            withSavedSecrets();
            Set<String> volumes = Set.of(legacy(dbName()));
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.of(volumes));
            when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop here"));

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            assertEquals(List.of(legacy(dbName())), createdSpec().mounts().stream().map(Mount::getSource).toList());
            verify(lifecycleManager).ensureVolume(legacy(dbName()));
        }

        @Test
        void aRestartGivesBackTheVpcAddressOfAContainerRemovedFromOutside() {
            withSavedSecrets();
            airflowContainerStarts();
            subnetInVpc("subnet-a", "vpc-1");
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a"))
                    .thenReturn(Optional.of("172.31.0.25"));
            when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a",
                    "airflow-container-id", "172.31.0.25")).thenReturn(Optional.of("floci-vpc-1"));
            environment.setAccountId("000000000000");
            environment.setNetworkConfiguration(environmentInSubnets("subnet-a").getNetworkConfiguration());
            manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "saved-db-pw", null, null, null);
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.empty());

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.25");
            assertFalse(manager.holdsSubnet("000000000000", "us-east-1", "subnet-a"));
        }

        @Test
        void aRestartDockerCannotListTheVolumesOfIsRefused() {
            withSavedSecrets();
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.empty());

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(lifecycleManager, never()).ensureVolume(anyString());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void aRestartWithoutTheSavedSecretsIsRefused() {
            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void containersLeftUnderEitherNameGoBeforeARestart() {
            withSavedSecrets();
            survivor(airflowName(), "old-airflow", true);
            survivor(legacy(dbName()), "old-legacy-db", false);
            when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop here"));

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            InOrder inOrder = Mockito.inOrder(lifecycleManager);
            inOrder.verify(lifecycleManager).removeIfExistsStrict("old-airflow");
            inOrder.verify(lifecycleManager).removeIfExistsStrict("old-legacy-db");
            inOrder.verify(lifecycleManager).create(any());
        }

        @Test
        void theRestOfAFollowedLogIsReadBeforeARestartRemovesItsContainer() throws Exception {
            withSavedSecrets();
            airflowContainerStarts();
            Closeable reader = Mockito.mock(Closeable.class);
            when(logShipper.follow(any(), eq("airflow-container-id"))).thenReturn(reader);
            manager.startAirflowContainer(environment, "2.10.5", "172.18.0.9", "saved-db-pw", null, null, null);
            survivor(airflowName(), "airflow-container-id", false);
            Mockito.doThrow(new IllegalStateException("Failed to remove container")).doNothing()
                    .when(lifecycleManager).stopAndRemoveStrict("airflow-container-id", reader);
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.empty());

            for (int attempt = 0; attempt < 2; attempt++) {
                assertThrows(IllegalStateException.class,
                        () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));
            }

            // The reader is left to the removal, which closes it once the container is gone, on the second attempt too.
            verify(lifecycleManager, times(2)).stopAndRemoveStrict("airflow-container-id", reader);
            verify(lifecycleManager, never()).removeIfExistsStrict("airflow-container-id");
            verify(reader, never()).close();
        }

        /** The SQL statements and shell commands run in a container, without the program that runs them. */
        private static List<String> statements(List<List<String>> commands) {
            return commands.stream().map(List::getLast).toList();
        }

        @Test
        void theDatabaseIsCopiedOnceAirflowIsGone() {
            withSavedSecrets();
            environment.setAirflowContainerId("old-airflow");
            environment.setDbContainerId("running-db");
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "running-db", 0,
                    "airflow_before_1\n", "");

            manager.snapshotDatabase(environment, "airflow_before_2");

            verify(lifecycleManager).removeIfExistsStrict("old-airflow");
            assertEquals(List.of("SELECT datname FROM pg_database WHERE datname LIKE 'airflow_before_%'",
                    "DROP DATABASE airflow_before_1",
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'airflow'",
                    "CREATE DATABASE airflow_before_2 TEMPLATE airflow"), statements(commands));
        }

        @Test
        void aRollbackPutsTheCopyBackBeforeAirflowStarts() {
            withSavedSecrets();
            environment.setDatabaseSnapshot("airflow_before_2");
            survivor("new-db", "new-db", true);
            when(lifecycleManager.create(any())).thenReturn("new-db")
                    .thenThrow(new IllegalStateException("stop at Airflow"));
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "new-db", 0, "1\n", "");

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            assertEquals(List.of("SELECT 1 FROM pg_database WHERE datname = 'airflow_before_2'",
                    "DROP DATABASE IF EXISTS airflow WITH (FORCE)",
                    "ALTER DATABASE airflow_before_2 RENAME TO airflow"),
                    statements(commands).subList(1, commands.size()));
            assertNull(environment.getDatabaseSnapshot());
        }

        @Test
        void aRunningDatabaseIsNotStartedAgainForACopy() {
            survivor(dbName(), "running-db", true);

            manager.ensureDatabase(environment);

            assertEquals("running-db", environment.getDbContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void aRunningDatabaseStillWithoutItsCopyGetsItBackBeforeAnotherIsMade() {
            withSavedSecrets();
            environment.setDatabaseSnapshot("airflow_before_2");
            survivor(dbName(), "running-db", true);
            survivor("new-db", "new-db", true);
            when(lifecycleManager.create(any())).thenReturn("new-db");
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "new-db", 0, "1\n", "");

            manager.ensureDatabase(environment);

            assertEquals("ALTER DATABASE airflow_before_2 RENAME TO airflow", statements(commands).getLast());
            assertNull(environment.getDatabaseSnapshot());
        }

        @Test
        void aCopyThatFailsSaysWhy() {
            environment.setDbContainerId("running-db");
            ContainerExecStubs.completeEveryExec(docker, "running-db", 1, "", "NOTICE: x\nERROR: disk full\n");

            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> manager.snapshotDatabase(environment, "airflow_before_2"));

            assertEquals("Could not update the metadata database: ERROR: disk full", failure.getMessage());
        }

        @ParameterizedTest
        @CsvSource({"2.11.2, 1, airflow db downgrade --to-version 2.11.2 -y",
                "3.0.6, 2, airflow db downgrade --to-version 3.0.6 -y && airflow fab-db downgrade --to-version 2.4.1 -y"})
        void theNewerVersionTakesTheDatabaseDown(String toVersion, int containers, String command) {
            withSavedSecrets();
            environment.setDbContainerId("running-db");
            InspectContainerResponse db = Mockito.mock(InspectContainerResponse.class, Mockito.RETURNS_DEEP_STUBS);
            when(db.getNetworkSettings().getNetworks()).thenReturn(Map.of());
            when(db.getNetworkSettings().getIpAddress()).thenReturn("172.18.0.9");
            InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
            when(inspect.exec()).thenReturn(db);
            Mockito.doReturn(inspect).when(docker).inspectContainerCmd("running-db");
            when(lifecycleManager.create(any())).thenReturn("one-off");
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "one-off", 0, "2.4.1\n", "");

            manager.downgradeDatabase(environment, "3.3.1", toVersion);

            assertEquals(command, statements(commands).getLast());
            ArgumentCaptor<ContainerSpec> specs = ArgumentCaptor.forClass(ContainerSpec.class);
            verify(lifecycleManager, times(containers)).create(specs.capture());
            assertEquals("apache/airflow:3.3.1-python3.12", specs.getValue().image());
            assertTrue(specs.getValue().env().contains("AIRFLOW__DATABASE__SQL_ALCHEMY_CONN="
                    + "postgresql+psycopg2://airflow:saved-db-pw@172.18.0.9:5432/airflow"));
            verify(lifecycleManager, times(containers)).removeIfExistsStrict("one-off");
        }

        @Test
        void aRestartDoesNotStartBesideAContainerDockerWillNotRemove() {
            withSavedSecrets();
            survivor(legacy(dbName()), "stuck-db", true);
            Mockito.doThrow(new IllegalStateException("Failed to remove stale container stuck-db"))
                    .when(lifecycleManager).removeIfExistsStrict("stuck-db");

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void aRestartDoesNotStartWhenDockerCannotSayWhatIsLeft() {
            withSavedSecrets();
            dockerCannotSay();

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void stoppingTheContainersRemovesThemByIdAndByNameAndKeepsTheVolumes() {
            environment.setAirflowContainerId("airflow-container-id");
            environment.setDbContainerId("db-container-id");
            survivor(legacy(airflowName()), "unreached-airflow", true);

            manager.stopContainers(environment);

            verify(lifecycleManager).stopAndRemove("airflow-container-id", null);
            verify(lifecycleManager).stopAndRemove("db-container-id", null);
            verify(lifecycleManager).removeIfExistsStrict("unreached-airflow");
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @Test
        void stoppingOnlyItsOwnContainersLeavesItsNamesAlone() {
            environment.setAirflowContainerId("airflow-container-id");
            environment.setDbContainerId("db-container-id");
            survivor(airflowName(), "recreated-airflow", true);

            manager.stopOwnContainers(environment);

            verify(lifecycleManager).stopAndRemove("airflow-container-id", null);
            verify(lifecycleManager).stopAndRemove("db-container-id", null);
            verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @Test
        void stoppingTheEnvironmentRemovesWhatIsLeftUnderItsNamesInEitherScheme() {
            survivor(airflowName(), "survivor-airflow", true);

            manager.stopEnvironment(environment);

            verify(lifecycleManager).removeIfExistsStrict("survivor-airflow");
            for (String volume : List.of(dbName(), airflowName() + "-dags", airflowName() + "-logs")) {
                verify(lifecycleManager).removeVolume(volume);
                verify(lifecycleManager).removeVolume(legacy(volume));
            }
        }

        @Test
        void aDockerThatCannotSayWhatIsLeftDoesNotStopTheDelete() {
            dockerCannotSay();

            manager.stopEnvironment(environment);

            verify(lifecycleManager).removeVolume(dbName());
        }

        @Test
        void runningContainersAreTakenOverWithTheSecretsTheyRunWith() {
            survivor(airflowName(), "running-airflow", true, SECRETS);
            survivor(dbName(), "running-db", true);
            when(lifecycleManager.adopt(eq("running-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "running-airflow", Map.of(8080, new EndpointInfo("localhost", 32768))));

            assertTrue(manager.adoptRunningEnvironment(environment));

            assertEquals("running-airflow", environment.getAirflowContainerId());
            assertEquals("running-db", environment.getDbContainerId());
            assertEquals("running-db-pw", environment.getDbPassword());
            assertEquals("running-fernet-key", environment.getFernetKey());
            assertEquals("running-admin-pw", environment.getAirflowAdminPassword());
            assertEquals("localhost", environment.getAirflowInternalHost());
            assertEquals(32768, environment.getAirflowInternalPort());
        }

        @Test
        void aContainerTakenOverIsHandedANewSessionOfItsRole() {
            List<String> env = new ArrayList<>(List.of(SECRETS));
            env.add("AIRFLOW_HOME=/usr/local/airflow");
            env.add("AWS_CONTAINER_CREDENTIALS_FULL_URI=http://127.0.0.1:51679/");
            survivor(airflowName(), "running-airflow", true, env.toArray(String[]::new));
            survivor(dbName(), "running-db", true);
            when(lifecycleManager.adopt(eq("running-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "running-airflow", Map.of(8080, new EndpointInfo("localhost", 32768))));
            when(executionRole.current(environment)).thenReturn(Optional.of(roleSession("ASIANEXT")));

            assertTrue(manager.adoptRunningEnvironment(environment));

            assertEquals("ASIANEXT", environment.getExecutionRoleKeyId());
            verify(docker).copyArchiveToContainerCmd("running-airflow");
        }

        @Test
        void theLogOfAContainerTakenOverIsReadOnFromTheStepItsScriptIsAt() throws Exception {
            survivor(airflowName(), "running-airflow", true, SECRETS);
            survivor(dbName(), "running-db", true);
            when(docker.inspectContainerCmd(airflowName()).exec().getConfig().getCmd()).thenReturn(
                    new String[] {"-c", MwaaEnvironmentManager.airflowBootstrapScript("3.3.1", true, false, Set.of())});
            when(lifecycleManager.adopt(eq("running-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "running-airflow", Map.of(8080, new EndpointInfo("localhost", 32768))));
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "running-airflow", 0,
                    "requirements\n", "");
            Closeable reader = Mockito.mock(Closeable.class);
            when(logShipper.followSince(eq(environment), eq("running-airflow"), any(), eq("requirements")))
                    .thenReturn(reader);

            assertTrue(manager.adoptRunningEnvironment(environment));

            assertTrue(commands.contains(List.of("cat", "/tmp/floci-step")), commands::toString);
            manager.stopOwnContainers(environment);
            verify(lifecycleManager).stopAndRemove("running-airflow", reader);
            verify(reader).close();
        }

        @ParameterizedTest
        @CsvSource({"/opt/airflow, 1, false", "/opt/airflow, 1, true", "/usr/local/airflow, 0, false"})
        void aContainerStartedWithTheImagesAirflowHomeIsGivenAmazonMwaasWhenTakenOver(String home, int links,
                                                                                    boolean copyFails) {
            List<String> env = new ArrayList<>(List.of(SECRETS));
            env.add("AIRFLOW_HOME=" + home);
            survivor(airflowName(), "running-airflow", true, env.toArray(String[]::new));
            survivor(dbName(), "running-db", true);
            when(lifecycleManager.adopt(eq("running-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "running-airflow", Map.of(8080, new EndpointInfo("localhost", 32768))));
            CopyArchiveToContainerCmd copy = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            if (copyFails) {
                Mockito.doThrow(new RuntimeException("docker cp failed")).when(copy).exec();
            }
            Mockito.doReturn(copy).when(docker).copyArchiveToContainerCmd("running-airflow");

            assertTrue(manager.adoptRunningEnvironment(environment));

            verify(copy, Mockito.times(links)).withRemotePath("/usr/local");
            assertEquals("running-airflow", environment.getAirflowContainerId());
        }

        @Test
        void runningContainersAnOlderFlociNamedAreTakenOver() {
            survivor(legacy(airflowName()), "legacy-airflow", true, SECRETS);
            survivor(legacy(dbName()), "legacy-db", true);
            when(lifecycleManager.adopt(eq("legacy-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "legacy-airflow", Map.of(8080, new EndpointInfo("localhost", 32769))));

            assertTrue(manager.adoptRunningEnvironment(environment));

            assertEquals("legacy-airflow", environment.getAirflowContainerId());
            assertEquals("legacy-db", environment.getDbContainerId());
            assertEquals("running-db-pw", environment.getDbPassword());
        }

        @Test
        void containersAreNotTakenOverUnlessBothRun() {
            survivor(airflowName(), "running-airflow", true, SECRETS);
            survivor(dbName(), "exited-db", false);

            assertFalse(manager.adoptRunningEnvironment(environment));

            verify(lifecycleManager, never()).adopt(anyString(), any(), any());
            assertNull(environment.getAirflowContainerId());
        }

        /** An older Floci started Airflow 3.0 with its users API taking no credentials the web proxy has. */
        @ParameterizedTest
        @CsvSource({"3.0.6, false, false", "3.0.6, true, true", "3.3.1, false, true", "2.11.2, false, true"})
        void anAirflow30ContainerIsTakenOverOnlyWhenItsUsersCanBeSet(String version, boolean takesPasswords,
                                                                    boolean takenOver) {
            environment.setAirflowVersion(version);
            List<String> env = new ArrayList<>(List.of(SECRETS));
            if (takesPasswords) {
                env.add("AIRFLOW__FAB__AUTH_BACKENDS=basic_auth");
            }
            survivor(airflowName(), "running-airflow", true, env.toArray(String[]::new));
            survivor(dbName(), "running-db", true);
            when(lifecycleManager.adopt(eq("running-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "running-airflow", Map.of(8080, new EndpointInfo("localhost", 32768))));

            assertEquals(takenOver, manager.adoptRunningEnvironment(environment));
        }

        /** An older Floci started Airflow with an auth manager that asks nobody what a user may do. */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void anIdentityCenterContainerIsTakenOverOnlyWhenItAsksWhatAUserMayDo(boolean asks) {
            environment.setAirflowVersion("3.3.1");
            environment.setIdentityCenterConfiguration(
                    new IdentityCenterConfiguration("https://example.awsapps.com/start", "d-1234567890"));
            List<String> env = new ArrayList<>(List.of(SECRETS));
            if (asks) {
                env.add("FLOCI_MWAA_CHECK_AUTHORIZATION_URL=http://floci/_floci/mwaa/check-authorization");
            }
            survivor(airflowName(), "running-airflow", true, env.toArray(String[]::new));
            survivor(dbName(), "running-db", true);
            when(lifecycleManager.adopt(eq("running-airflow"), eq(List.of(8080)), any())).thenReturn(new ContainerInfo(
                    "running-airflow", Map.of(8080, new EndpointInfo("localhost", 32768))));

            assertEquals(asks, manager.adoptRunningEnvironment(environment));
        }

        @Test
        void containersAreNotTakenOverWithoutTheSecretsTheyRunWith() {
            survivor(airflowName(), "running-airflow", true, SECRETS[0], SECRETS[2]);
            survivor(dbName(), "running-db", true);

            assertFalse(manager.adoptRunningEnvironment(environment));

            verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        }

        @Test
        void aDockerThatCannotSayFailsTheTakeoverRatherThanReadingAsNothingLeft() {
            dockerCannotSay();

            assertThrows(IllegalStateException.class, () -> manager.adoptRunningEnvironment(environment));

            verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        }

        @Test
        void theSecretsAreRecoveredFromAStoppedContainerAnOlderFlociLeft() {
            survivor(legacy(airflowName()), "stopped-airflow", false, SECRETS);

            assertTrue(manager.recoverSecrets(environment));

            assertEquals("running-db-pw", environment.getDbPassword());
            assertEquals("running-fernet-key", environment.getFernetKey());
            assertEquals("running-admin-pw", environment.getAirflowAdminPassword());
        }

        @Test
        void noSecretsAreRecoveredFromAContainerThatDoesNotNameThem() {
            survivor(airflowName(), "foreign-airflow", false, SECRETS[1]);

            assertFalse(manager.recoverSecrets(environment));
            assertNull(environment.getFernetKey());
        }

        @Test
        void noSecretsAreRecoveredWithNoContainerLeft() {
            assertFalse(manager.recoverSecrets(environment));
            assertNull(environment.getDbPassword());
        }

        @Test
        void aDockerThatCannotSayFailsTheRecovery() {
            dockerCannotSay();

            assertThrows(IllegalStateException.class, () -> manager.recoverSecrets(environment));
        }

        @Test
        void anEnvironmentWithoutSecretsGetsNoNewOnesWhileItsDatabaseVolumesAreLeft() {
            Set<String> volumes = Set.of(legacy(dbName()));
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.of(volumes));

            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> manager.giveNewSecrets(environment));

            assertTrue(refused.getMessage().contains(legacy(dbName())), refused.getMessage());
            assertNull(environment.getDbPassword());
            verify(lifecycleManager, never()).removeVolumeStrict(anyString());
        }

        @Test
        void anEnvironmentWithoutSecretsAndNothingLeftGetsNewOnes() {
            manager.giveNewSecrets(environment);

            assertTrue(MwaaEnvironmentManager.hasSecrets(environment));
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void anEnvironmentWithoutSecretsGetsNoNewOnesWhenDockerCannotListTheVolumes() {
            when(lifecycleManager.tryListVolumeNames()).thenReturn(Optional.empty());

            assertThrows(IllegalStateException.class, () -> manager.giveNewSecrets(environment));

            assertNull(environment.getDbPassword());
        }

        @Test
        void theDagFilesAreReadFromTheContainerWithoutPythonsCaches() {
            environment.setAirflowContainerId("airflow-container-id");
            ContainerExecStubs.completeEveryExec(docker, "airflow-container-id", 0, "/opt/airflow/dags/a.py\n"
                    + "/opt/airflow/dags/sub/b.py\n/opt/airflow/dags/__pycache__/a.cpython-311.pyc\n", "");

            assertEquals(List.of(new DagFile(null, "a.py"), new DagFile(null, "sub/b.py")),
                    manager.listDagFiles(environment));
        }

        @Test
        void aTeamsDagFilesAreReadAndRemovedInItsOwnFolder() {
            environment.setAirflowContainerId("airflow-container-id");
            environment.setTeams(Map.of("ml-ops", new TeamConfig("arn:aws:s3:::my-bucket", "teams/ml-ops/")));
            List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "airflow-container-id", 0,
                    "/opt/airflow/dags/a.py\n/opt/airflow/teams/ml-ops/sub/a.py\n"
                            + "/opt/airflow/teams/ml-ops/__pycache__/a.cpython-312.pyc\n", "");

            assertEquals(List.of(new DagFile(null, "a.py"), new DagFile("ml-ops", "sub/a.py")),
                    manager.listDagFiles(environment));
            manager.removeDagFile(environment, new DagFile("ml-ops", "sub/a.py"));

            assertEquals(List.of("rm", "-f", "/opt/airflow/teams/ml-ops/sub/a.py"), commands.getLast());
        }

        @Test
        void aDagListingThatFailsIsNotReadAsAnEmptyFolder() {
            environment.setAirflowContainerId("airflow-container-id");
            ContainerExecStubs.completeEveryExec(docker, "airflow-container-id", 1, "", "find: permission denied");

            assertThrows(IllegalStateException.class, () -> manager.listDagFiles(environment));
        }

        @Test
        void theDatabasePasswordIsReadFromTheUrlAirflowWasGiven() {
            assertEquals("pw-with_chars", MwaaEnvironmentManager.dbPasswordOf(
                    "postgresql+psycopg2://airflow:pw-with_chars@10.0.0.2:5432/airflow"));
            assertNull(MwaaEnvironmentManager.dbPasswordOf("sqlite:////tmp/airflow.db"));
            assertNull(MwaaEnvironmentManager.dbPasswordOf("mysql+mysqldb://someone:password@db.example:3306/airflow"));
            assertNull(MwaaEnvironmentManager.dbPasswordOf("postgresql+psycopg2://airflow:@10.0.0.2:5432/airflow"));
            assertNull(MwaaEnvironmentManager.dbPasswordOf(null));
        }

        @Test
        void nothingStartsOrIsTakenOverOnceFlociIsShuttingDown() {
            withSavedSecrets();
            manager.markShuttingDown();

            assertThrows(MwaaEnvironmentManager.ShuttingDownException.class,
                    () -> manager.startEnvironment(environment, "2.10.5", null, null, null));
            assertThrows(MwaaEnvironmentManager.ShuttingDownException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));
            assertThrows(MwaaEnvironmentManager.ShuttingDownException.class,
                    () -> manager.adoptRunningEnvironment(environment));

            assertTrue(manager.isShuttingDown());
            verify(lifecycleManager, never()).create(any());
            verify(docker, never()).inspectContainerCmd(anyString());
            assertEquals("saved-db-pw", environment.getDbPassword());
        }

        @Test
        void aDatabaseContainerThatDoesNotStartIsRecordedForItsCleanup() {
            withSavedSecrets();
            when(lifecycleManager.create(any())).thenReturn("db-container-id");
            when(lifecycleManager.startCreated(eq("db-container-id"), any()))
                    .thenThrow(new IllegalStateException("port taken"));

            assertThrows(IllegalStateException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            assertEquals("db-container-id", environment.getDbContainerId());
        }

        @Test
        void aShutdownDuringTheAirflowStartRemovesBothContainers() {
            withSavedSecrets();
            ContainerExecStubs.completeEveryExec(docker, "db-container-id", 0, "", "");
            InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
            InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
            NetworkSettings settings = Mockito.mock(NetworkSettings.class);
            ContainerNetwork network = Mockito.mock(ContainerNetwork.class);
            Mockito.doReturn(inspect).when(docker).inspectContainerCmd("db-container-id");
            when(inspect.exec()).thenReturn(response);
            when(response.getNetworkSettings()).thenReturn(settings);
            when(settings.getNetworks()).thenReturn(Map.of("bridge", network));
            when(network.getIpAddress()).thenReturn("172.18.0.9");
            when(lifecycleManager.create(any())).thenReturn("db-container-id", "airflow-container-id");
            when(lifecycleManager.startCreated(eq("db-container-id"), any()))
                    .thenReturn(new ContainerInfo("db-container-id", Map.of()));
            when(lifecycleManager.startCreated(eq("airflow-container-id"), any())).thenAnswer(invocation -> {
                manager.markShuttingDown();
                return new ContainerInfo("airflow-container-id", Map.of(8080, new EndpointInfo("172.18.0.5", 8080)));
            });

            assertThrows(MwaaEnvironmentManager.ShuttingDownException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(lifecycleManager).stopAndRemove("airflow-container-id", logReader);
            verify(lifecycleManager).stopAndRemove("db-container-id", null);
        }

        @Test
        void aStartOvertakenByTheShutdownRemovesWhatItStarted() {
            withSavedSecrets();
            when(lifecycleManager.create(any())).thenReturn("db-container-id");
            when(lifecycleManager.startCreated(eq("db-container-id"), any())).thenAnswer(invocation -> {
                manager.markShuttingDown();
                return new ContainerInfo("db-container-id", Map.of());
            });

            assertThrows(MwaaEnvironmentManager.ShuttingDownException.class,
                    () -> manager.restartEnvironment(environment, "2.10.5", null, null, null));

            verify(lifecycleManager).stopAndRemove("db-container-id", null);
            verify(lifecycleManager, times(1)).create(any());
        }
    }
}
