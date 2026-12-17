package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CurrentContainerNetworkResolverTest {

    @Test
    void resolveContainerAddresses_givesFlocisAddressOnEveryNetworkItIsOn() {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put("floci_default", network("172.19.0.2"));
        networks.put("rds-net", network("172.30.0.5"));
        networks.put("host", network(""));
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(client.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);
        CurrentContainerNetworkResolver resolver = new TestResolver(client, detector);

        assertEquals(Map.of("floci_default", "172.19.0.2", "rds-net", "172.30.0.5"),
                resolver.resolveContainerAddresses());
        networks.remove("rds-net");
        networks.put("floci-vpc-1", network("10.200.0.2"));
        assertEquals(Map.of("floci_default", "172.19.0.2", "floci-vpc-1", "10.200.0.2"),
                resolver.resolveContainerAddresses());
    }

    @Test
    void resolveContainerAddresses_failsWhenDockerCannotInspectFlocisContainer() {
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        when(client.inspectContainerCmd("floci-container")).thenReturn(command);
        RuntimeException unreachable = new RuntimeException("Docker is unreachable");
        when(command.exec()).thenThrow(unreachable);
        CurrentContainerNetworkResolver resolver = new TestResolver(client, detector);

        IllegalStateException failure = assertThrows(IllegalStateException.class, resolver::resolveContainerAddresses);
        assertSame(unreachable, failure.getCause());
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

    private static ContainerNetwork network(String address) {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(address);
        return network;
    }

    private static class TestResolver extends CurrentContainerNetworkResolver {
        TestResolver(DockerClient client, ContainerDetector detector) {
            super(client, detector);
        }

        @Override
        protected String currentContainerId() {
            return "floci-container";
        }
    }
}
