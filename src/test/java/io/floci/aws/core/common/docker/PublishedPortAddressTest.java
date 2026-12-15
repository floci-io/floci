package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver.OwnPortPublication;
import io.floci.aws.testing.ParallelLocks;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// SshDockerEndpoint, mocked here, starts ssh as a child process.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PublishedPortAddressTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector containerDetector = mock(ContainerDetector.class);
    private final CurrentContainerNetworkResolver networkResolver = mock(CurrentContainerNetworkResolver.class);
    private final SshDockerEndpoint sshEndpoint = mock(SshDockerEndpoint.class);

    PublishedPortAddressTest() {
        when(config.docker().publishedPortBindAddress()).thenReturn(Optional.empty());
        when(config.port()).thenReturn(4566);
    }

    private PublishedPortAddress listeningOn(String publicHost) {
        return new PublishedPortAddress(config, () -> publicHost, () -> 4566, containerDetector, networkResolver,
                sshEndpoint);
    }

    private PublishedPortAddress inAContainerPublishing(List<String> hostIps) {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(networkResolver.resolveOwnPortPublication(4566))
                .thenReturn(Optional.of(new OwnPortPublication(false, hostIps)));
        return listeningOn("0.0.0.0");
    }

    @Test
    void aNativeFlociOnLoopbackPublishesOnLoopback() {
        assertEquals("127.0.0.1", listeningOn("127.0.0.1").defaultHostIp());
    }

    @Test
    void aNativeFlociOnEveryInterfacePublishesOnEveryInterface() {
        assertNull(listeningOn("0.0.0.0").defaultHostIp());
    }

    // Catches: a publish narrowed to a LAN address Floci listens on, where the localhost endpoints services report
    // would no longer answer.
    @Test
    void aNativeFlociBeyondLoopbackPublishesOnEveryInterface() {
        assertNull(listeningOn("192.168.1.20").defaultHostIp());
        assertNull(listeningOn("[fd00::20]").defaultHostIp());
        assertNull(listeningOn("floci.internal").defaultHostIp());
        assertNull(listeningOn("::").defaultHostIp());
    }

    // Catches: a loopback bind on a daemon reached over SSH, where Floci reaches published ports on the remote host
    // and that host's loopback is out of its reach.
    @Test
    void aDaemonReachedOverSshKeepsEveryInterface() {
        when(sshEndpoint.isRemote()).thenReturn(true);

        assertNull(listeningOn("127.0.0.1").defaultHostIp());
    }

    @Test
    void aContainerPublishedOnLoopbackPublishesOnLoopback() {
        assertEquals("127.0.0.1", inAContainerPublishing(List.of("127.0.0.1")).defaultHostIp());
        assertEquals("127.0.0.1", inAContainerPublishing(List.of("127.0.0.1", "::1")).defaultHostIp());
    }

    @Test
    void aContainerPublishedOnEveryInterfacePublishesOnEveryInterface() {
        assertNull(inAContainerPublishing(List.of("0.0.0.0", "::")).defaultHostIp());
    }

    // Catches: a rule that looks at the first binding only, when a second one opens Floci's port wider.
    @Test
    void aContainerPublishedOnLoopbackAndOnAWiderAddressPublishesOnEveryInterface() {
        assertNull(inAContainerPublishing(List.of("127.0.0.1", "192.168.1.20")).defaultHostIp());
    }

    @Test
    void aContainerPublishedOnOneLanAddressPublishesOnEveryInterface() {
        assertNull(inAContainerPublishing(List.of("192.168.1.20")).defaultHostIp());
    }

    @Test
    void aBindingWithoutAnAddressCountsAsEveryInterface() {
        assertNull(inAContainerPublishing(List.of("")).defaultHostIp());
    }

    @Test
    void aContainerThatDoesNotPublishFlociPublishesOnLoopback() {
        assertEquals("127.0.0.1", inAContainerPublishing(List.of()).defaultHostIp());
    }

    @Test
    void aContainerOnTheHostNetworkFollowsFlocisOwnListener() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(networkResolver.resolveOwnPortPublication(4566))
                .thenReturn(Optional.of(new OwnPortPublication(true, List.of())));

        assertNull(listeningOn("0.0.0.0").defaultHostIp());
        assertEquals("127.0.0.1", listeningOn("127.0.0.1").defaultHostIp());
    }

    @Test
    void aContainerThatCannotBeInspectedKeepsEveryInterface() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(networkResolver.resolveOwnPortPublication(4566)).thenReturn(Optional.empty());

        assertNull(listeningOn("127.0.0.1").defaultHostIp());
    }

    // Catches: a passing inspection failure kept as every interface for the rest of the process.
    @Test
    void aFailedInspectionIsAskedAgainOnTheNextPublish() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(networkResolver.resolveOwnPortPublication(4566)).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new OwnPortPublication(false, List.of("127.0.0.1"))));
        PublishedPortAddress address = listeningOn("0.0.0.0");

        assertNull(address.defaultHostIp());
        assertEquals("127.0.0.1", address.defaultHostIp());
        assertEquals("127.0.0.1", address.defaultHostIp());
        verify(networkResolver, times(2)).resolveOwnPortPublication(4566);
    }

    // Catches: a container serving Floci on a quarkus.http.port of its own being judged by floci.port, which it
    // does not publish, so the rule picks loopback while Floci is on the LAN.
    @Test
    void theApiPortIsTheOneInspected() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(networkResolver.resolveOwnPortPublication(4570))
                .thenReturn(Optional.of(new OwnPortPublication(false, List.of("0.0.0.0"))));

        assertNull(new PublishedPortAddress(config, () -> "0.0.0.0", () -> 4570, containerDetector, networkResolver,
                sshEndpoint).defaultHostIp());
        verify(networkResolver, never()).resolveOwnPortPublication(4566);
    }

    @Test
    void theApiPortIsQuarkussOwnWithoutTlsAndFlocisWithIt() {
        Config mpConfig = mock(Config.class);
        when(mpConfig.getOptionalValue("quarkus.http.port", Integer.class)).thenReturn(Optional.of(4570));

        when(config.tls().enabled()).thenReturn(false);
        assertEquals(4570, PublishedPortAddress.apiPort(config, mpConfig));
        when(config.tls().enabled()).thenReturn(true);
        assertEquals(4566, PublishedPortAddress.apiPort(config, mpConfig));
    }

    // Catches: an IPv6 address handed out unbracketed, which a URL or a Kafka listener reads as host and port.
    @Test
    void onlyASpecificAddressIsReachedAtItself() {
        assertEquals(Optional.empty(), PublishedPortAddress.specificHost(null));
        assertEquals(Optional.empty(), PublishedPortAddress.specificHost(""));
        assertEquals(Optional.empty(), PublishedPortAddress.specificHost("0.0.0.0"));
        assertEquals(Optional.empty(), PublishedPortAddress.specificHost("::"));
        assertEquals(Optional.empty(), PublishedPortAddress.specificHost("127.0.0.1"));
        assertEquals(Optional.of("192.168.1.20"), PublishedPortAddress.specificHost("192.168.1.20"));
        assertEquals(Optional.of("[fd00::20]"), PublishedPortAddress.specificHost("fd00::20"));
        assertEquals(Optional.of("[::1]"), PublishedPortAddress.specificHost("::1"));
    }

    @Test
    void addressesCompareByValueAndNamesByText() {
        assertTrue(PublishedPortAddress.sameAddress("::1", "0:0:0:0:0:0:0:1"));
        assertTrue(PublishedPortAddress.sameAddress("127.0.0.1", "127.0.0.1"));
        assertFalse(PublishedPortAddress.sameAddress("127.0.0.1", "::1"));
        assertFalse(PublishedPortAddress.sameAddress("192.168.1.20", "192.168.1.21"));
        assertFalse(PublishedPortAddress.sameAddress("localhost", "127.0.0.1"));
        assertFalse(PublishedPortAddress.sameAddress(null, "127.0.0.1"));
        assertTrue(PublishedPortAddress.sameAddress(null, null));
        assertFalse(PublishedPortAddress.sameAddress("999.0.0.1", "999.0.0.01"), "never looked up as names");
        assertFalse(PublishedPortAddress.sameAddress("127.0.0.01", "127.0.0.1"), "an ambiguous form is not parsed");
    }

    @Test
    void everyInterfaceIsDockersDefaultAndItsTwoWildcards() {
        assertTrue(PublishedPortAddress.isEveryInterface(null));
        assertTrue(PublishedPortAddress.isEveryInterface(""));
        assertTrue(PublishedPortAddress.isEveryInterface("0.0.0.0"));
        assertTrue(PublishedPortAddress.isEveryInterface("::"));
        assertFalse(PublishedPortAddress.isEveryInterface("127.0.0.1"));
        assertFalse(PublishedPortAddress.isEveryInterface("192.168.1.20"));
    }

    @Test
    void aConfiguredAddressWinsOverTheRule() {
        when(config.docker().publishedPortBindAddress()).thenReturn(Optional.of(" 0.0.0.0 "));
        assertEquals("0.0.0.0", listeningOn("127.0.0.1").defaultHostIp());

        when(config.docker().publishedPortBindAddress()).thenReturn(Optional.of("127.0.0.1"));
        assertEquals("127.0.0.1", inAContainerPublishing(List.of("0.0.0.0")).defaultHostIp());
        verify(networkResolver, never()).resolveOwnPortPublication(4566);
    }

    @Test
    void theAddressIsResolvedOnce() {
        PublishedPortAddress address = inAContainerPublishing(List.of("127.0.0.1"));

        address.defaultHostIp();
        address.defaultHostIp();

        verify(networkResolver, times(1)).resolveOwnPortPublication(4566);
    }
}
