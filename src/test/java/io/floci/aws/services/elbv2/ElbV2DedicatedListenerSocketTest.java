package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.Pem;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TlsTrust;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.parsetools.RecordParser;
import org.bouncycastle.asn1.x500.X500Name;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A listener's own socket, which its load balancer's node relays forward to: it serves that listener alone, whatever
 * other listeners share its port on Floci's address.
 */
@ResourceLock(ParallelLocks.PORTS)
class ElbV2DedicatedListenerSocketTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final byte TLS_HANDSHAKE_RECORD = 0x16;

    private Vertx vertx;
    private ElbV2DataPlane plane;
    private int sharedPort;

    @BeforeEach
    void setUp() throws IOException {
        vertx = Vertx.vertx();
        plane = new ElbV2DataPlane(new ProxyPeerAddresses());
        plane.vertx = vertx;
        plane.config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(plane.config.services().elbv2().mock()).thenReturn(false);
        when(plane.config.services().elbv2().backendKeepAliveTimeoutSeconds()).thenReturn(60);
        when(plane.config.port()).thenReturn(4566);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
        when(plane.tlsProxyServer.reservesPort(anyInt())).thenReturn(false);
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.healthChecker = mock(ElbV2HealthChecker.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        plane.drains = new ElbV2TargetDrains(vertx);
        plane.init();
        sharedPort = FreePorts.anyInterfacePort();
    }

    @AfterEach
    void tearDown() throws Exception {
        plane.shutdown();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void anHttpListenersOwnSocketServesItWhateverTheHostHeader() throws Exception {
        Listener a = listener("a", "HTTP");
        Listener b = listener("b", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        publishRuntime(plane, b, REGION, null, List.of(fixedResponse(b, "from b")));

        int portA = plane.dedicatedPort(a.getListenerArn(), port -> false);
        int portB = plane.dedicatedPort(b.getListenerArn(), port -> false);

        assertNotEquals(portA, portB);
        assertTrue(httpGet(portA, "unrelated.example").endsWith("from a"));
        assertTrue(httpGet(portB, "unrelated.example").endsWith("from b"));
        assertEquals(portA, plane.dedicatedPort(a.getListenerArn(), port -> false));
    }

    @Test
    void aTcpListenerParkedOnTheSharedPortIsRelayedThroughItsOwnSocket() throws Exception {
        Listener a = listener("a", "TCP");
        Listener b = listener("b", "TCP");
        publishRuntime(plane, a, REGION, null, List.of(forward(a, targetGroup("tg-a", target("A")))));
        publishRuntime(plane, b, REGION, null, List.of(forward(b, targetGroup("tg-b", target("B")))));

        assertEquals("A", readGreeting(plane.dedicatedPort(a.getListenerArn(), port -> false)));
        assertEquals("B", readGreeting(plane.dedicatedPort(b.getListenerArn(), port -> false)));
    }

    @Test
    void tlsSocketsKeepTheirOwnTargetsWhenASharedTcpListenerLeaves() throws Exception {
        String host = "stream.example.test";
        CertificateMaterial cert = material("stream", certificate(host));
        SSLContext trust = TlsTrust.trusting(Pem.parseCertificate(cert.certificateBody()));
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(cert.arn()))).thenReturn(cert);
        Listener shared = listener("shared", "TCP");
        publishRuntime(plane, shared, REGION, null, List.of(forward(shared, targetGroup("plain", target("plain")))));
        List<Listener> nodes = List.of(listener("alpha", "TLS"), listener("beta", "TLS"));
        for (int i = 0; i < nodes.size(); i++) {
            Listener node = nodes.get(i);
            when(plane.elbV2Service.hasNetworkNodes(REGION, node.getLoadBalancerArn())).thenReturn(true);
            node.setDefaultCertificate(cert.arn());
            String greeting = node.getLoadBalancerArn();
            TargetGroup group = targetGroup("stream-" + i, target(greeting));
            publishRuntime(plane, node, REGION, null, List.of(forward(node, group)));
        }
        await().untilAsserted(() -> assertEquals("plain", readGreeting(sharedPort)));
        removeRuntime(plane, shared.getListenerArn(), sharedPort);
        assertRefused(sharedPort);
        for (Listener node : nodes) {
            int port = plane.dedicatedPort(node.getListenerArn(), candidate -> false);
            try (SSLSocket socket = ElbV2TlsReadiness.openTlsConnection(trust, host, port, 5000, "HTTPS")) {
                assertEquals(node.getLoadBalancerArn(),
                        new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void aTlsListenerReachesATlsTargetWhoseCertificateIsNotValid() throws Exception {
        CertificateGenerator generator = new CertificateGenerator();
        KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        X500Name name = new X500Name("CN=other.example.test");
        X509Certificate expired = generator.signCertificate(name, keys.getPublic(), name, keys.getPrivate(),
                List.of("other.example.test"), false, CertificateGenerator.LeafUsage.SERVER, -1);
        assertThrows(CertificateExpiredException.class, expired::checkValidity);
        NetServerOptions options = ElbV2TlsTargets.serving(new NetServerOptions(),
                generator.toPem(expired), generator.toPem(keys.getPrivate()));
        int targetPort = listen(options, socket ->
                socket.handler(RecordParser.newFixed(4, bytes -> socket.end(Buffer.buffer("echo ").appendBuffer(bytes)))));

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            client.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
            assertEquals("echo ping", new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aTlsTargetThatSpeaksFirstLosesNothing() throws Exception {
        String greeting = "0123456789abcdef".repeat(16 * 1024);
        int targetPort = listen(tlsTarget(),
                socket -> socket.end(Buffer.buffer(greeting)));

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            assertEquals(greeting, new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aFailedTargetHandshakeClosesTheClientAndNeverFallsBackToPlaintext() throws Exception {
        List<Buffer> connections = new CopyOnWriteArrayList<>();
        int targetPort = listen(new NetServerOptions(), socket -> {
            Buffer received = Buffer.buffer();
            connections.add(received);
            socket.handler(bytes -> {
                received.appendBuffer(bytes);
                socket.write("not a TLS server");
            });
        });

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            client.getOutputStream().write("payload".getBytes(StandardCharsets.UTF_8));
            assertEquals(-1, client.getInputStream().read());
        } catch (SocketException reset) {
            // Closing a socket that still holds the unread payload may reset it: the client is closed all the same.
            assertFalse(reset instanceof ConnectException, reset::toString);
        }

        assertEquals(1, connections.size());
        Buffer received = connections.getFirst();
        assertEquals(TLS_HANDSHAKE_RECORD, received.getByte(0));
        assertFalse(received.toString(StandardCharsets.ISO_8859_1).contains("payload"));
    }

    @Test
    void aClientThatLeavesClosesItsTlsTargetConnection() throws Exception {
        CompletableFuture<Void> targetClosed = new CompletableFuture<>();
        int targetPort = listen(tlsTarget(), socket -> {
            socket.closeHandler(targetClosed::complete);
            socket.write("ready");
        });

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            assertEquals("ready", new String(client.getInputStream().readNBytes(5), StandardCharsets.UTF_8));
        }

        targetClosed.get(10, TimeUnit.SECONDS);
    }

    @Test
    void anHttpsListenersOwnSocketServesItsCertificateAndTheNextOneItIsGiven() throws Exception {
        CertificateGenerator.GeneratedCertificate first = certificate("first.example.test");
        CertificateGenerator.GeneratedCertificate second = certificate("second.example.test");
        Listener a = listener("a", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/first");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION),
                eq("arn:aws:acm:us-east-1:000000000000:certificate/first")))
                .thenReturn(material("first", first));
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION),
                eq("arn:aws:acm:us-east-1:000000000000:certificate/second")))
                .thenReturn(material("second", second));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "secure")));

        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);
        assertEquals(Pem.parseCertificate(first.certificatePem()), serverCertificate(port, "first.example.test"));

        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/second");
        publishRuntime(plane, a, REGION, sharedPort, List.of(fixedResponse(a, "secure")));

        assertEquals(Pem.parseCertificate(second.certificatePem()), serverCertificate(port, "second.example.test"));
        assertEquals(port, plane.dedicatedPort(a.getListenerArn(), candidate -> false));
    }

    @Test
    void anHttpsListenersOwnSocketNegotiatesHttp2() throws Exception {
        String certificateArn = "arn:aws:acm:us-east-1:000000000000:certificate/first";
        Listener a = listener("a", "HTTPS");
        a.setDefaultCertificate(certificateArn);
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(certificateArn)))
                .thenReturn(material("first", certificate("first.example.test")));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "secure")));

        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        try (SSLSocket socket = handshake(port, "first.example.test", "h2", "http/1.1")) {
            assertEquals("h2", socket.getApplicationProtocol());
        }
        try (SSLSocket socket = handshake(port, "first.example.test", "http/1.1")) {
            assertEquals("http/1.1", socket.getApplicationProtocol());
        }
    }

    @Test
    void aListenerThatChangesProtocolGetsANewSocketAndTheOldOneCloses() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(forward(a, targetGroup("tg-a", target("A")))));
        int httpPort = plane.dedicatedPort(a.getListenerArn(), port -> false);

        a.setProtocol("TCP");
        publishRuntime(plane, a, REGION, sharedPort, List.of(forward(a, targetGroup("tg-a", target("A")))));
        int tcpPort = plane.dedicatedPort(a.getListenerArn(), port -> false);

        assertNotEquals(httpPort, tcpPort);
        assertEquals("A", readGreeting(tcpPort));
        assertRefused(httpPort);
    }

    @Test
    void aDeletedListenersSocketClosesAndItHasNoneAfter() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        removeRuntime(plane, a.getListenerArn(), sharedPort);

        assertRefused(port);
        assertEquals(-1, plane.dedicatedPort(a.getListenerArn(), candidate -> false));
    }

    @Test
    void aPortARelayStillForwardsToIsPassedOver() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        List<Integer> offered = new ArrayList<>();

        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> {
            offered.add(candidate);
            return offered.size() == 1;
        });

        assertEquals(2, offered.size());
        assertNotEquals(offered.get(0), offered.get(1));
        assertEquals(offered.get(1), port);
        assertTrue(httpGet(port, "any").endsWith("from a"));
    }

    @Test
    void aResetClosesEveryListenersOwnSocket() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        plane.clear();

        assertRefused(port);
    }

    @Test
    void aListenerWithNoBindingHasNoSocket() {
        assertEquals(-1, plane.dedicatedPort("arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/"
                + "none/1/2", port -> false));
    }

    private Listener listener(String name, String protocol) {
        String lbArn = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":loadbalancer/net/" + name + "/1";
        LoadBalancer lb = new LoadBalancer();
        lb.setLoadBalancerArn(lbArn);
        lb.setDnsName(name + "-1.elb.localhost.floci.io");
        when(plane.elbV2Service.getLoadBalancer(REGION, lbArn)).thenReturn(lb);
        Listener listener = new Listener();
        listener.setListenerArn("arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":listener/net/" + name
                + "/1/" + name);
        listener.setLoadBalancerArn(lbArn);
        listener.setPort(sharedPort);
        listener.setProtocol(protocol);
        return listener;
    }

    private static Rule fixedResponse(Listener listener, String body) {
        Action action = new Action();
        action.setType("fixed-response");
        action.setFixedResponseStatusCode("200");
        action.setFixedResponseMessageBody(body);
        return defaultRule(listener, action);
    }

    private static Rule forward(Listener listener, TargetGroup targetGroup) {
        Action action = new Action();
        action.setType("forward");
        action.setTargetGroupArn(targetGroup.getTargetGroupArn());
        return defaultRule(listener, action);
    }

    private static Rule defaultRule(Listener listener, Action action) {
        Rule rule = new Rule();
        rule.setRuleArn(listener.getListenerArn().replace(":listener/", ":listener-rule/") + "/default");
        rule.setListenerArn(listener.getListenerArn());
        rule.setPriority("default");
        rule.setDefault(true);
        rule.setActions(List.of(action));
        rule.setConditions(List.of());
        return rule;
    }

    private TargetGroup targetGroup(String name, int targetPort) {
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn("arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":targetgroup/" + name + "/1");
        group.setTargetType("ip");
        group.setProtocol("TCP");
        group.setPort(targetPort);
        TargetDescription target = new TargetDescription();
        target.setId("127.0.0.1");
        target.setPort(targetPort);
        group.setTargets(List.of(target));
        when(plane.elbV2Service.getTargetGroup(REGION, group.getTargetGroupArn())).thenReturn(group);
        return group;
    }

    /** A target that greets each connection with {@code greeting} and closes it. */
    private int target(String greeting) throws Exception {
        return listen(new NetServerOptions(), socket -> socket.end(Buffer.buffer(greeting)));
    }

    /** A client of a new NLB TLS listener that forwards to a TLS target group with a target on {@code targetPort}. */
    private SSLSocket connectThroughTlsListener(int targetPort) throws Exception {
        String host = "secure.example.test";
        CertificateMaterial cert = material("secure", certificate(host));
        Listener node = listener("secure", "TLS");
        node.setDefaultCertificate(cert.arn());
        when(plane.elbV2Service.hasNetworkNodes(REGION, node.getLoadBalancerArn())).thenReturn(true);
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(cert.arn()))).thenReturn(cert);
        TargetGroup group = targetGroup("encrypted", targetPort);
        group.setProtocol("TLS");
        publishRuntime(plane, node, REGION, null, List.of(forward(node, group)));
        int port = plane.dedicatedPort(node.getListenerArn(), candidate -> false);
        SSLContext trust = TlsTrust.trusting(Pem.parseCertificate(cert.certificateBody()));
        return ElbV2TlsReadiness.openTlsConnection(trust, host, port, 5000, "HTTPS");
    }

    private static NetServerOptions tlsTarget() {
        NetServerOptions options = new NetServerOptions();
        ElbV2TlsTargets.selfSigned(options, "target.example.test");
        return options;
    }

    private int listen(NetServerOptions options, Handler<NetSocket> onConnect) throws Exception {
        NetServer server = vertx.createNetServer(options
                .setHost(InetAddress.getLoopbackAddress().getHostAddress()).setPort(0));
        server.connectHandler(onConnect);
        return server.listen().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
    }

    private static String readGreeting(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String httpGet(int port, String host) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET / HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The socket closes on its event loop, a moment after the call that closes it returns. */
    private static void assertRefused(int port) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertThrows(ConnectException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            }
        }));
    }

    private static X509Certificate serverCertificate(int port, String serverName) throws Exception {
        try (SSLSocket socket = handshake(port, serverName)) {
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        }
    }

    /** A TLS connection for {@code serverName} whose client offers {@code protocols} with ALPN. */
    private static SSLSocket handshake(int port, String serverName, String... protocols) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new TrustingManager()}, null);
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(serverName)));
            parameters.setApplicationProtocols(protocols);
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private static CertificateGenerator.GeneratedCertificate certificate(String host) {
        return new CertificateGenerator().generateSelfSignedCertificate(host, List.of(), KeyAlgorithm.RSA_2048);
    }

    private static CertificateMaterial material(String name, CertificateGenerator.GeneratedCertificate pair) {
        return new CertificateMaterial("arn:aws:acm:us-east-1:000000000000:certificate/" + name,
                pair.certificatePem(), pair.privateKeyPem(), null);
    }

    /** Trusts the listener's self-signed certificate, which is what the test reads back. */
    private static final class TrustingManager implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
