package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CurrentContainerNetworkResolverTest {

    @Test
    void resolveNetworkName_prefersUserDefinedNetwork() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Map<String, ContainerNetwork> networks = networks(
                "bridge", "172.17.0.2",
                "avoxx-network", "172.24.0.2");
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertEquals(Optional.of("avoxx-network"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.24.0.2"), resolver.resolveContainerIp());
    }

    @Test
    void resolveContainerIpOn_givesFlocisAddressOnThatNetworkOnly() {
        Map<String, ContainerNetwork> networks = networks(
                "floci_default", "172.19.0.2",
                "rds-net", "172.30.0.5");
        CurrentContainerNetworkResolver resolver = resolverOn(networks);

        assertEquals(Optional.of("172.30.0.5"), resolver.resolveContainerIpOn("rds-net"));
        assertEquals(Optional.empty(), resolver.resolveContainerIpOn("other-net"));
        assertEquals(Optional.empty(), resolver.resolveContainerIpOn(null));

        // Floci joins networks as it runs, so the next call sees one it joined.
        networks.put("other-net", network("172.31.0.7"));
        assertEquals(Optional.of("172.31.0.7"), resolver.resolveContainerIpOn("other-net"));
    }

    @Test
    void resolveContainerAddresses_givesFlocisAddressOnEveryNetworkItIsOn() {
        Map<String, ContainerNetwork> networks = networks(
                "floci_default", "172.19.0.2",
                "rds-net", "172.30.0.5");
        networks.put("host", network(""));
        CurrentContainerNetworkResolver resolver = resolverOn(networks);

        assertEquals(Map.of("floci_default", "172.19.0.2", "rds-net", "172.30.0.5"),
                resolver.resolveContainerAddresses());

        networks.remove("rds-net");
        networks.put("floci-vpc-1", network("10.200.0.2"));
        assertEquals(Map.of("floci_default", "172.19.0.2", "floci-vpc-1", "10.200.0.2"),
                resolver.resolveContainerAddresses());
    }

    @Test
    void resolveContainerAddresses_failsWhenDockerCannotInspectFlocisContainer() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        RuntimeException unreachable = new RuntimeException("Docker is unreachable");
        when(inspectCmd.exec()).thenThrow(unreachable);
        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        IllegalStateException failed =
                assertThrows(IllegalStateException.class, resolver::resolveContainerAddresses);
        assertSame(unreachable, failed.getCause());
    }

    @Test
    void membershipChanged_runsEachListenerUntilItIsRemoved() {
        CurrentContainerNetworkResolver resolver =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        AtomicInteger calls = new AtomicInteger();
        Runnable failing = () -> {
            throw new IllegalStateException("listener failed");
        };
        Runnable counting = calls::incrementAndGet;
        resolver.onMembershipChange(failing);
        resolver.onMembershipChange(counting);

        resolver.membershipChanged();
        resolver.removeMembershipListener(counting);
        resolver.membershipChanged();

        assertEquals(1, calls.get(), "a failing listener does not keep the next from running");
    }

    @Test
    void resolveNetworkName_skipsANetworkFlociMadeWhichItIsStillOnAfterACrash() {
        // Docker lists a container's networks by name, so the cluster's comes first.
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-aws-emr-j-1-hdfs", "172.20.0.2",
                "floci_default", "172.19.0.2"), "floci-aws-emr-j-1-hdfs");

        assertEquals(Optional.of("floci_default"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.19.0.2"), resolver.resolveContainerIp());
    }

    @Test
    void resolveNetworkName_prefersTheDefaultBridgeToANetworkFlociMade() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-aws-emr-j-1-hdfs", "172.20.0.2",
                "bridge", "172.17.0.2"), "floci-aws-emr-j-1-hdfs");

        assertEquals(Optional.of("bridge"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_takesANetworkFlociMadeWhenItIsOnNoOther() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-aws-emr-j-1-hdfs", "172.20.0.2",
                "floci-aws-emr-j-2-hdfs", "172.21.0.2"), "floci-aws-emr-j-1-hdfs", "floci-aws-emr-j-2-hdfs");

        assertEquals(Optional.of("floci-aws-emr-j-1-hdfs"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_prefersTheUsersNetworkToOneDockerCannotInspect() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "first", "172.20.0.2",
                "floci_default", "172.19.0.2"), name -> {
                    if ("first".equals(name)) {
                        throw new IllegalStateException("The daemon is busy");
                    }
                    return Map.of();
                });

        assertEquals(Optional.of("floci_default"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_takesTheFirstUserDefinedNetworkWhenDockerCannotInspectAny() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "bridge", "172.17.0.2",
                "first", "172.20.0.2"), name -> {
                    throw new IllegalStateException("The daemon is busy");
                });

        assertEquals(Optional.of("first"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_skipsAVpcNetworkWithOnlyItsEarlierOwnerLabel() {
        CurrentContainerNetworkResolver resolver = resolverOn(networks(
                "floci-vpc-1", "172.20.0.2",
                "floci_default", "172.19.0.2"), name -> "floci-vpc-1".equals(name)
                        ? Map.of("floci_vpc_owner_port", "4566") : Map.of());

        assertEquals(Optional.of("floci_default"), resolver.resolveNetworkName());
    }

    @Test
    void resolveNetworkName_returnsEmptyOutsideContainer() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolveNetworkName().isEmpty());
    }

    @Test
    void resolveContainerIdReturnsCurrentContainerWhenRunningInDocker() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertEquals(Optional.of("floci-container"), resolver.resolveContainerId());
    }

    @Test
    void resolveContainerIdReturnsEmptyOutsideDocker() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(false);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolveContainerId().isEmpty());
    }

    @Test
    void resolvePublishedPort_skipsUnboundEntryAndCachesResult() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Ports ports = new Ports();
        ports.getBindings().put(ExposedPort.tcp(7000), new Ports.Binding[] {
                null,
                Ports.Binding.bindPort(49173)
        });
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getPorts()).thenReturn(ports);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertEquals(OptionalInt.of(49173), resolver.resolvePublishedPort(7000));

        ports.getBindings().put(ExposedPort.tcp(7000), new Ports.Binding[] {Ports.Binding.bindPort(49174)});
        assertEquals(OptionalInt.of(49173), resolver.resolvePublishedPort(7000));
    }

    @Test
    void resolvePublishedPort_portNotPublished_cachesTheEmptyResult() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        // EXPOSE 4566 without -p: the port is listed with no host binding.
        Ports ports = new Ports();
        ports.getBindings().put(ExposedPort.tcp(4566), null);
        InspectContainerCmd inspectCmd = inspectReturning(dockerClient, ports);

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        verify(inspectCmd, times(1)).exec();
    }

    @Test
    void resolvePublishedPort_inspectFails_cachesTheEmptyResult() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenThrow(new RuntimeException("Docker daemon unreachable"));

        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, containerDetector, "floci-container");

        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        assertTrue(resolver.resolvePublishedPort(4566).isEmpty());
        verify(inspectCmd, times(1)).exec();
    }

    private static InspectContainerCmd inspectReturning(DockerClient dockerClient, Ports ports) {
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getPorts()).thenReturn(ports);
        return inspectCmd;
    }

    // A resolver in a container on networks, of which Floci made those named.
    private static CurrentContainerNetworkResolver resolverOn(Map<String, ContainerNetwork> networks,
                                                              String... madeByFloci) {
        Set<String> made = Set.of(madeByFloci);
        return resolverOn(networks, name -> made.contains(name)
                ? Map.of(ContainerStorageHelper.OWNER_LABEL, "default/4566") : Map.of());
    }

    // A resolver in a container on networks, each of which Docker inspects with the labels given, or fails to.
    private static CurrentContainerNetworkResolver resolverOn(Map<String, ContainerNetwork> networks,
                                                              Function<String, Map<String, String>> labels) {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);
        when(dockerClient.inspectNetworkCmd()).thenAnswer(invocation -> {
            InspectNetworkCmd cmd = mock(InspectNetworkCmd.class);
            when(cmd.withNetworkId(anyString())).thenAnswer(id -> {
                String name = id.getArgument(0);
                InspectNetworkCmd named = mock(InspectNetworkCmd.class);
                when(named.exec()).thenAnswer(exec -> {
                    // Read first: one that throws inside the stubbing below would leave Mockito half way through it.
                    Map<String, String> found = labels.apply(name);
                    Network network = mock(Network.class);
                    when(network.getLabels()).thenReturn(found);
                    return network;
                });
                return named;
            });
            return cmd;
        });
        return new TestResolver(dockerClient, containerDetector, "floci-container");
    }

    private static Map<String, ContainerNetwork> networks(String firstName, String firstIp,
                                                          String secondName, String secondIp) {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put(firstName, network(firstIp));
        networks.put(secondName, network(secondIp));
        return networks;
    }

    private static ContainerNetwork network(String ip) {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(ip);
        return network;
    }

    private static class TestResolver extends CurrentContainerNetworkResolver {
        private final String containerId;

        TestResolver(DockerClient dockerClient, ContainerDetector containerDetector, String containerId) {
            super(dockerClient, containerDetector);
            this.containerId = containerId;
        }

        @Override
        String currentContainerId() {
            return containerId;
        }
    }
}
