package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pins which host interface a published port lands on. A port bound to every interface is
 * reachable by anyone who can reach the host, so the difference between a null host IP and an
 * explicit one is a security boundary rather than a formatting detail.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ContainerLifecycleManagerPortBindingTest {

    @Test
    void aPlainPortBindingPublishesOnEveryInterfaceWhenFlociDoes() {
        Ports.Binding binding = bindingFor(builder -> builder.withPortBinding(8080, 18_080), 8080);

        assertNull(binding.getHostIp(), "Docker's own default is every interface");
        assertEquals("18080", binding.getHostPortSpec());
    }

    // Catches: a publish that falls back to Docker's wildcard while Floci itself is reachable on loopback only,
    // handing the LAN an engine or console the API mapping withholds.
    @Test
    void aPlainPortBindingFollowsALoopbackFloci() {
        Ports.Binding binding = only(portsOf(specFor(builder -> builder.withPortBinding(9200, 9400)),
                PublishedPortAddress.fixed("127.0.0.1")), 9200);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertEquals("9400", binding.getHostPortSpec());
    }

    @Test
    void aDynamicPortFollowsALoopbackFloci() {
        Ports.Binding binding = only(portsOf(specFor(builder -> builder.withDynamicPort(5432)),
                PublishedPortAddress.fixed("127.0.0.1")), 5432);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertNull(binding.getHostPortSpec());
    }

    @Test
    void anExplicitHostIpStillWinsOverALoopbackFloci() {
        Ports.Binding binding = only(portsOf(specFor(builder -> builder.withPortBinding(4500, 4500, "0.0.0.0")),
                PublishedPortAddress.fixed("127.0.0.1")), 4500);

        assertEquals("0.0.0.0", binding.getHostIp());
    }

    @Test
    void aBlankHostIpFollowsALoopbackFloci() {
        Ports.Binding binding = only(portsOf(specFor(builder -> builder.withPortBinding(4500, 4500, "  ")),
                PublishedPortAddress.fixed("127.0.0.1")), 4500);

        assertEquals("127.0.0.1", binding.getHostIp());
    }

    @Test
    void aLoopbackPortBindingPublishesOnLoopbackOnly() {
        Ports.Binding binding = bindingFor(
                builder -> builder.withLoopbackPortBinding(5050, 5050), 5050);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertEquals("5050", binding.getHostPortSpec());
    }

    @Test
    void anExplicitHostIpReachesTheBinding() {
        Ports.Binding binding = bindingFor(
                builder -> builder.withPortBinding(4500, 4500, "127.0.0.1"), 4500);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertEquals("4500", binding.getHostPortSpec());
    }

    @Test
    void anExplicitWildcardHostIpIsPassedThroughAsAsked() {
        Ports.Binding binding = bindingFor(
                builder -> builder.withPortBinding(4500, 4500, "0.0.0.0"), 4500);

        assertEquals("0.0.0.0", binding.getHostIp());
    }

    @Test
    void aBlankHostIpFallsBackToDockersOwnDefault() {
        Ports.Binding binding = bindingFor(
                builder -> builder.withPortBinding(4500, 4500, "  "), 4500);

        assertNull(binding.getHostIp());
    }

    @Test
    void aDynamicPortLeavesTheHostPortToTheDaemon() {
        Ports.Binding binding = bindingFor(builder -> builder.withDynamicPort(5432), 5432);

        assertNull(binding.getHostIp());
        assertNull(binding.getHostPortSpec(), "Floci must not pick a port the daemon cannot see");
    }

    @Test
    void aDynamicLoopbackPortStaysOnLoopback() {
        Ports.Binding binding = bindingFor(
                builder -> builder.withLoopbackPortBinding(5050, 0), 5050);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertNull(binding.getHostPortSpec());
    }

    @Test
    void aDynamicPortKeepsAnExplicitHostIp() {
        Ports.Binding binding = bindingFor(
                builder -> builder.withPortBinding(4500, 0, "127.0.0.1"), 4500);

        assertEquals("127.0.0.1", binding.getHostIp());
        assertNull(binding.getHostPortSpec());
    }

    @Test
    void oneBoundInterfaceDoesNotLeakOntoTheOtherPorts() {
        ContainerSpec spec = specFor(builder -> builder
                .withPortBinding(4500, 4500, "127.0.0.1")
                .withPortBinding(9000, 9000));
        Ports ports = portsOf(spec);

        assertEquals("127.0.0.1", only(ports, 4500).getHostIp());
        assertNull(only(ports, 9000).getHostIp());
    }

    private static Ports.Binding bindingFor(UnaryOperator<ContainerBuilder.Builder> customizer,
                                            int containerPort) {
        return only(portsOf(specFor(customizer)), containerPort);
    }

    private static Ports.Binding only(Ports ports, int containerPort) {
        Ports.Binding[] bindings = ports.getBindings().get(ExposedPort.tcp(containerPort));
        assertEquals(1, bindings.length, "expected exactly one binding for port " + containerPort);
        return bindings[0];
    }

    private static ContainerSpec specFor(UnaryOperator<ContainerBuilder.Builder> customizer) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        ContainerBuilder builder = new ContainerBuilder(
                config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        return customizer.apply(builder.newContainer("app:latest")).build();
    }

    // Catches: a native Floci dialing localhost for a port Docker bound on one LAN address, where it does not answer,
    // so an engine published there never reports ready.
    @Test
    void aNativeFlociDialsAPortBoundOnOneAddressAtThatAddress() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ContainerLifecycleManager manager = new ContainerLifecycleManager(mock(DockerClient.class),
                mock(ImageCacheService.class), mock(ContainerDetector.class), config, GelfLogListener.disabled(),
                PublishedPortAddress.everyInterface());

        assertEquals("localhost", manager.nativeDialHost(null));
        assertEquals("localhost", manager.nativeDialHost(""));
        assertEquals("localhost", manager.nativeDialHost("0.0.0.0"));
        assertEquals("localhost", manager.nativeDialHost("::"));
        assertEquals("localhost", manager.nativeDialHost("127.0.0.1"));
        assertEquals("192.168.1.20", manager.nativeDialHost("192.168.1.20"));
        assertEquals("[fd00::20]", manager.nativeDialHost("fd00::20"));
        assertEquals("[::1]", manager.nativeDialHost("::1"));
    }

    // Catches: a loopback-only port reported reachable where a native Floci dials the remote host of an SSH daemon,
    // whose loopback no connection from Floci's host arrives on.
    @Test
    void aLoopbackOnlyPortIsOutOfReachOnlyForANativeFlociWithItsDaemonReachedOverSsh() {
        assertTrue(lifecycleFor(false, "ssh://builder@docker-host").loopbackPortsOutOfReach());
        assertFalse(lifecycleFor(true, "ssh://builder@docker-host").loopbackPortsOutOfReach());
        assertFalse(lifecycleFor(false, "unix:///var/run/docker.sock").loopbackPortsOutOfReach());
        assertFalse(lifecycleFor(false, null).loopbackPortsOutOfReach());
    }

    private static ContainerLifecycleManager lifecycleFor(boolean inContainer, String dockerHost) {
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(inContainer);
        DockerClient dockerClient = mock(DockerClient.class);
        return new ContainerLifecycleManager(dockerClient, dockerClient, mock(ImageProvider.class), detector,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), GelfLogListener.disabled(),
                new SshDockerEndpoint(() -> dockerHost, command -> null), PublishedPortAddress.everyInterface());
    }

    private static Ports portsOf(ContainerSpec spec) {
        return portsOf(spec, PublishedPortAddress.everyInterface());
    }

    private static Ports portsOf(ContainerSpec spec, PublishedPortAddress publishedPortAddress) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        DockerClient dockerClient = mock(DockerClient.class);
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("app:latest")).thenReturn(createCmd);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("app-id");
        when(createCmd.exec()).thenReturn(response);
        ImageCacheService imageCacheService = mock(ImageCacheService.class);
        when(imageCacheService.ensureImageExists(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ContainerLifecycleManager manager = new ContainerLifecycleManager(dockerClient, imageCacheService,
                mock(ContainerDetector.class), config, GelfLogListener.disabled(), publishedPortAddress);

        manager.create(spec);

        ArgumentCaptor<HostConfig> hostConfig = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfig.capture());
        return hostConfig.getValue().getPortBindings();
    }
}
