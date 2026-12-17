package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Ec2MetadataBindAddressesTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final CurrentContainerNetworkResolver networks = mock(CurrentContainerNetworkResolver.class);

    private Ec2MetadataBindAddresses addresses(String apiHost) {
        return addresses(apiHost, Set.of());
    }

    // On a host whose interfaces hold hostAddresses.
    private Ec2MetadataBindAddresses addresses(String apiHost, Set<String> hostAddresses) {
        when(config.services().ec2().imdsHost()).thenReturn(Optional.empty());
        when(config.dns().bridgeListenerEnabled()).thenReturn(true);
        Config mp = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(Map.of("quarkus.http.host", apiHost), "test", 400))
                .build();
        return new Ec2MetadataBindAddresses(config, mp, detector, bridge, networks, hostAddresses::contains);
    }

    @Test
    void aWildcardApiMeansAWildcardImds() {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of("0.0.0.0"), addresses("0.0.0.0").resolve());
        assertEquals(List.of("::"), addresses("[::]").resolve());
        verifyNoInteractions(bridge, networks);
    }

    @Test
    void nativelyALoopbackApiAddsOnlyTheDockerBridge() {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses.resolve());
        assertNull(addresses.membershipSource());
        verifyNoInteractions(networks);
    }

    @Test
    void nativelyTheBridgeListenerSwitchTurnsTheBridgeListenerOff() {
        when(detector.isRunningInContainer()).thenReturn(false);
        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");
        when(config.dns().bridgeListenerEnabled()).thenReturn(false);

        assertEquals(List.of("127.0.0.1"), addresses.resolve());
        verifyNoInteractions(bridge, networks);
    }

    @Test
    void nativelyWithNoDockerBridgeOnlyTheApiHost() {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.empty());

        assertEquals(List.of("192.0.2.10"), addresses("192.0.2.10").resolve());
    }

    @Test
    void nativelyTheDockerHostOverrideIsAddedWhenItIsAnAddressOfThisHost() {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1", Set.of("172.17.0.1", "192.0.2.20"));

        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of("172.17.0.1"));
        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses.resolve());

        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of(" 127.0.0.2 "));
        assertEquals(List.of("127.0.0.1", "172.17.0.1", "127.0.0.2"), addresses.resolve());

        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of("192.0.2.20"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of("127.0.0.1", "172.17.0.1", "192.0.2.20"), addresses.resolve());
    }

    @Test
    void nativelyADockerHostOverrideOutsideLoopbackNeedsConsent() {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of("192.0.2.20"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(false);

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses("127.0.0.1", Set.of("192.0.2.20")).resolve());
    }

    @Test
    void aDockerHostOverrideThatIsNotAnAddressOfThisHostIsNotBound() {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");

        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of("10.0.2.2"));
        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses.resolve());
        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of("host.containers.internal"));
        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses.resolve());
    }

    @Test
    void inAContainerTheDockerHostOverrideIsNotBound() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(networks.resolveContainerAddresses()).thenReturn(Map.of("compose_default", "172.18.0.5"));
        when(config.effectiveDockerHostOverride()).thenReturn(Optional.of("192.0.2.20"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);

        assertEquals(List.of("127.0.0.1", "172.18.0.5"), addresses("127.0.0.1", Set.of("192.0.2.20")).resolve());
    }

    @Test
    void inAContainerTheApiHostAndFlociAddressOnEachNetwork() {
        when(detector.isRunningInContainer()).thenReturn(true);
        Map<String, String> joined = new LinkedHashMap<>();
        joined.put("compose_default", "172.18.0.5");
        joined.put("floci-vpc-0a1b", "10.200.0.2");
        when(networks.resolveContainerAddresses()).thenReturn(joined);

        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");

        assertEquals(List.of("127.0.0.1", "172.18.0.5", "10.200.0.2"), addresses.resolve());
        assertSame(networks, addresses.membershipSource());
        verifyNoInteractions(bridge);
    }

    @Test
    void selectKeepsTheApiHostFirstAndDropsRepeatedRelayTargets() {
        assertEquals(List.of("::1", "172.17.0.1"),
                Ec2MetadataBindAddresses.select(" [::1] ", List.of("172.17.0.1", "::1", "172.17.0.1")));
        assertEquals(List.of("0.0.0.0"), Ec2MetadataBindAddresses.select("0.0.0.0", List.of("172.17.0.1")));
    }

    @Test
    void inAContainerAFailedNetworkReadStillGivesTheApiHost() {
        when(detector.isRunningInContainer()).thenReturn(true);
        IllegalStateException unreachable = new IllegalStateException("Docker is unreachable");
        when(networks.resolveContainerAddresses()).thenThrow(unreachable);

        Ec2MetadataBindAddresses.NetworksUnreadable failed = assertThrows(
                Ec2MetadataBindAddresses.NetworksUnreadable.class, addresses("[::1]")::resolve);

        assertEquals(List.of("::1"), failed.addresses());
        assertSame(unreachable, failed.getCause());
    }

    @Test
    void anExplicitLoopbackHostIsTheOnlyAddress() {
        when(detector.isRunningInContainer()).thenReturn(true);
        Ec2MetadataBindAddresses addresses = addresses("0.0.0.0");
        when(config.services().ec2().imdsHost()).thenReturn(Optional.of(" 127.0.0.2 "));

        assertEquals(List.of("127.0.0.2"), addresses.resolve());
        assertNull(addresses.membershipSource());
        verifyNoInteractions(bridge, networks);
    }

    @Test
    void aBracketedExplicitIpv6HostIsTheBareAddress() {
        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");
        when(config.services().ec2().imdsHost()).thenReturn(Optional.of("[::1]"));

        assertEquals(List.of("::1"), addresses.resolve());
    }

    @Test
    void anExplicitHostOutsideLoopbackNeedsConsent() {
        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");
        when(config.services().ec2().imdsHost()).thenReturn(Optional.of("0.0.0.0"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(false);

        IllegalStateException refused = assertThrows(IllegalStateException.class, addresses::resolve);
        assertTrue(refused.getMessage().contains("Refusing to serve instance metadata on 0.0.0.0"),
                refused.getMessage());

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of("0.0.0.0"), addresses.resolve());
    }

    @Test
    void aMalformedExplicitHostIsRefusedEvenWithConsent() {
        Ec2MetadataBindAddresses addresses = addresses("127.0.0.1");
        when(config.services().ec2().imdsHost()).thenReturn(Optional.of("999.1.1.1"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);

        IllegalStateException refused = assertThrows(IllegalStateException.class, addresses::resolve);
        assertTrue(refused.getMessage().contains("malformed"), refused.getMessage());
    }
}
