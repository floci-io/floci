package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ResourceLock(ParallelLocks.PORTS)
class ContainerLifecycleManagerNetworkTest {

    private static final String LINK_LOCAL_IP = "169.254.170.31";

    @Mock
    DockerClient dockerClient;

    @Mock
    ImageCacheService imageCacheService;

    @Mock
    ContainerDetector containerDetector;

    @Mock
    EmulatorConfig config;

    @Mock
    EmulatorConfig.DockerConfig dockerConfig;

    @Mock
    EmulatorConfig.TlsConfig tlsConfig;

    private CreateContainerCmd createCmd;
    private DisconnectFromNetworkCmd disconnectCmd;
    private ConnectToNetworkCmd connectCmd;

    @BeforeEach
    void setUp() {
        lenient().when(config.docker()).thenReturn(dockerConfig);
        lenient().when(config.tls()).thenReturn(tlsConfig);
        lenient().when(dockerConfig.resourceNamespace()).thenReturn(Optional.empty());
        lenient().when(imageCacheService.ensureImageExists(any()))
                .thenAnswer(invocation -> invocation.getArgument(0));

        createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        disconnectCmd = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        connectCmd = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        lenient().when(createCmd.exec()).thenReturn(response);
        lenient().when(response.getId()).thenReturn("container-id");
        lenient().when(dockerClient.disconnectFromNetworkCmd()).thenReturn(disconnectCmd);
        lenient().when(dockerClient.connectToNetworkCmd()).thenReturn(connectCmd);
    }

