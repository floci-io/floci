package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EcsTaskRoleCredentialsBindAddressesTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final CurrentContainerNetworkResolver currentContainer = mock(CurrentContainerNetworkResolver.class);
    private String apiHost = "127.0.0.1";

    // On a host whose interfaces hold hostAddresses.
    private EcsTaskRoleCredentialsBindAddresses addresses(Set<String> hostAddresses) {
        return new EcsTaskRoleCredentialsBindAddresses(config, () -> apiHost, detector, bridge, currentContainer,
                hostAddresses::contains);
    }

    private EcsTaskRoleCredentialsBindAddresses addresses() {
        return addresses(Set.of());
    }

    @Test
    void nativelyByDefaultItListensOnLoopbackAndTheDockerBridgeOnly() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        List<String> resolved = addresses().resolve();

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), resolved);
        assertFalse(resolved.contains("0.0.0.0"), resolved::toString);
    }

    @Test
    void nativelyWithoutADockerBridgeItListensOnLoopbackAlone() {
        // Docker Desktop: host.docker.internal reaches the host's loopback, and there is no docker0.
        when(bridge.resolve()).thenReturn(Optional.empty());

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "[::]"})
    void nativelyAnApiOnEveryAddressWithConsentDoesNotWidenIt(String api) {
        apiHost = api;
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses().resolve());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "[::]"})
    void inAContainerWhoseApiListensOnEveryAddressItDoesToo(String api) {
        apiHost = api;
        when(detector.isRunningInContainer()).thenReturn(true);

        assertEquals(List.of(api.replace("[", "").replace("]", "")), addresses().resolve());
        assertNull(addresses().membershipSource(), "every address needs no network of its own");
        verifyNoInteractions(bridge, currentContainer);
    }

    @Test
    void inAContainerWhoseApiListensOnOneAddressItListensOnlyOnFlociOwnNetworkAddresses() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        Map<String, String> networks = new LinkedHashMap<>();
        networks.put("tasks", "172.18.0.5");
        networks.put("vpc", "172.19.0.7");
        networks.put("elsewhere", "192.0.2.10");
        when(currentContainer.resolveContainerAddresses()).thenReturn(networks);

        List<String> resolved = addresses(Set.of("172.18.0.5", "172.19.0.7")).resolve();

        assertEquals(List.of("127.0.0.1", "172.18.0.5", "172.19.0.7"), resolved);
        assertFalse(resolved.contains("0.0.0.0"), resolved::toString);
        assertSame(currentContainer, addresses().membershipSource(), "a network Floci joins later gets a listener");
    }

    @Test
    void nativelyTheAddressesDoNotFollowDockerNetworks() {
        apiHost = "0.0.0.0";

        assertNull(addresses().membershipSource());
        verifyNoInteractions(currentContainer);
    }

    @Test
    void anExplicitHostDoesNotFollowDockerNetworks() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("127.0.0.1"));

        assertNull(addresses().membershipSource());
    }

    @Test
    void inAContainerWhoseNetworksCannotBeReadTheRefusalCarriesTheOtherAddresses() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("127.0.0.2"));
        when(currentContainer.resolveContainerAddresses())
                .thenThrow(new IllegalStateException("Docker cannot inspect this container"));

        EcsTaskRoleCredentialsBindAddresses.NetworksUnreadable unreadable = assertThrows(
                EcsTaskRoleCredentialsBindAddresses.NetworksUnreadable.class, () -> addresses().resolve());

        assertEquals(List.of("127.0.0.1", "127.0.0.2"), unreadable.addresses());
        assertEquals("Docker cannot inspect this container", unreadable.getMessage());
    }

    @Test
    void nativelyItAddsAHostOverrideOnLoopback() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.docker().hostOverride()).thenReturn(Optional.of(" 127.0.0.2 "));

        assertEquals(List.of("127.0.0.1", "172.17.0.1", "127.0.0.2"), addresses().resolve());
    }

    @Test
    void nativelyAHostOverrideAlreadyListenedOnIsNotRepeated() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.docker().hostOverride()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses().resolve());
    }

    @Test
    void nativelyAHostOverrideOutsideLoopbackNeedsConsent() {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("192.0.2.10"));

        assertEquals(List.of("127.0.0.1"), addresses(Set.of("192.0.2.10")).resolve());

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of("127.0.0.1", "192.0.2.10"), addresses(Set.of("192.0.2.10")).resolve());
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.10", "floci.example", "0.0.0.0", "::"})
    void nativelyAHostOverrideThatIsNotAnAddressOfThisHostIsLeftOut(String override) {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        when(config.docker().hostOverride()).thenReturn(Optional.of(override));

        assertEquals(List.of("127.0.0.1"), addresses(Set.of("0.0.0.0", "::")).resolve());
    }

    @Test
    void anExplicitHostOnLoopbackIsTheOneAddress() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("[::1]"));

        assertEquals(List.of("::1"), addresses().resolve());
    }

    @Test
    void anExplicitHostWinsInAContainerToo() {
        apiHost = "0.0.0.0";
        when(detector.isRunningInContainer()).thenReturn(true);
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("127.0.0.1"));

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "192.0.2.10"})
    void anExplicitHostOutsideLoopbackNeedsConsent(String host) {
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of(host));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> addresses().resolve());
        assertTrue(refused.getMessage().contains("FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST"),
                refused.getMessage());

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of(host), addresses().resolve());
    }

    @Test
    void aBlankExplicitHostCountsAsUnset() {
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("  "));

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
    }
}
