package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins the CPU mapping a container spec carries into Docker's HostConfig: ECS CPU units
 * become a nanoCPU quota, a container-level cpu stays a relative weight, and a quota larger
 * than the host is held to what the daemon will accept rather than failing the launch.
 */
class ContainerLifecycleManagerCpuLimitTest {

    private static final int EIGHT_CPU_HOST = 8;

    @Test
    void cpuUnitsBecomeANanoCpuQuota() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                builder -> builder.withCpuUnits(512));

        assertEquals(500_000_000L, hostConfig.getNanoCPUs());
    }

    @Test
    void zeroCpuUnitsLeaveTheQuotaOff() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                builder -> builder.withCpuUnits(0));

        assertNull(hostConfig.getNanoCPUs());
    }

    @Test
    void negativeCpuUnitsLeaveTheQuotaOff() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                builder -> builder.withCpuUnits(-512));

        assertNull(hostConfig.getNanoCPUs());
    }

    @Test
    void cpuSharesPassThroughAsARelativeWeight() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                builder -> builder.withCpuShares(256));

        assertEquals(256, hostConfig.getCpuShares());
        assertNull(hostConfig.getNanoCPUs());
    }

    @Test
    void readonlyRootfsReachesHostConfig() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                ContainerBuilder.Builder::withReadonlyRootfs);

        assertTrue(hostConfig.getReadonlyRootfs());
    }

    @Test
    void initReachesHostConfig() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST, ContainerBuilder.Builder::withInit);

        assertTrue(hostConfig.getInit());
    }

    @Test
    void containerThatAskedForNoCpuLimitGetsNone() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST, UnaryOperator.identity());

        assertNull(hostConfig.getNanoCPUs());
        assertNull(hostConfig.getCpuShares());
        assertNull(hostConfig.getReadonlyRootfs());
        assertNull(hostConfig.getInit());
    }

    /**
     * A 16 vCPU Fargate task is a legal ECS size but Docker refuses a quota above the host's
     * CPU count, so asking for it verbatim would fail the launch on any smaller machine.
     */
    @Test
    void quotaAboveTheHostCpuCountIsClampedToTheDaemonsCpus() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                builder -> builder.withCpuUnits(16 * 1024));

        assertEquals(8_000_000_000L, hostConfig.getNanoCPUs());
    }

    @Test
    void quotaAtTheHostCpuCountIsNotClamped() {
        HostConfig hostConfig = createHostConfig(EIGHT_CPU_HOST,
                builder -> builder.withCpuUnits(8 * 1024));

        assertEquals(8_000_000_000L, hostConfig.getNanoCPUs());
    }

    /** A daemon that does not report a CPU count is no reason to rewrite the caller's quota. */
    @Test
    void quotaIsLeftAloneWhenTheDaemonReportsNoCpuCount() {
        HostConfig hostConfig = createHostConfig(null,
                builder -> builder.withCpuUnits(16 * 1024));

        assertEquals(16_000_000_000L, hostConfig.getNanoCPUs());
    }

    @Test
    void retriesFailedCpuDiscoveryAndClampsTheNextContainer() {
        DockerClient dockerClient = mock(DockerClient.class);
        InfoCmd infoCmd = mock(InfoCmd.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenThrow(new IllegalStateException("Docker temporarily unavailable"))
                .thenReturn(new Info().withNCPU(2).withCpuCfsQuota(true));

        HostConfig recoveredConfig = createHostConfigs(dockerClient,
                builder -> builder.withNanoCpus(5_788_581_119L), 2).get(1);

        assertEquals(2_000_000_000L, recoveredConfig.getNanoCPUs());
        verify(infoCmd, times(2)).exec();
    }

    @Test
    void optionalQuotaChecksExplicitDaemonCapability() {
        DockerClient dockerClient = mock(DockerClient.class);
        InfoCmd infoCmd = mock(InfoCmd.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenThrow(new IllegalStateException("Docker temporarily unavailable"))
                .thenReturn(new Info().withCpuCfsQuota(false));
        ContainerLifecycleManager manager = new ContainerLifecycleManager(dockerClient, dockerClient,
                mock(ImageCacheService.class), mock(ContainerDetector.class), mock(EmulatorConfig.class));

        assertTrue(manager.cpuQuotaUnavailable());
        assertTrue(manager.cpuQuotaUnavailable());
        assertTrue(manager.cpuQuotaUnavailable());
        verify(infoCmd, times(2)).exec();
    }

    @Test
    void optionalQuotaAllowsADaemonThatOmitsTheCapabilityFlag() {
        DockerClient dockerClient = mock(DockerClient.class);
        stubDaemonCpuCount(dockerClient, EIGHT_CPU_HOST);
        ContainerLifecycleManager manager = new ContainerLifecycleManager(dockerClient, dockerClient,
                mock(ImageCacheService.class), mock(ContainerDetector.class), mock(EmulatorConfig.class));

        assertFalse(manager.cpuQuotaUnavailable());
    }

    @Test
    void aDnsNameIsTheContainersHostNameAndItsAliasOnItsNetwork() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        ContainerSpec spec = new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class))
                .newContainer("app:latest").withDnsName("ip-10-1-0-1.ec2.internal").build();
        DockerClient dockerClient = mock(DockerClient.class);
        stubDaemonCpuCount(dockerClient, EIGHT_CPU_HOST);
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("app:latest")).thenReturn(createCmd);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("app-id");
        when(createCmd.exec()).thenReturn(response);
        ImageCacheService imageCacheService = mock(ImageCacheService.class);
        when(imageCacheService.ensureImageExists(any())).thenAnswer(invocation -> invocation.getArgument(0));

        new ContainerLifecycleManager(dockerClient, dockerClient, imageCacheService, mock(ContainerDetector.class), config)
                .create(spec);

        verify(createCmd).withHostName("ip-10-1-0-1.ec2.internal");
        verify(createCmd).withAliases("ip-10-1-0-1.ec2.internal");
    }

    private static HostConfig createHostConfig(Integer hostCpus,
                                               UnaryOperator<ContainerBuilder.Builder> customizer) {
        DockerClient dockerClient = mock(DockerClient.class);
        stubDaemonCpuCount(dockerClient, hostCpus);
        return createHostConfigs(dockerClient, customizer, 1).getFirst();
    }

    private static List<HostConfig> createHostConfigs(DockerClient dockerClient,
            UnaryOperator<ContainerBuilder.Builder> customizer, int launches) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        ContainerBuilder builder = new ContainerBuilder(
                config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        ContainerSpec spec = customizer.apply(builder.newContainer("app:latest")).build();

        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("app:latest")).thenReturn(createCmd);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("app-id");
        when(createCmd.exec()).thenReturn(response);
        ImageCacheService imageCacheService = mock(ImageCacheService.class);
        when(imageCacheService.ensureImageExists(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ContainerLifecycleManager manager = new ContainerLifecycleManager(
                dockerClient, dockerClient, imageCacheService, mock(ContainerDetector.class), config);

        for (int i = 0; i < launches; i++) {
            manager.create(spec);
        }

        ArgumentCaptor<HostConfig> hostConfig = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd, times(launches)).withHostConfig(hostConfig.capture());
        return hostConfig.getAllValues();
    }

    private static void stubDaemonCpuCount(DockerClient dockerClient, Integer hostCpus) {
        InfoCmd infoCmd = mock(InfoCmd.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenReturn(new Info().withNCPU(hostCpus));
    }
}