    @Test
    void createReconnectsLinkLocalEndpointBeforeReturningContainer() throws Exception {
        manager().create(specWithLinkLocalIp(Map.of()));

        InOrder order = inOrder(createCmd, disconnectCmd, connectCmd);
        order.verify(createCmd).exec();
        order.verify(disconnectCmd).exec();
        order.verify(connectCmd).exec();
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connectCmd).withContainerNetwork(endpoint.capture());
        String serialized = JacksonConfig.jsonMapper().writeValueAsString(endpoint.getValue());
        assertTrue(serialized.contains("\"LinkLocalIPs\":[\"" + LINK_LOCAL_IP + "\"]"), serialized);
    }

    @Test
    void createKeepsTheAliasOfTheContainersDnsNameOnTheEndpointItReconnects() {
        manager().create(specWithLinkLocalIpAndDnsName("ip-10-1-0-1.ec2.internal"));

        // Docker drops the alias the container was created with as it leaves the network.
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connectCmd).withContainerNetwork(endpoint.capture());
        assertEquals(List.of("ip-10-1-0-1.ec2.internal"), endpoint.getValue().getAliases());
    }

    @Test
    void createKeepsPublishedPortsByConnectingWithoutDisconnecting() {
        manager().create(specWithLinkLocalIp(Map.of(8080, 18080)));

        verify(disconnectCmd, never()).exec();
        verify(connectCmd).exec();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createRemovesContainerWhenNetworkAttachFails(boolean ephemeral) {
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.removeContainerCmd("container-id")).thenReturn(removeCmd);
        doThrow(new IllegalStateException("network gone")).when(connectCmd).exec();

        assertThrows(IllegalStateException.class, () -> {
            if (ephemeral) {
                manager().createAndStartEphemeral(specWithLinkLocalIp(Map.of()));
            } else {
                manager().create(specWithLinkLocalIp(Map.of()));
            }
        });
        verify(removeCmd, ephemeral ? times(1) : never()).withRemoveVolumes(true);
        verify(dockerClient).removeContainerCmd("container-id");
    }

    @Test
    void createAndStartFailsAndRemovesThePublishingContainerWhenItsNetworkDoesNotExist() {
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(removeCmd);
        doThrow(new NotFoundException("network floci-nte not found")).when(connectCmd).exec();

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> manager().createAndStart(spec("floci-nte", Map.of(8080, 18080), List.of())));

        assertTrue(e.getMessage().contains("Docker network floci-nte"), e.getMessage());
        assertTrue(e.getMessage().contains("network floci-nte not found"), e.getMessage());
        verify(removeCmd).exec();
    }

    @Test
    void createAndStartKeepsThePublishingContainerWhenJoiningAnExistingNetworkFails() {
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        doThrow(new RuntimeException("endpoint already exists")).when(connectCmd).exec();
        NetworkSettings networks = mock(NetworkSettings.class);
        InspectContainerResponse inspect = inspectOf("container-id");
        when(inspect.getNetworkSettings()).thenReturn(networks);

        manager().createAndStart(spec("floci-net", Map.of(8080, 18080), List.of()));

        verify(dockerClient, never()).removeContainerCmd(any(String.class));
    }

    @Test
    void createAndStartPutsAPublishingContainerOnItsNetworkAloneOnDockerEngine() {
        daemonRuns("Ubuntu 24.04.1 LTS");
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getNetworkSettings()).thenReturn(mock(NetworkSettings.class));

        manager().createAndStart(spec("floci-net", Map.of(8080, 18080), List.of()));

        HostConfig hostConfig = createdHostConfig();
        assertEquals("floci-net", hostConfig.getNetworkMode());
        assertTrue(hostConfig.getPortBindings().getBindings().containsKey(ExposedPort.tcp(8080)));
        verify(connectCmd, never()).exec();
    }

    @Test
    void createAndStartConnectsAPublishingContainerAfterStartOnDockerDesktop() {
        daemonRuns("Docker Desktop");
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getNetworkSettings()).thenReturn(mock(NetworkSettings.class));

        manager().createAndStart(spec("floci-net", Map.of(8080, 18080), List.of()));

        assertNull(createdHostConfig().getNetworkMode());
        verify(connectCmd).withNetworkId("floci-net");
        verify(connectCmd).exec();
    }

    @Test
    void createAndStartStillConnectsAPublishingContainerWhenTheDaemonAnswersOnlyAfterCreate() {
        InfoCmd infoCmd = mock(InfoCmd.class);
        Info info = mock(Info.class);
        lenient().when(dockerClient.infoCmd()).thenReturn(infoCmd);
        lenient().when(infoCmd.exec()).thenThrow(new RuntimeException("daemon busy")).thenReturn(info);
        lenient().when(info.getOperatingSystem()).thenReturn("Ubuntu 24.04.1 LTS");
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getNetworkSettings()).thenReturn(mock(NetworkSettings.class));

        manager().createAndStart(spec("floci-net", Map.of(8080, 18080), List.of()));

        assertNull(createdHostConfig().getNetworkMode());
        verify(connectCmd).withNetworkId("floci-net");
        verify(connectCmd).exec();
    }

    @Test
    void createReconnectsAPublishingContainerWithItsLinkLocalEndpointOnDockerEngine() {
        daemonRuns("Ubuntu 24.04.1 LTS");

        manager().create(specWithLinkLocalIp(Map.of(8080, 18080)));

        assertEquals("test-network", createdHostConfig().getNetworkMode());
        InOrder order = inOrder(disconnectCmd, connectCmd);
        order.verify(disconnectCmd).exec();
        order.verify(connectCmd).exec();
    }

    @Test
    void createJoinsTheContainerToItsFurtherNetworksBeforeItStarts() {
        manager().create(specJoining("steps-network"));

        InOrder order = inOrder(createCmd, connectCmd);
        order.verify(createCmd).exec();
        order.verify(connectCmd).withContainerId("container-id");
        order.verify(connectCmd).withNetworkId("steps-network");
        order.verify(connectCmd).exec();
        verify(connectCmd, never()).withContainerNetwork(any());
        verify(disconnectCmd, never()).exec();
    }

    @Test
    void createRemovesTheContainerWhenItCannotJoinAFurtherNetwork() {
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.removeContainerCmd("container-id")).thenReturn(removeCmd);
        doThrow(new IllegalStateException("network gone")).when(connectCmd).exec();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager().create(specJoining("steps-network")));

        assertTrue(failure.getMessage().contains("steps-network"), failure.getMessage());
        verify(dockerClient).removeContainerCmd("container-id");
    }

    @Test
    void createLeavesNetworkAloneWithoutLinkLocalIps() {
        manager().create(new ContainerSpec("busybox:stable"));

        verify(disconnectCmd, never()).exec();
        verify(connectCmd, never()).exec();
    }

    /**
     * Pins the {@code !spec.hasNetworkConfiguration()} guard in {@code startCreated}: without it,
     * a container with both published ports and a link-local address would be connected twice,
     * once by {@code create}'s pre-start attach and again by {@code startCreated}'s post-start
     * reconnect for port-bound containers (raised in review on #4063).
     */
    @Test
    void createAndStartConnectsOnceForPortsPlusLinkLocalIp() {
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class, RETURNS_SELF);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        NetworkSettings networkSettings = mock(NetworkSettings.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings()).thenReturn(networkSettings);
        when(networkSettings.getPorts()).thenReturn(null);

        manager().createAndStart(specWithLinkLocalIp(Map.of(8080, 18080)));

        verify(connectCmd, times(1)).exec();
        verify(disconnectCmd, never()).exec();
    }

    /**
     * Docker only honours host, none and container:<id> on the HostConfig at creation, refuses
     * to connect a container to them afterwards, and publishes no host ports through them. A
     * port-bound spec must therefore still put the mode on the HostConfig instead of taking the
     * publish-then-connect path, which left such containers on the default bridge.
     */
    @ParameterizedTest
    @ValueSource(strings = {"host", "none", "container:sibling"})
    void createAppliesNamespaceNetworkModeInsteadOfPublishingPorts(String networkMode) {
        manager().create(spec(networkMode, Map.of(9200, 9400), List.of()));

        HostConfig hostConfig = createdHostConfig();
        assertEquals(networkMode, hostConfig.getNetworkMode());
        assertNull(hostConfig.getPortBindings());
        verify(connectCmd, never()).exec();
    }

    /**
     * Docker refuses an exposed port together with container:<id> network mode, "conflicting
     * options: port exposing and the container type network mode", which is how a sidecar built
     * with a dynamic port failed to start inside another container's namespace. No namespace
     * mode gives the container an endpoint of its own, so none of them takes an exposed port.
     */
    @ParameterizedTest
    @ValueSource(strings = {"host", "none", "container:sibling"})
    void createDeclaresNoExposedPortInANamespaceNetworkMode(String networkMode) {
        manager().create(spec(networkMode, Map.of(8180, 0), List.of(8180)));

        verify(createCmd, never()).withExposedPorts(any(ExposedPort[].class));
        assertNull(createdHostConfig().getPortBindings());
    }

    @Test
    void createAndStartStillAnswersTheEndpointOfAPortItDidNotExposeInANamespace() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getHostConfig())
                .thenReturn(HostConfig.newHostConfig().withNetworkMode("container:sibling-id"));
        InspectContainerResponse owner = inspectOf("sibling-id");
        NetworkSettings ownerNetworks = mock(NetworkSettings.class);
        when(owner.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        when(owner.getNetworkSettings()).thenReturn(ownerNetworks);
        when(ownerNetworks.getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.7")));

        ContainerInfo info = manager().createAndStart(spec("container:sibling", Map.of(8180, 0), List.of(8180)));

        verify(createCmd, never()).withExposedPorts(any(ExposedPort[].class));
        assertEquals(new EndpointInfo("172.17.0.7", 8180), info.getEndpoint(8180));
    }

    @Test
    void createPublishesNoDynamicPortOnHostNetwork() {
        manager().create(spec("host", Map.of(9200, 0), List.of()));

        assertNull(createdHostConfig().getPortBindings());
    }

    @Test
    void createAndStartReadsTheDaemonsDynamicPortBackFromInspect() {
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        Ports published = new Ports();
        published.bind(ExposedPort.tcp(5432), Ports.Binding.bindPort(55037));
        NetworkSettings networks = mock(NetworkSettings.class);
        when(networks.getPorts()).thenReturn(published);
        when(inspectOf("container-id").getNetworkSettings()).thenReturn(networks);

        ContainerInfo info = manager().createAndStart(spec(null, Map.of(5432, 0), List.of(5432)));

        assertEquals(new EndpointInfo("localhost", 55037), info.getEndpoint(5432));
    }

    // Catches: a native Floci dialing localhost for a port bound on one LAN address, where nothing answers.
    @Test
    void createAndStartDialsAPortPublishedOnOneAddressAtThatAddress() {
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        Ports published = new Ports();
        published.bind(ExposedPort.tcp(5432), Ports.Binding.bindIpAndPort("192.168.1.20", 55037));
        NetworkSettings networks = mock(NetworkSettings.class);
        when(networks.getPorts()).thenReturn(published);
        when(inspectOf("container-id").getNetworkSettings()).thenReturn(networks);

        ContainerInfo info = manager().createAndStart(spec(null, Map.of(5432, 0), List.of(5432)));

        assertEquals(new EndpointInfo("192.168.1.20", 55037), info.getEndpoint(5432));
    }

    @Test
    void createAndStartDoesNotConnectHostNetworkAfterStart() {
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));

        ContainerInfo info = manager().createAndStart(spec("host", Map.of(9200, 9400), List.of()));

        verify(connectCmd, never()).exec();
        assertTrue(info.publishedHostPort(9200).isEmpty());
    }

    @Test
    void endpointsOfHostNetworkContainersPointAtLocalhostWhenFlociRunsInDocker() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("host"));

        ContainerInfo info = manager().createAndStart(spec("host", Map.of(9200, 9400), List.of(9200)));

        assertEquals(new EndpointInfo("localhost", 9200), info.getEndpoint(9200));
    }

    @Test
    void endpointsOfNamespaceSharingContainersPointAtTheOwningContainerWhenFlociRunsInDocker() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getHostConfig())
                .thenReturn(HostConfig.newHostConfig().withNetworkMode("container:sibling-id"));
        InspectContainerResponse owner = inspectOf("sibling-id");
        NetworkSettings ownerNetworks = mock(NetworkSettings.class);
        when(owner.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        when(owner.getNetworkSettings()).thenReturn(ownerNetworks);
        when(ownerNetworks.getNetworks())
                .thenReturn(Map.of("bridge", new ContainerNetwork().withIpv4Address("172.17.0.7")));

        ContainerInfo info = manager().createAndStart(spec("container:sibling", Map.of(9200, 9400), List.of(9200)));

        assertEquals(new EndpointInfo("172.17.0.7", 9200), info.getEndpoint(9200));
    }

    @Test
    void endpointsOfContainersJoiningAHostNetworkContainerPointAtLocalhostWhenFlociRunsInDocker() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(mock(StartContainerCmd.class));
        when(inspectOf("container-id").getHostConfig())
                .thenReturn(HostConfig.newHostConfig().withNetworkMode("container:sibling-id"));
        when(inspectOf("sibling-id").getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("host"));

        ContainerInfo info = manager().createAndStart(spec("container:sibling", Map.of(9200, 9400), List.of(9200)));

        assertEquals(new EndpointInfo("localhost", 9200), info.getEndpoint(9200));
    }

    @Test
    void resolveEndpointFailsClosedWhenNativePortBindingIsMissing() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        InspectContainerResponse inspect = inspectOf("container-id");
        NetworkSettings networks = mock(NetworkSettings.class);
        when(inspect.getNetworkSettings()).thenReturn(networks);
        when(networks.getPorts()).thenReturn(new Ports());

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager().resolveEndpoint("container-id", 5432));

        assertTrue(failure.getMessage().contains("no published binding"));
    }

    @Test
    void resolveEndpointFailsClosedWhenContainerAddressIsMissing() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerResponse inspect = inspectOf("container-id");
        NetworkSettings networks = mock(NetworkSettings.class);
        when(inspect.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        when(inspect.getNetworkSettings()).thenReturn(networks);
        when(networks.getNetworks()).thenReturn(Map.of(
                "floci-net", new ContainerNetwork().withIpv4Address("")));
        when(networks.getIpAddress()).thenReturn("");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager().resolveEndpoint("container-id", 5432, "floci-net"));

        assertTrue(failure.getMessage().contains("no reachable address"));
    }

    @Test
    void resolveEndpointPrefersTheServiceNetworkOverTheDefaultBridge() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerResponse inspect = inspectOf("container-id");
        NetworkSettings networks = mock(NetworkSettings.class);
        when(inspect.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        when(inspect.getNetworkSettings()).thenReturn(networks);
        // Docker lists a container's networks by name, so the default bridge usually comes first.
        Map<String, ContainerNetwork> attached = new LinkedHashMap<>();
        attached.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.4"));
        attached.put("floci-net", new ContainerNetwork().withIpv4Address("172.20.0.4"));
        when(networks.getNetworks()).thenReturn(attached);

        assertEquals(new EndpointInfo("172.20.0.4", 9644),
                manager().resolveEndpoint("container-id", 9644, "floci-net"));
    }

    @Test
    void adoptReachesASurvivorOnSeveralNetworksThroughThePreferredOne() {
        // A container created on the default bridge and then connected to Floci's network lists
        // both; only the one Floci shares is reachable from Floci.
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerResponse.ContainerState running = runningState();
        InspectContainerResponse survivor = inspectOf("survivor-id");
        when(survivor.getState()).thenReturn(running);
        NetworkSettings networks = mock(NetworkSettings.class);
        when(survivor.getNetworkSettings()).thenReturn(networks);
        when(survivor.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        Map<String, ContainerNetwork> attached = new LinkedHashMap<>();
        attached.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.3"));
        attached.put("floci_default", new ContainerNetwork().withIpv4Address("172.18.0.3"));
        when(networks.getNetworks()).thenReturn(attached);
        when(networks.getPorts()).thenReturn(new Ports());

        ContainerInfo info = manager().adopt("survivor-id", List.of(6443), Optional.of("floci_default"));

        assertEquals(new EndpointInfo("172.18.0.3", 6443), info.getEndpoint(6443));
    }

    @Test
    void adoptWithoutAPreferredNetworkKeepsTakingTheFirstAddress() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerResponse.ContainerState running = runningState();
        InspectContainerResponse survivor = inspectOf("survivor-id");
        when(survivor.getState()).thenReturn(running);
        NetworkSettings networks = mock(NetworkSettings.class);
        when(survivor.getNetworkSettings()).thenReturn(networks);
        when(survivor.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        Map<String, ContainerNetwork> attached = new LinkedHashMap<>();
        attached.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.3"));
        attached.put("floci_default", new ContainerNetwork().withIpv4Address("172.18.0.3"));
        when(networks.getNetworks()).thenReturn(attached);
        when(networks.getPorts()).thenReturn(new Ports());

        ContainerInfo info = manager().adopt("survivor-id", List.of(6443));

        assertEquals(new EndpointInfo("172.17.0.3", 6443), info.getEndpoint(6443));
    }

    @Test
    void adoptFallsBackToTheFirstAddressWhenTheSurvivorIsNotOnThePreferredNetwork() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerResponse.ContainerState running = runningState();
        InspectContainerResponse survivor = inspectOf("survivor-id");
        when(survivor.getState()).thenReturn(running);
        NetworkSettings networks = mock(NetworkSettings.class);
        when(survivor.getNetworkSettings()).thenReturn(networks);
        when(survivor.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode("bridge"));
        Map<String, ContainerNetwork> attached = new LinkedHashMap<>();
        attached.put("bridge", new ContainerNetwork().withIpv4Address("172.17.0.3"));
        attached.put("other", new ContainerNetwork().withIpv4Address("172.19.0.3"));
        when(networks.getNetworks()).thenReturn(attached);
        when(networks.getPorts()).thenReturn(new Ports());

        ContainerInfo info = manager().adopt("survivor-id", List.of(6443), Optional.of("floci_default"));

        assertEquals(new EndpointInfo("172.17.0.3", 6443), info.getEndpoint(6443));
    }

    private static InspectContainerResponse.ContainerState runningState() {
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(state.getRunning()).thenReturn(true);
        return state;
    }

    private InspectContainerResponse inspectOf(String containerId) {
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class, RETURNS_SELF);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd(containerId)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        return inspect;
    }

    private void daemonRuns(String operatingSystem) {
        InfoCmd infoCmd = mock(InfoCmd.class);
        Info info = mock(Info.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenReturn(info);
        when(info.getOperatingSystem()).thenReturn(operatingSystem);
    }

    private HostConfig createdHostConfig() {
        ArgumentCaptor<HostConfig> hostConfig = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfig.capture());
        return hostConfig.getValue();
    }

    @Test
    void ensureNetworkMakesALabelledBridgeOnlyWhenDockerHasNoNetworkOfThatName() {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("missing"));
        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.createNetworkCmd()).thenReturn(create);

        manager().ensureNetwork("emr-j-1-hdfs", Map.of("io.floci.service", "emr"));

        verify(inspect).withNetworkId("emr-j-1-hdfs");
        verify(create).withName("emr-j-1-hdfs");
        verify(create).withDriver("bridge");
        verify(create).withLabels(argThat(labels -> "emr".equals(labels.get("io.floci.service"))
                && "true".equals(labels.get("floci"))));
        verify(create).exec();
    }

    @Test
    void ensureNetworkUsesANetworkThatExistsAsItIs() {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.exec()).thenReturn(new Network());

        manager().ensureNetwork("emr-j-1-hdfs", Map.of());

        verify(dockerClient, never()).createNetworkCmd();
    }

    @Test
    void ensureNetworkUsesTheNetworkAnotherCallerMadeBetweenItsLookAndItsCreate() {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("missing")).thenReturn(new Network());
        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.createNetworkCmd()).thenReturn(create);
        when(create.exec()).thenThrow(new ConflictException("network with name emr-j-1-hdfs already exists"));

        manager().ensureNetwork("emr-j-1-hdfs", Map.of());

        verify(create).exec();
        verify(inspect, times(2)).exec();
    }

    @Test
    void ensureNetworkThrowsAConflictWhereDockerStillHasNoNetworkOfThatName() {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("missing"));
        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.createNetworkCmd()).thenReturn(create);
        ConflictException conflict = new ConflictException("refused");
        when(create.exec()).thenThrow(conflict);

        ContainerLifecycleManager manager = manager();
        assertSame(conflict, assertThrows(ConflictException.class,
                () -> manager.ensureNetwork("emr-j-1-hdfs", Map.of())));
    }

    @Test
    void connectToNetworkJoinsACreatedContainerToTheNetwork() {
        manager().connectToNetwork("container-id", "emr-j-1-hdfs");

        verify(connectCmd).withContainerId("container-id");
        verify(connectCmd).withNetworkId("emr-j-1-hdfs");
        verify(connectCmd).exec();
    }

    @Test
    void ensureConnectedJoinsARunningContainerToTheNetworkUnderItsAliasOnlyWhenItIsNotOnIt() {
        NetworkSettings networks = mock(NetworkSettings.class);
        when(inspectOf("floci").getNetworkSettings()).thenReturn(networks);
        when(networks.getNetworks()).thenReturn(Map.of("floci_default", new ContainerNetwork()),
                Map.of("floci_default", new ContainerNetwork(), "emr-j-1-hdfs", new ContainerNetwork()));

        manager().ensureConnected("floci", "emr-j-1-hdfs", "floci");
        manager().ensureConnected("floci", "emr-j-1-hdfs", "floci");

        verify(connectCmd).withContainerId("floci");
        verify(connectCmd).withNetworkId("emr-j-1-hdfs");
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connectCmd).withContainerNetwork(endpoint.capture());
        assertEquals(List.of("floci"), endpoint.getValue().getAliases());
        // Docker refuses to join a container to a network it is on.
        verify(connectCmd, times(1)).exec();
    }

    @Test
    void disconnectFromNetworkLeavesOnlyANetworkTheContainerIsOnAndSaysWhetherItLeft() {
        NetworkSettings networks = mock(NetworkSettings.class);
        when(inspectOf("floci").getNetworkSettings()).thenReturn(networks);
        when(networks.getNetworks()).thenReturn(Map.of("emr-j-1-hdfs", new ContainerNetwork()));

        assertTrue(manager().disconnectFromNetwork("floci", "emr-j-1-hdfs"));
        assertTrue(manager().disconnectFromNetwork("floci", "emr-j-2-hdfs"));

        verify(disconnectCmd).withContainerId("floci");
        verify(disconnectCmd).withNetworkId("emr-j-1-hdfs");
        verify(disconnectCmd).withForce(true);
        verify(disconnectCmd, times(1)).exec();
        // One Docker keeps it on is not left.
        doThrow(new ConflictException("the daemon is busy")).when(disconnectCmd).exec();
        assertFalse(manager().disconnectFromNetwork("floci", "emr-j-1-hdfs"));
    }

    @Test
    void removeNetworkSaysWhetherTheNetworkIsGone() {
        when(dockerClient.removeNetworkCmd("removed")).thenReturn(mock(RemoveNetworkCmd.class));
        RemoveNetworkCmd missing = mock(RemoveNetworkCmd.class);
        when(dockerClient.removeNetworkCmd("missing")).thenReturn(missing);
        when(missing.exec()).thenThrow(new NotFoundException("missing"));
        RemoveNetworkCmd inUse = mock(RemoveNetworkCmd.class);
        when(dockerClient.removeNetworkCmd("in-use")).thenReturn(inUse);
        when(inUse.exec()).thenThrow(new ConflictException("network has active endpoints"));

        assertTrue(manager().removeNetwork("removed"));
        assertTrue(manager().removeNetwork("missing"));
        assertFalse(manager().removeNetwork("in-use"));
    }

    private ContainerLifecycleManager manager() {
        return new ContainerLifecycleManager(dockerClient, dockerClient, imageCacheService, containerDetector, config);
    }

    private static ContainerSpec spec(String networkMode, Map<Integer, Integer> portBindings,
                                      List<Integer> exposedPorts) {
        return new ContainerSpec(
                "busybox:stable", "probe", List.of(), null, null, null, portBindings, List.of(),
                exposedPorts, networkMode, List.of(), List.of(), List.of(), List.of(), Map.of(), null,
                false, null, List.of(), null, null, List.of(), List.of(), null, null, false,
                List.of(), Map.of(), false);
    }

    private static ContainerSpec specWithLinkLocalIp(Map<Integer, Integer> portBindings) {
        return new ContainerSpec(
                "busybox:stable", null, List.of(), null, null, null, portBindings, List.of(),
                List.of(), "test-network", List.of(), List.of(), List.of(), List.of(), Map.of(), null,
                false, null, List.of(), null, null, List.of(), List.of(), null, null, false,
                List.of(LINK_LOCAL_IP), Map.of(), false);
    }

    // A container on test-network at a link-local address, named dnsName there.
    private static ContainerSpec specWithLinkLocalIpAndDnsName(String dnsName) {
        return new ContainerSpec(
                "busybox:stable", null, List.of(), null, null, null, Map.of(), List.of(),
                List.of(), "test-network", List.of(), List.of(), List.of(), List.of(), Map.of(), null,
                false, null, List.of(), null, null, List.of(), List.of(), null, null, false,
                List.of(LINK_LOCAL_IP), Map.of(), false, LinuxOptions.NONE, false, dnsName, List.of());
    }

    // A container on test-network that joins network too.
    private static ContainerSpec specJoining(String network) {
        return new ContainerSpec(
                "busybox:stable", null, List.of(), null, null, null, Map.of(), List.of(),
                List.of(), "test-network", List.of(), List.of(), List.of(), List.of(), Map.of(), null,
                false, null, List.of(), null, null, List.of(), List.of(), null, null, false,
                List.of(), Map.of(), false, LinuxOptions.NONE, false, null, List.of(network));
    }
}
