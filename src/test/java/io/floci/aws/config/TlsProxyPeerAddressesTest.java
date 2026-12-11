package io.floci.aws.config;

import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SelfSignedCertificate;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.PORTS)
@Timeout(20)
class TlsProxyPeerAddressesTest {
    private final ProxyPeerAddresses peers = new ProxyPeerAddresses();
    private final List<NetServer> backends = new ArrayList<>();
    private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    private Vertx vertx;
    private TlsProxyServer proxy;

    private record Received(NetSocket socket, SocketAddress peer, Buffer bytes) {}

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (proxy != null) {
                proxy.stop();
            }
            for (NetServer backend : backends) {
                backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,front", "true,front", "false,back", "true,back", "false,stop", "true,stop",
            "false,reset", "true,reset"})
    void recordsPeerBeforeFirstBytesAndCleansUpBothProtocolRoutes(boolean tls, String closeSide) throws Exception {
        NetServer plain = backend();
        NetServer secure = backend();
        int port = startProxy(plain.actualPort(), secure.actualPort(), 0);
        byte[] bytes = tls ? TlsClientHelloTest.clientHello("example.test").getBytes()
                : "GET / HTTP/1.1\r\nHost: example.test\r\nForwarded: for=192.0.2.99\r\n"
                        .concat("X-Forwarded-For: 192.0.2.98\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        try (Socket front = new Socket("127.0.0.1", port)) {
            front.setSoTimeout(5000);
            front.getOutputStream().write(bytes);
            Received first = takeBytes(bytes.length);
            assertEquals(tls ? secure.actualPort() : plain.actualPort(), first.socket().localAddress().port());
            assertEquals(SocketAddress.inetSocketAddress(front.getLocalPort(), "127.0.0.1"), first.peer());
            assertArrayEquals(bytes, first.bytes().getBytes());
            // A second exchange on the same connection retains identity and passes bytes in both directions.
            first.socket().write("ok");
            assertEquals("ok", new String(front.getInputStream().readNBytes(2), StandardCharsets.US_ASCII));
            front.getOutputStream().write('x');
            assertEquals(first.peer(), take().peer());
            SocketAddress remote = first.socket().remoteAddress();
            SocketAddress local = first.socket().localAddress();
            switch (closeSide) {
                case "front" -> front.close();
                case "reset" -> {
                    front.setSoLinger(true, 0);
                    front.close();
                }
                case "back" -> first.socket().close();
                case "stop" -> {
                    proxy.stop();
                    assertEquals(remote, peers.resolve(remote, local), "stop removes metadata synchronously");
                }
                default -> throw new IllegalArgumentException(closeSide);
            }
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(remote, peers.resolve(remote, local)));
        }
    }

    /**
     * A request reaching Quarkus through the proxy has the source address of the client the proxy accepted, not the
     * proxy's own loopback end, nor what a forwarding header claims. Skipped where loopback has no 127.0.0.2 to bind
     * the client to (macOS).
     */
    @Test
    void aRequestThroughTheProxyHasTheSourceAddressOfItsClient() throws Exception {
        HttpServer http = vertx.createHttpServer().requestHandler(request ->
                request.response().end(String.valueOf(RequestSourceAddress.of(request, peers))));
        http.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            int port = startProxy(http.actualPort(), backend().actualPort(), 0);
            try (Socket front = new Socket()) {
                // A loopback address other than the one the proxy connects to the backend from.
                assumeTrue(binds(front, "127.0.0.2"), "loopback has no 127.0.0.2 here");
                front.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                front.setSoTimeout(5000);
                String get = "GET / HTTP/1.1\r\nHost: example.test\r\nX-Forwarded-For: 192.0.2.98\r\n"
                        + "Connection: close\r\n\r\n";
                front.getOutputStream().write(get.getBytes(StandardCharsets.US_ASCII));
                String response = new String(front.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertEquals("127.0.0.2", response.substring(response.indexOf("\r\n\r\n") + 4), response);
            }
        } finally {
            http.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void backendResolvesThePeerForPlainHttpAndACompletedTlsHandshake(boolean tls) throws Exception {
        SelfSignedCertificate certificate = SelfSignedCertificate.create();
        NetClient client = vertx.createNetClient(new NetClientOptions().setSsl(tls).setTrustAll(true)
                .setHostnameVerificationAlgorithm(""));
        try {
            NetServer plain = backend();
            NetServer secure = vertx.createNetServer(new NetServerOptions().setSsl(true)
                    .setKeyCertOptions(certificate.keyCertOptions())).connectHandler(socket -> socket.handler(bytes -> {
                        received.add(new Received(socket, peers.resolve(socket.remoteAddress(), socket.localAddress()), bytes));
                    }));
            secure.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            backends.add(secure);
            int port = startProxy(plain.actualPort(), secure.actualPort(), 0);
            NetSocket front = client.connect(port, "127.0.0.1").toCompletionStage().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            String expected = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";
            CompletableFuture<String> response = new CompletableFuture<>();
            Buffer assembled = Buffer.buffer();
            front.handler(bytes -> {
                assembled.appendBuffer(bytes);
                if (assembled.length() >= expected.length()) {
                    response.complete(assembled.toString());
                }
            });
            String request = "GET / HTTP/1.1\r\nHost: localhost\r\nX-Forwarded-For: 192.0.2.99\r\n\r\n";
            front.write(request);
            Received first = takeBytes(request.length());
            assertEquals(tls ? secure.actualPort() : plain.actualPort(), first.socket().localAddress().port());
            assertEquals(front.localAddress(), first.peer());
            assertEquals(request, first.bytes().toString());
            first.socket().write(expected.substring(0, 20));
            first.socket().write(expected.substring(20));
            assertEquals(expected, response.get(5, TimeUnit.SECONDS));
            front.close();
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(first.socket().remoteAddress(),
                    peers.resolve(first.socket().remoteAddress(), first.socket().localAddress())));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            certificate.delete();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"front", "back", "reset", "stop"})
    void sniRoutePinAndPeerShareCleanupWithoutAffectingAnotherConnection(String closeSide) throws Exception {
        NetServer plain = backend();
        NetServer secure = backend();
        NetServer routed = backend();
        int[] ports = FreePorts.anyInterfacePorts(2);
        int port = ports[0];
        int extra = ports[1];
        startProxy(plain.actualPort(), secure.actualPort(), port, extra);
        proxy.boundAwsHttpsPort().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        proxy.routeServerNames(p -> true, (p, name, aliases) ->
                new TlsProxyServer.ServerNameTarget(routed.actualPort(), "route-one"));
        try (Socket front = new Socket("127.0.0.1", extra);
             Socket other = new Socket("127.0.0.1", port)) {
            front.getOutputStream().write(TlsClientHelloTest.clientHello("example.test").getBytes());
            Received first = take();
            assertEquals(routed.actualPort(), first.socket().localAddress().port());
            SocketAddress remote = first.socket().remoteAddress();
            SocketAddress local = first.socket().localAddress();
            TlsProxyServer.PinnedRoute pin = proxy.pinnedRoute(local.port(), remote);
            assertNotNull(pin);
            assertEquals("route-one", pin.routeId());
            assertEquals(SocketAddress.inetSocketAddress(front.getLocalPort(), "127.0.0.1"), first.peer());
            other.getOutputStream().write('G');
            Received second = take();
            switch (closeSide) {
                case "front" -> front.close();
                case "back" -> first.socket().close();
                case "reset" -> {
                    front.setSoLinger(true, 0);
                    front.close();
                }
                case "stop" -> proxy.stop();
                default -> throw new IllegalArgumentException(closeSide);
            }
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                assertNull(proxy.pinnedRoute(local.port(), remote));
                assertEquals(remote, peers.resolve(remote, local));
            });
            if (!closeSide.equals("stop")) {
                assertEquals(second.peer(), peers.resolve(second.socket().remoteAddress(), second.socket().localAddress()));
            }
            proxy.stop();
            assertEquals(second.socket().remoteAddress(),
                    peers.resolve(second.socket().remoteAddress(), second.socket().localAddress()));
        }
    }

    @Test
    void slowReceiverGetsTheWholeResponseWhenTheBackendCloses() throws Exception {
        NetServer backend = backend();
        int port = startProxy(backend.actualPort(), backend.actualPort(), 0);
        byte[] response = new byte[4 * 1024 * 1024];
        Arrays.fill(response, (byte) 'r');
        try (Socket front = new Socket()) {
            front.setReceiveBufferSize(16 * 1024);
            front.connect(new InetSocketAddress("127.0.0.1", port));
            front.setSoTimeout(5000);
            front.getOutputStream().write('G');
            Received first = take();
            CompletableFuture<Void> closed = first.socket().write(Buffer.buffer(response))
                    .compose(ignored -> first.socket().close()).toCompletionStage().toCompletableFuture();
            assertArrayEquals(response, front.getInputStream().readAllBytes());
            closed.get(5, TimeUnit.SECONDS);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertEquals(first.socket().remoteAddress(),
                    peers.resolve(first.socket().remoteAddress(), first.socket().localAddress())));
        }
    }

    private static boolean binds(Socket socket, String address) {
        try {
            socket.bind(new InetSocketAddress(address, 0));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private NetServer backend() throws Exception {
        NetServer server = vertx.createNetServer().connectHandler(socket -> socket.handler(bytes ->
                received.add(new Received(socket, peers.resolve(socket.remoteAddress(), socket.localAddress()), bytes))));
        server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        backends.add(server);
        return server;
    }

    private Received take() throws Exception {
        Received result = received.poll(5, TimeUnit.SECONDS);
        assertNotNull(result, "backend must receive the forwarded bytes");
        assertTrue(result.bytes().length() > 0);
        return result;
    }

    private Received takeBytes(int length) throws Exception {
        Received first = take();
        Buffer bytes = first.bytes().copy();
        while (bytes.length() < length) {
            Received next = take();
            assertEquals(first.socket(), next.socket());
            assertEquals(first.peer(), next.peer());
            bytes.appendBuffer(next.bytes());
        }
        return new Received(first.socket(), first.peer(), bytes);
    }

    private int startProxy(int plain, int secure, int extra) throws Exception {
        for (int attempt = 0; ; attempt++) {
            int port = FreePorts.anyInterfacePort();
            try {
                return startProxy(plain, secure, port, extra);
            } catch (IllegalStateException failure) {
                if (!(failure.getCause() instanceof BindException) || attempt == 2) {
                    throw failure;
                }
                // Another socket can claim the port between the probe and the proxy's bind.
            }
        }
    }

    private int startProxy(int plain, int secure, int port, int extra) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().awsHttpsPort()).thenReturn(extra);
        when(config.port()).thenReturn(port);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        proxy = new TlsProxyServer(vertx, config, "127.0.0.1", plain, secure, peers);
        return port;
    }
}
