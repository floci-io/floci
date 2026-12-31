package io.floci.aws.config;

import io.floci.aws.config.TlsProxyServer.ServerNameTarget;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LoopbackAddresses;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link TlsProxyServer}'s multi-port binding and first-byte protocol detection.
 *
 * <p>Uses ephemeral ports for the public port, the AWS-HTTPS port, and the stub HTTP/HTTPS
 * backends, so nothing privileged (443) is bound and the test never collides with a running
 * Floci. The stub backends simply emit a marker on connect; the proxy pipes it back, letting
 * the test assert which backend a given first byte was routed to.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.PORTS)
class TlsProxyServerTest {

    private static final String SECONDARY_LOOPBACK = LoopbackAddresses.secondary();

    /** TLS ClientHello content type — the first byte the proxy keys protocol detection on. */
    private static final byte TLS_HANDSHAKE = 0x16;

    private Vertx vertx;
    private TlsProxyServer proxy;
    private NetServer httpBackend;
    private NetServer httpsBackend;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) {
            proxy.stop();
        }
        closeBackend(httpBackend);
        closeBackend(httpsBackend);
        vertx.close();
    }

    private static EmulatorConfig configWith(boolean tlsEnabled, int publicPort, int awsHttpsPort) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(config.port()).thenReturn(publicPort);
        when(config.baseUrl()).thenReturn("http://base.example.test:4566");
        when(config.hostname()).thenReturn(Optional.of("api.example.test"));
        when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        when(config.services()).thenReturn(mock(EmulatorConfig.ServicesConfig.class));
        when(config.services().lambda()).thenReturn(mock(EmulatorConfig.LambdaServiceConfig.class));
        when(config.docker()).thenReturn(mock(EmulatorConfig.DockerConfig.class));
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(tlsEnabled);
        when(tls.httpsPort()).thenReturn(awsHttpsPort);
        when(config.security()).thenReturn(mock(EmulatorConfig.SecurityConfig.class));
        return config;
    }

    @Test
    void listenPorts_includesPublicAndAwsHttpsPort() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertEquals(Set.of(4566, 443), proxy.listenPorts());
    }

    @Test
    void listenPorts_dropsAwsHttpsPortWhenZero() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 0), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertEquals(Set.of(4566), proxy.listenPorts());
    }

    @Test
    void listenPorts_dedupesWhenAwsHttpsPortEqualsPublic() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 4566), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertEquals(Set.of(4566), proxy.listenPorts());
    }

    /**
     * The proxy accepts connections to an address only where its listeners bind: the configured host itself, or a
     * wildcard that covers it ({@code ::} every address, {@code 0.0.0.0} every IPv4 one). A loopback host leaves out
     * the Docker bridge address Floci's DNS also answers on.
     */
    @Test
    void listensOnOnlyTheAddressesItsHostCovers() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("127.0.0.1"));
        assertFalse(proxy.listensOn("172.17.0.1"));
        assertFalse(proxy.listensOn(null));

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "0.0.0.0", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("172.17.0.1"));
        assertTrue(proxy.listensOn("10.0.0.114"));
        assertFalse(proxy.listensOn("fd00::114"));

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "::", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("172.17.0.1"));
        assertTrue(proxy.listensOn("[FD00::114]"));

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "10.0.0.114", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("10.0.0.114"));
        assertFalse(proxy.listensOn("172.17.0.1"));
    }

    @Test
    @Timeout(20)
    void bindsTheConfiguredHost_notEveryInterface() throws Exception {
        InetAddress external = nonLoopbackIpv4();
        assumeTrue(external != null, "needs a non-loopback IPv4 interface");
        int publicPort = FreePorts.anyInterfacePort();

        proxy = new TlsProxyServer(vertx, configWith(true, publicPort, 0), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());

        awaitListening(publicPort);
        assertFalse(TcpListenerProbe.accepts(new InetSocketAddress(external, publicPort)),
                "a proxy configured for 127.0.0.1 must not be reachable on " + external.getHostAddress());
    }

    @Test
    @Timeout(20)
    void nonLoopbackHostWithoutConsent_refusesToListen() {
        Vertx network = mock(Vertx.class);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new TlsProxyServer(network, configWith(true, 4566, 0), "0.0.0.0", 4510, 4511, new ProxyPeerAddresses()));

        assertTrue(e.getMessage().contains("FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE"), e.getMessage());
        verifyNoInteractions(network);
    }

    @Test
    @Timeout(20)
    void nonLoopbackHostWithConsent_listens() throws Exception {
        int publicPort = FreePorts.anyInterfacePort();
        EmulatorConfig config = configWith(true, publicPort, 0);
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);

        proxy = new TlsProxyServer(vertx, config, "0.0.0.0", 4510, 4511, new ProxyPeerAddresses());

        awaitListening(publicPort);
    }

    @Test
    @Timeout(20)
    void bindsBothPorts_andRoutesByFirstByte() throws Exception {
        httpBackend = startMarkerBackend("PLAIN");
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        int publicPort = ports[0];
        int awsHttpsPort = ports[1];

        proxy = new TlsProxyServer(vertx, configWith(true, publicPort, awsHttpsPort), "127.0.0.1",
                httpBackend.actualPort(), httpsBackend.actualPort(), new ProxyPeerAddresses());

        // Public port: TLS ClientHello → HTTPS backend; anything else → HTTP backend.
        assertEquals("TLS", roundTrip(publicPort, TLS_HANDSHAKE));
        assertEquals("PLAIN", roundTrip(publicPort, (byte) 'G'));
        // AWS-HTTPS port: same protocol detection as the public port.
        assertEquals("TLS", roundTrip(awsHttpsPort, TLS_HANDSHAKE));
        assertEquals("PLAIN", roundTrip(awsHttpsPort, (byte) 'G'));
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_routesAKnownServerNameAndLeavesTheRestToFloci() throws Exception {
        httpBackend = startMarkerBackend("PLAIN");
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int publicPort = ports[0];
            int awsHttpsPort = ports[1];
            EmulatorConfig config = configWith(true, publicPort, awsHttpsPort);
            // The IoT endpoint host reaches the proxy through IoT's TlsHostnameContributor.
            proxy = new TlsProxyServer(vertx, config, "127.0.0.1",
                    httpBackend.actualPort(), httpsBackend.actualPort(),
                    TlsProxyServer.ClientHelloDeadline.after(vertx, 5_000),
                    key -> "floci.services.iot.endpoint-address".equals(key)
                            ? Optional.of("  MQTT.example.test:8443  ") : Optional.empty(),
                    List.of(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> port == awsHttpsPort && allowAliases
                    && !name.equals("other.example.test") ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);

            assertEquals("ALB", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("ALB.example.test").getBytes()));
            assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("other.example.test").getBytes()));
            assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(null).getBytes()));
            for (String endpoint : Set.of("localhost.floci.io", "api.example.test", "base.example.test",
                    "host.docker.internal", "sqs.us-east-1.localhost.floci.io", "mqtt.example.test")) {
                assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(endpoint).getBytes()),
                        endpoint);
            }
            assertEquals("PLAIN", roundTrip(awsHttpsPort, new byte[]{(byte) 'G'}));
            assertEquals("TLS", roundTrip(publicPort, TlsClientHelloTest.clientHello("alb.example.test").getBytes()),
                    "the public port never routes by server name");
        } finally {
            closeBackend(albBackend);
        }
    }

    /** Load balancers and EKS each add a route: a name either claims goes to its target, on the host it names. */
    @Test
    @Timeout(20)
    void awsHttpsPort_eachRouteClaimsItsOwnNamesOnTheHostItsTargetNames() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        NetServer eksBackend = startMarkerBackend("EKS", SECONDARY_LOOPBACK);
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> "alb.example.test".equals(name)
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);
            proxy.routeServerNames(port -> port == awsHttpsPort, (port, name, allowAliases) ->
                    "api.gr7.us-east-1.eks.example.test".equals(name)
                            ? new ServerNameTarget(SECONDARY_LOOPBACK, eksBackend.actualPort(), "cluster") : null);

            assertEquals("ALB", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("alb.example.test").getBytes()));
            assertEquals("EKS", roundTrip(awsHttpsPort,
                    TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes()));
            assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("other.example.test").getBytes()));
        } finally {
            closeBackend(albBackend);
            closeBackend(eksBackend);
        }
    }

    /**
     * Name routing counts as live only once the AWS-HTTPS port is bound: a bind that fails, as port 443's does for an
     * unprivileged Floci, never does, however early it is asked.
     */
    @Test
    @Timeout(20)
    void awsHttpsPort_routesNamesOnlyOnceItsBindSucceeded() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        try (ServerSocket taken = new ServerSocket(ports[1], 50,
                InetAddress.getByName("127.0.0.1"))) {
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            assertFalse(proxy.routesServerNamesOnAwsHttpsPort(0), "pending or failed, not live");
            assertFalse(proxy.routesServerNamesOnAwsHttpsPort(5_000));
        }
        proxy.stop();
        int[] free = FreePorts.anyInterfacePorts(2);
        proxy = new TlsProxyServer(vertx, configWith(true, free[0], free[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
        assertTrue(proxy.routesServerNamesOnAwsHttpsPort(5_000));
    }

    /**
     * A route for names a resource owns outright (an EKS endpoint's) is asked first, even when a load balancer route
     * that would claim the same name as an alias was added before it.
     */
    @Test
    @Timeout(20)
    void awsHttpsPort_anOwnedNameWinsOverAnAliasAddedBefore() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        NetServer eksBackend = startMarkerBackend("EKS");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> name.endsWith(".example.test")
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);
            proxy.routeOwnedServerNames(port -> true, (port, name, allowAliases) ->
                    "api.gr7.us-east-1.eks.example.test".equals(name)
                            ? new ServerNameTarget(eksBackend.actualPort(), "cluster") : null);

            assertEquals("EKS", roundTrip(awsHttpsPort,
                    TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes()));
            assertEquals("ALB", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("alb.example.test").getBytes()));
        } finally {
            closeBackend(albBackend);
            closeBackend(eksBackend);
        }
    }

    /** A route reads the client's address, and closes a connection it refuses rather than leave it to Floci. */
    @Test
    @Timeout(20)
    void awsHttpsPort_aRouteRefusingTheClientClosesItsConnection() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        int awsHttpsPort = ports[1];
        List<String> clients = new CopyOnWriteArrayList<>();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true, new TlsProxyServer.ServerNameRoute() {
            @Override
            public ServerNameTarget resolve(int port, String name, boolean allowAliases) {
                return fail("the proxy passes the client's address");
            }

            @Override
            public ServerNameTarget resolve(int port, String name, boolean allowAliases, String client) {
                clients.add(client);
                return "api.gr7.us-east-1.eks.example.test".equals(name) ? ServerNameTarget.REFUSED : null;
            }
        });

        awaitListening(awsHttpsPort);
        try (Socket sock = new Socket("127.0.0.1", awsHttpsPort)) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes());
            sock.getOutputStream().flush();
            assertEquals(-1, sock.getInputStream().read(), "a refused client's connection is closed");
        }
        assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("other.example.test").getBytes()));
        assertEquals(List.of("127.0.0.1", "127.0.0.1"), clients);
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_waitsForAClientHelloSplitAcrossWrites() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            ManualDeadline deadline = new ManualDeadline();
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> "alb.example.test".equals(name)
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);
            byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

            awaitListening(awsHttpsPort);
            try (Socket sock = new Socket("127.0.0.1", awsHttpsPort)) {
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(5000);
                sock.getOutputStream().write(hello, 0, 3);
                sock.getOutputStream().flush();
                // Armed means the proxy has read the partial record and is waiting for the rest.
                deadline.awaitArmed();
                sock.getOutputStream().write(hello, 3, hello.length - 3);
                sock.getOutputStream().flush();
                assertEquals("ALB", readMarker(sock.getInputStream()));
            }
        } finally {
            closeBackend(albBackend);
        }
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_aRouteThatThrowsLeavesTheConnectionWithFloci() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true, (port, name, allowAliases) -> {
            throw new IllegalStateException("route failed");
        });

        assertEquals("TLS", roundTrip(ports[1], TlsClientHelloTest.clientHello("alb.example.test").getBytes()));
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_aStalledPartialClientHelloGoesToFlociAtItsDeadline() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        ManualDeadline deadline = new ManualDeadline();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true,
                (port, name, allowAliases) -> fail("a partial ClientHello has no server name to route"));
        byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

        awaitListening(ports[1]);
        try (Socket sock = new Socket("127.0.0.1", ports[1])) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(hello, 0, 3);
            sock.getOutputStream().flush();
            deadline.awaitArmed().run();
            assertEquals("TLS", readMarker(sock.getInputStream()));
        }
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_bytesTrickledAfterTheFirstNeverPushTheDeadlineBack() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        ManualDeadline deadline = new ManualDeadline();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true,
                (port, name, allowAliases) -> fail("the deadline passed before the ClientHello was complete"));
        byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

        awaitListening(ports[1]);
        try (Socket sock = new Socket("127.0.0.1", ports[1])) {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(hello[0]);
            sock.getOutputStream().flush();
            Runnable expire = deadline.awaitArmed();
            for (int i = 1; i < hello.length - 1; i++) {
                sock.getOutputStream().write(hello[i]);
                sock.getOutputStream().flush();
            }
            // The deadline armed by the first byte still fires: the later ones neither cancel nor re-arm it.
            expire.run();
            assertEquals("TLS", readMarker(sock.getInputStream()));
        }
        assertEquals(1, deadline.armCount());
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_withNoListenerClaimingNamesTheFirstBytesGoStraightToFloci() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        ManualDeadline deadline = new ManualDeadline();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
        proxy.routeServerNames(port -> false,
                (port, name, allowAliases) -> fail("no listener claims server names on this port"));
        byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

        awaitListening(ports[1]);
        try (Socket sock = new Socket("127.0.0.1", ports[1])) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(hello, 0, 3);
            sock.getOutputStream().flush();
            assertEquals("TLS", readMarker(sock.getInputStream()));
        }
        assertEquals(0, deadline.armCount(), "a port no listener claims names on never waits for a whole ClientHello");
    }

    @Test
    @Timeout(20)
    void tlsDisabled_bindsNothing() {
        Vertx network = mock(Vertx.class);

        proxy = new TlsProxyServer(network, configWith(false, 4566, 443), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        verifyNoInteractions(network);
    }

    // ---- helpers ----

    /** Records the ClientHello deadline the proxy arms, and fires it on the connection's own context on request. */
    private static final class ManualDeadline implements TlsProxyServer.ClientHelloDeadline {
        private final CompletableFuture<Runnable> firstArmed = new CompletableFuture<>();
        private final AtomicInteger arms = new AtomicInteger();
        private final Set<Long> cancelled = ConcurrentHashMap.newKeySet();

        @Override
        public long arm(Runnable expired) {
            long id = arms.incrementAndGet();
            Context context = Vertx.currentContext();
            firstArmed.complete(() -> context.runOnContext(ignored -> {
                if (!cancelled.contains(id)) {
                    expired.run();
                }
            }));
            return id;
        }

        @Override
        public void cancel(long id) {
            cancelled.add(id);
        }

        /** Waits until the proxy arms its first deadline and returns what fires it. */
        Runnable awaitArmed() throws Exception {
            return firstArmed.get(5, TimeUnit.SECONDS);
        }

        int armCount() {
            return arms.get();
        }
    }

    /** The Docker host override is a name Floci serves, read from either key, the Docker key first. */
    @Test
    @Timeout(30)
    void awsHttpsPort_servesTheDockerHostOverrideFromEitherKey() throws Exception {
        assertEquals(Set.of("docker.override.test"), overridesFlociServes("docker.override.test", null));
        assertEquals(Set.of("lambda.override.test"), overridesFlociServes(null, "lambda.override.test"));
        assertEquals(Set.of("docker.override.test"),
                overridesFlociServes("docker.override.test", "lambda.override.test"));
    }

    private Set<String> overridesFlociServes(String dockerHostOverride, String lambdaDockerHostOverride)
            throws Exception {
        httpBackend = startMarkerBackend("PLAIN");
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            EmulatorConfig config = configWith(true, ports[0], awsHttpsPort);
            // The legacy Lambda key reaches docker.host-override through the config interceptor, the Docker key
            // winning when both are set.
            when(config.docker().hostOverride()).thenReturn(
                    Optional.ofNullable(dockerHostOverride != null ? dockerHostOverride : lambdaDockerHostOverride));
            proxy = new TlsProxyServer(vertx, config, "127.0.0.1",
                    httpBackend.actualPort(), httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> port == awsHttpsPort
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);

            Set<String> served = new HashSet<>();
            for (String name : List.of("docker.override.test", "lambda.override.test")) {
                String marker = roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(name).getBytes());
                String ownedName = dockerHostOverride != null ? dockerHostOverride : lambdaDockerHostOverride;
                assertEquals(name.equals(ownedName) ? "TLS" : "ALB", marker, "marker for " + name);
                if ("TLS".equals(marker)) {
                    served.add(name);
                }
            }
            return served;
        } finally {
            proxy.stop();
            proxy = null;
            closeBackend(albBackend);
            closeBackend(httpBackend);
            closeBackend(httpsBackend);
            httpBackend = null;
            httpsBackend = null;
        }
    }

    private NetServer startMarkerBackend(String marker) throws Exception {
        return startMarkerBackend(marker, "127.0.0.1");
    }

    private NetServer startMarkerBackend(String marker, String host) throws Exception {
        NetServer server = vertx.createNetServer();
        server.connectHandler(sock -> sock.write(marker + "\n"));
        CompletableFuture<Void> started = new CompletableFuture<>();
        server.listen(0, host).onComplete(ar -> {
            if (ar.succeeded()) {
                started.complete(null);
            } else {
                started.completeExceptionally(ar.cause());
            }
        });
        started.get(5, TimeUnit.SECONDS);
        return server;
    }

    private String roundTrip(int proxyPort, byte firstByte) throws Exception {
        return roundTrip(proxyPort, new byte[]{firstByte});
    }

    private String roundTrip(int proxyPort, byte[] firstBytes) throws Exception {
        awaitListening(proxyPort);
        try (Socket sock = new Socket("127.0.0.1", proxyPort)) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(firstBytes);
            sock.getOutputStream().flush();
            return readMarker(sock.getInputStream());
        }
    }

    @Test
    void markerRepliesCanArriveInFragments() throws Exception {
        try (InputStream fragments = new ByteArrayInputStream("TLS\n".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                return super.read(buffer, offset, Math.min(length, 1));
            }
        }) {
            assertEquals("TLS", readMarker(fragments));
        }
    }

    /** Reads one complete fixture marker; the caller owns the stream. */
    private static String readMarker(InputStream input) throws IOException {
        String marker = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).readLine();
        assertTrue(marker != null && !marker.isEmpty(), "expected a framed marker response from the backend");
        return marker;
    }

    private void awaitListening(int port) {
        InetSocketAddress listener = new InetSocketAddress("127.0.0.1", port);
        await("TLS proxy on 127.0.0.1:" + port)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .atMost(10, TimeUnit.SECONDS)
                .until(() -> TcpListenerProbe.accepts(listener));
    }

    private static InetAddress nonLoopbackIpv4() throws SocketException {
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback()) {
                continue;
            }
            for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                if (address instanceof Inet4Address) {
                    return address;
                }
            }
        }
        return null;
    }

    private static void closeBackend(NetServer server) {
        if (server != null) {
            server.close();
        }
    }
}
