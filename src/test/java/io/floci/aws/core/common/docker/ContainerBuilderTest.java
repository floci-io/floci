package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.VersionCmd;
import com.github.dockerjava.api.model.DeviceRequest;
import com.github.dockerjava.api.model.Version;
import com.github.dockerjava.api.model.VersionComponent;
import com.github.dockerjava.api.model.VersionPlatform;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.DockerDaemonVersionFixtures.stubDaemonVersion;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ContainerBuilderTest {

    @Test
    void withoutEnvRemovesEveryEntryOfThatVariableAndNoOther() {
        ContainerSpec spec = new TestFixture().builder.newContainer("alpine")
                .withEnv("POD", "1")
                .withEnv("POD_CIDR", "10.0.0.0/16")
                .withEnv("POD", "2")
                .withoutEnv("POD")
                .build();

        assertEquals(List.of("POD_CIDR=10.0.0.0/16"), spec.env());
    }

    @Test
    void withHostDockerInternalOnLinux_omitsAutomaticAliasForPodmanDaemon() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(fixture.dockerClient, "linux/amd64/fedora-42",
                List.of(new VersionComponent().withName("Podman Engine")));

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec explicitSpec = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .withExtraHost("host.docker.internal", "192.0.2.10")
                .build();

        assertEquals(List.of(), spec.extraHosts());
        assertEquals(List.of("host.docker.internal:192.0.2.10"), explicitSpec.extraHosts());
        verify(fixture.dockerClient, times(1)).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_explicitAliasSkipsPodmanProbe() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(fixture.dockerClient, "Podman Engine", List.of());

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withExtraHost("host.docker.internal", "192.0.2.10")
                .withHostDockerInternalOnLinux()
                .build();

        assertEquals(List.of("host.docker.internal:192.0.2.10"), spec.extraHosts());
        verify(fixture.dockerClient, never()).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_emptyExplicitAliasDoesNotSuppressGateway() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(fixture.dockerClient, "Docker Engine - Community", List.of());

        ContainerSpec before = fixture.builder.newContainer("alpine")
                .withExtraHost("host.docker.internal", "")
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec after = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .withExtraHost("host.docker.internal", "")
                .build();

        assertFalse(ContainerBuilder.isHostDockerInternalEntry("host.docker.internal:"));
        assertTrue(ContainerBuilder.isHostDockerInternalEntry("HOST.DOCKER.INTERNAL:192.0.2.10"));
        assertTrue(before.extraHosts().contains("host.docker.internal:host-gateway"));
        assertTrue(after.extraHosts().contains("host.docker.internal:host-gateway"));
        verify(fixture.dockerClient, times(1)).versionCmd();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Docker Engine - Community", "Moby Engine"})
    void withHostDockerInternalOnLinux_addsAliasOnceForDockerDaemon(String engineName) {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(fixture.dockerClient, engineName, List.of());

        ContainerSpec first = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec second = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();

        assertEquals(List.of("host.docker.internal:host-gateway"), first.extraHosts());
        assertEquals(first.extraHosts(), second.extraHosts());
        verify(fixture.dockerClient, times(1)).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_skipsNonLinuxHostWithoutProbingDaemon() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();

        assertEquals(List.of(), spec.extraHosts());
        verify(fixture.dockerClient, never()).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_prefersExplicitAliasInEitherOrder() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(fixture.dockerClient, "Docker Engine - Community", List.of());

        ContainerSpec before = fixture.builder.newContainer("alpine")
                .withExtraHost("HOST.DOCKER.INTERNAL", "192.0.2.10")
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec after = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .withExtraHost("host.docker.internal", "192.0.2.11")
                .build();

        assertEquals(List.of("HOST.DOCKER.INTERNAL:192.0.2.10"), before.extraHosts());
        assertEquals(List.of("host.docker.internal:192.0.2.11"), after.extraHosts());
        verify(fixture.dockerClient, times(1)).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_keepsAliasForUnknownDaemonAndCachesResult() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(fixture.dockerClient, "unidentified engine", List.of());

        ContainerSpec first = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec second = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();

        assertEquals(List.of("host.docker.internal:host-gateway"), first.extraHosts());
        assertEquals(first.extraHosts(), second.extraHosts());
        verify(fixture.dockerClient, times(1)).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_retriesFailedProbeOnNextSpec() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        VersionCmd versionCmd = mock(VersionCmd.class);
        Version podmanVersion = mock(Version.class);
        when(fixture.dockerClient.versionCmd()).thenReturn(versionCmd);
        when(versionCmd.exec()).thenThrow(new IllegalStateException("/version unavailable"))
                .thenReturn(podmanVersion);
        when(podmanVersion.getPlatform()).thenReturn(new VersionPlatform().withName("Podman Engine"));

        ContainerSpec first = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec second = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();

        assertEquals(List.of("host.docker.internal:host-gateway"), first.extraHosts());
        assertEquals(List.of(), second.extraHosts());
        verify(fixture.dockerClient, times(2)).versionCmd();
    }

    @Test
    void withHostDockerInternalOnLinux_keepsAliasForMissingDaemonMetadata() {
        TestFixture fixture = new TestFixture();
        when(fixture.dockerHostResolver.isLinuxHost()).thenReturn(true);
        VersionCmd versionCmd = mock(VersionCmd.class);
        when(fixture.dockerClient.versionCmd()).thenReturn(versionCmd);
        when(versionCmd.exec()).thenReturn(new Version());

        ContainerSpec first = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();
        ContainerSpec second = fixture.builder.newContainer("alpine")
                .withHostDockerInternalOnLinux()
                .build();

        assertEquals(List.of("host.docker.internal:host-gateway"), first.extraHosts());
        assertEquals(first.extraHosts(), second.extraHosts());
        verify(fixture.dockerClient, times(1)).versionCmd();
    }

    @Test
    void withDockerNetwork_usesExplicitServiceNetworkFirst() {
        TestFixture fixture = new TestFixture();
        when(fixture.currentContainerNetworkResolver.resolveNetworkName()).thenReturn(Optional.of("compose_default"));

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withDockerNetwork(Optional.of("lambda_network"))
                .build();

        assertEquals("lambda_network", spec.networkMode());
    }

    @Test
    void withDockerNetwork_usesGlobalNetworkBeforeDetectedCurrentNetwork() {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.network()).thenReturn(Optional.of("global_network"));
        when(fixture.currentContainerNetworkResolver.resolveNetworkName()).thenReturn(Optional.of("compose_default"));

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withDockerNetwork(Optional.empty())
                .build();

        assertEquals("global_network", spec.networkMode());
    }

    @Test
    void withDockerNetwork_inheritsCurrentContainerNetworkWhenNoConfigIsSet() {
        TestFixture fixture = new TestFixture();
        when(fixture.currentContainerNetworkResolver.resolveNetworkName()).thenReturn(Optional.of("avoxx-network"));

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withDockerNetwork(Optional.empty())
                .build();

        assertEquals("avoxx-network", spec.networkMode());
    }

    @Test
    void withEmbeddedDns_appendsFallbackResolversAfterFlociIp() {
        TestFixture fixture = new TestFixture();
        when(fixture.embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withEmbeddedDns()
                .build();

        assertEquals(List.of("172.18.0.4", "8.8.8.8", "8.8.4.4"), spec.dnsServers());
    }

    @Test
    void withEmbeddedDns_omitsFallbackResolversWhenDisabled() {
        TestFixture fixture = new TestFixture();
        when(fixture.embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));
        when(fixture.dns.containerFallbackEnabled()).thenReturn(false);

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withEmbeddedDns()
                .build();

        assertEquals(List.of("172.18.0.4"), spec.dnsServers());
    }

    @Test
    void withEmbeddedDns_noOpWhenEmbeddedDnsNotRunning() {
        TestFixture fixture = new TestFixture();
        // getServerIp() empty (default) — no Floci IP, so no fallbacks are injected either.

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withEmbeddedDns()
                .build();

        assertEquals(List.of(), spec.dnsServers());
    }

    @Test
    void embeddedDnsServerIpReachableOnIsTheResolverWithEmbeddedDnsHandsFirst() {
        TestFixture fixture = new TestFixture();
        assertEquals(Optional.empty(), fixture.builder.embeddedDnsServerIpReachableOn(Optional.empty()));

        when(fixture.embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.17.0.1"));
        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withEmbeddedDns()
                .build();

        // Floci running natively listens on the Docker bridge, which every network routes to.
        assertEquals(Optional.of(spec.dnsServers().getFirst()),
                fixture.builder.embeddedDnsServerIpReachableOn(Optional.of("app-network")));
    }

    @Test
    void embeddedDnsServerIpReachableOnNeedsFlocisOwnNetworkWhenFlociRunsInAContainer() {
        TestFixture fixture = new TestFixture();
        when(fixture.embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));
        when(fixture.currentContainerNetworkResolver.resolveNetworkName()).thenReturn(Optional.of("floci-net"));

        assertEquals(Optional.of("172.18.0.4"), fixture.builder.embeddedDnsServerIpReachableOn(Optional.empty()));
        assertEquals(Optional.of("172.18.0.4"),
                fixture.builder.embeddedDnsServerIpReachableOn(Optional.of("floci-net")));
        assertEquals(Optional.empty(), fixture.builder.embeddedDnsServerIpReachableOn(Optional.of("app-network")));
    }

    @Test
    void withEmbeddedDns_preservesExplicitResolversWithoutAddingFallbacks() {
        TestFixture fixture = new TestFixture();
        when(fixture.embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withDnsServer("172.18.0.8")
                .withDnsServer("172.18.0.9")
                .withEmbeddedDns()
                .build();

        assertEquals(List.of("172.18.0.8", "172.18.0.9"), spec.dnsServers());
    }

    @Test
    void withCgroupnsModeRecordsDockerNamespaceMode() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withCgroupnsMode("host")
                .build();

        assertEquals("host", spec.cgroupnsMode());
    }

    @Test
    void withJavaTrustStoreRecordsThatTheContainersJvmsTrustFlocisCa() {
        TestFixture fixture = new TestFixture();

        assertTrue(fixture.builder.newContainer("alpine").withJavaTrustStore().build().javaTrustStore());
        assertFalse(fixture.builder.newContainer("alpine").build().javaTrustStore());
    }

    @Test
    void withUserAndGroupAddRoundTripIntoSpec() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withUser("1001:1001")
                .withGroupAdd("1001")
                .withGroupAdd("2000")
                .withGroupAdd("   ")   // blank ignored
                .build();

        assertEquals("1001:1001", spec.user());
        assertEquals(List.of("1001", "2000"), spec.groupAdd());
    }

    @Test
    void userAndGroupAddDefaultToUnset() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine").build();

        assertNull(spec.user());
        assertEquals(List.of(), spec.groupAdd());
    }

    @Test
    void withLinkLocalIpRoundTripsIntoSpecIgnoringBlanksAndDuplicates() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withDockerNetwork(Optional.of("test-network"))
                .withLinkLocalIp("169.254.170.3")
                .withLinkLocalIp(" 169.254.170.3 ")
                .withLinkLocalIp("   ")
                .build();

        assertEquals(List.of("169.254.170.3"), spec.linkLocalIps());
    }

    @Test
    void linkLocalIpWithoutUserDefinedNetworkIsRejected() {
        TestFixture fixture = new TestFixture();

        assertThrows(IllegalArgumentException.class,
                () -> fixture.builder.newContainer("alpine").withLinkLocalIp("169.254.170.3").build());
        for (String network : List.of("bridge", "host", "none", "container:router")) {
            assertThrows(IllegalArgumentException.class,
                    () -> fixture.builder.newContainer("alpine")
                            .withDockerNetwork(Optional.of(network))
                            .withLinkLocalIp("169.254.170.3")
                            .build(),
                    network);
        }
    }

    @Test
    void nonLinkLocalAddressIsRejected() {
        TestFixture fixture = new TestFixture();

        for (String ip : List.of("10.0.0.5", "169.254.300.1", "169.254.1", "not-an-ip")) {
            assertThrows(IllegalArgumentException.class,
                    () -> fixture.builder.newContainer("alpine")
                            .withDockerNetwork(Optional.of("test-network"))
                            .withLinkLocalIp(ip)
                            .build(),
                    ip);
        }
    }

    @Test
    void linkLocalIpsDefaultToNone() {
        TestFixture fixture = new TestFixture();

        assertEquals(List.of(), fixture.builder.newContainer("alpine").build().linkLocalIps());
    }

    @Test
    void withGpuCountRequestsThatManyGpus() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withGpuCount(2)
                .build();

        assertEquals(1, spec.deviceRequests().size());
        DeviceRequest request = spec.deviceRequests().get(0);
        assertEquals(2, request.getCount());
        assertEquals(List.of(List.of("gpu")), request.getCapabilities());
        // Docker rejects a request carrying both a count and explicit ids.
        assertNull(request.getDeviceIds());
        assertNull(request.getDriver());
    }

    @Test
    void withAllGpusRequestsEveryDevice() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withAllGpus()
                .build();

        assertEquals(-1, spec.deviceRequests().get(0).getCount());
        assertEquals(List.of(List.of("gpu")), spec.deviceRequests().get(0).getCapabilities());
    }

    @Test
    void withGpuDeviceIdsPinsSpecificDevicesAndLeavesCountUnset() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withGpuDeviceIds(List.of("0", "GPU-1fc572c4-6cd7-0e21-dceb-fa71af82eed5"))
                .build();

        DeviceRequest request = spec.deviceRequests().get(0);
        assertEquals(List.of("0", "GPU-1fc572c4-6cd7-0e21-dceb-fa71af82eed5"), request.getDeviceIds());
        assertEquals(List.of(List.of("gpu")), request.getCapabilities());
        assertNull(request.getCount());
    }

    @Test
    void withCdiDevicesSelectsDevicesByCdiName() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine")
                .withCdiDevices(List.of("nvidia.com/gpu=GPU-1fc572c4-6cd7-0e21-dceb-fa71af82eed5"))
                .build();

        DeviceRequest request = spec.deviceRequests().get(0);
        assertEquals("cdi", request.getDriver());
        assertEquals(List.of("nvidia.com/gpu=GPU-1fc572c4-6cd7-0e21-dceb-fa71af82eed5"), request.getDeviceIds());
        // The CDI name already names the device, so no capability is negotiated.
        assertNull(request.getCapabilities());
        assertNull(request.getCount());
    }

    @Test
    void containersRequestNoDevicesByDefault() {
        TestFixture fixture = new TestFixture();

        ContainerSpec spec = fixture.builder.newContainer("alpine").build();

        assertEquals(List.of(), spec.deviceRequests());
        assertFalse(spec.hasDeviceRequests());
    }

    @Test
    void gpuCountMustBePositive() {
        TestFixture fixture = new TestFixture();
        ContainerBuilder.Builder builder = fixture.builder.newContainer("alpine");

        assertThrows(IllegalArgumentException.class, () -> builder.withGpuCount(0));
        assertThrows(IllegalArgumentException.class, () -> builder.withGpuCount(-1));
    }

    @Test
    void deviceIdsMustBePresentAndNonBlank() {
        TestFixture fixture = new TestFixture();
        ContainerBuilder.Builder builder = fixture.builder.newContainer("alpine");

        assertThrows(IllegalArgumentException.class, () -> builder.withGpuDeviceIds(List.of()));
        assertThrows(IllegalArgumentException.class, () -> builder.withGpuDeviceIds(List.of("  ")));
    }

    @Test
    void cdiDeviceNameMustBeFullyQualified() {
        TestFixture fixture = new TestFixture();
        ContainerBuilder.Builder builder = fixture.builder.newContainer("alpine");

        // A device path is the mistake this guards: the daemon would otherwise fail the
        // start with an unresolvable-device error that does not name the real problem.
        assertThrows(IllegalArgumentException.class, () -> builder.withCdiDevices(List.of("/dev/nvidia0")));
        assertThrows(IllegalArgumentException.class, () -> builder.withCdiDevices(List.of("nvidia.com/gpu")));
    }

    @Test
    void countAndExplicitDevicesAreMutuallyExclusive() {
        TestFixture fixture = new TestFixture();

        assertThrows(IllegalStateException.class,
                () -> fixture.builder.newContainer("alpine").withGpuCount(1).withAllGpus());
        assertThrows(IllegalStateException.class,
                () -> fixture.builder.newContainer("alpine").withGpuCount(1).withGpuDeviceIds(List.of("0")));
        assertThrows(IllegalStateException.class,
                () -> fixture.builder.newContainer("alpine")
                        .withCdiDevices(List.of("nvidia.com/gpu=all"))
                        .withGpuCount(1));
    }

    @Test
    void imageRegistryBasePrefixesEveryContainerImage() {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.imageRegistryBase()).thenReturn(Optional.of("ghcr.io/floci-io/mirror/"));

        assertEquals(
                "ghcr.io/floci-io/mirror/postgres:16-alpine",
                fixture.builder.newContainer("postgres:16-alpine").build().image());
        assertEquals(
                "ghcr.io/floci-io/mirror/public.ecr.aws/docker/library/ubuntu:24.04",
                fixture.builder.newContainer("public.ecr.aws/docker/library/ubuntu:24.04").build().image());
    }

    @Test
    void imageRegistryBaseDoesNotDoublePrefixImagesAlreadyUnderBase() {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.imageRegistryBase()).thenReturn(Optional.of("ghcr.io/floci-io/mirror"));

        ContainerSpec spec = fixture.builder
                .newContainer("ghcr.io/floci-io/mirror/floci/ami-ubuntu:24.04-arm64")
                .build();

        assertEquals("ghcr.io/floci-io/mirror/floci/ami-ubuntu:24.04-arm64", spec.image());
    }

    @Test
    void imageRegistryBaseLeavesAnImageIdAlone() {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.imageRegistryBase()).thenReturn(Optional.of("ghcr.io/floci-io/mirror"));
        String imageId = "sha256:" + "a".repeat(64);

        assertEquals(imageId, fixture.builder.newContainer(imageId).build().image());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "localhost:4566/000000000000/us-east-1/spark/custom:7.5.0",
            "000000000000.dkr.ecr.us-east-1.localhost:4566/spark/custom:7.5.0",
            "000000000000.dkr.ecr.us-east-1.localhost.floci.io:4566/spark/custom:7.5.0",
            "localhost.floci.io:4566/000000000000/us-east-1/spark/custom:7.5.0"})
    void imageRegistryBaseLeavesAnImageInFlocisOwnEcrAlone(String image) {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.imageRegistryBase()).thenReturn(Optional.of("ghcr.io/floci-io/mirror"));

        assertEquals(image, fixture.builder.resolveImage(image));
        assertEquals(image, fixture.builder.newContainer(image).build().image());
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost/team/app:1", "LOCALHOST:5000/team/app:1", "registry.LOCALHOST:5000/team/app:1",
            "127.0.0.1:5000/team/app:1",
            "127.1.2.3:5000/team/app:1", "[::1]:5000/team/app:1", "[0:0:0:0:0:0:0:1]:5000/team/app:1"})
    void imageRegistryBaseLeavesAnImageInAnotherLoopbackRegistryAlone(String image) {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.imageRegistryBase()).thenReturn(Optional.of("ghcr.io/floci-io/mirror"));

        assertEquals(image, fixture.builder.newContainer(image).build().image());
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost:16", "team/localhost:16", "localhost.example.com/team/app:1",
            "mylocalhost.example.com/team/app:1", "127.0.0.1.nip.io/team/app:1"})
    void imageRegistryBasePrefixesAnImageOnlyNamedLikeALoopbackOne(String image) {
        TestFixture fixture = new TestFixture();
        when(fixture.docker.imageRegistryBase()).thenReturn(Optional.of("ghcr.io/floci-io/mirror"));

        assertEquals("ghcr.io/floci-io/mirror/" + image, fixture.builder.newContainer(image).build().image());
    }

    private static class TestFixture {
        final EmulatorConfig config = mock(EmulatorConfig.class);
        final EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        final EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        final EmulatorConfig.DnsConfig dns = mock(EmulatorConfig.DnsConfig.class);
        final DockerClient dockerClient = mock(DockerClient.class);
        final DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        final EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        final CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        final ContainerBuilder builder =
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer,
                        currentContainerNetworkResolver, new ContainerEngineDetector(dockerClient));

        TestFixture() {
            when(config.services()).thenReturn(services);
            when(docker.network()).thenReturn(Optional.empty());
            when(config.docker()).thenReturn(docker);
            when(docker.logMaxSize()).thenReturn("10m");
            when(docker.logMaxFile()).thenReturn("3");
            when(docker.imageRegistryBase()).thenReturn(Optional.empty());
            when(config.dns()).thenReturn(dns);
            when(dns.containerFallbackEnabled()).thenReturn(true);
            when(dns.containerFallbackServers()).thenReturn(List.of("8.8.8.8", "8.8.4.4"));
            when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        }
    }
}
