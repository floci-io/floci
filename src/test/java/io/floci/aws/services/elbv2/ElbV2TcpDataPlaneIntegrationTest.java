package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.Pem;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.FixedResponseActionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.InvalidConfigurationRequestException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Listener;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ListenerAttribute;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthStateEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.net.BindException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AlbFixtures.deregisterTarget;
import static io.floci.aws.testing.AlbFixtures.modifyTargetGroupAttribute;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.setDeregistrationDelay;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2TcpDataPlaneIntegrationTest {

    @Inject
    Vertx vertx;

    @Inject
    ElbV2DataPlane dataPlane;

    @Inject
    ElbV2HealthChecker healthChecker;

    @Inject
    ElbV2Service service;

    @TestHTTPResource
    URI endpoint;

    private ElasticLoadBalancingV2Client client;
    private NetServer backend;
    private HttpServer healthBackend;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;
    private int listenerPort;

    @BeforeEach
    void createTcpListenerWithHealthyTarget() throws Exception {
        backend = vertx.createNetServer()
                .connectHandler(socket -> socket.handler(socket::write))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        healthBackend = vertx.createHttpServer()
                .requestHandler(request -> request.response().end("healthy"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        client = ElasticLoadBalancingV2Client.builder()
                .endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();

        loadBalancerArn = client.createLoadBalancer(request -> request
                .name("tcp-regression-nlb")
                .type(LoadBalancerTypeEnum.NETWORK)
                .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000")))
                .loadBalancers().getFirst().loadBalancerArn();
        targetGroupArn = client.createTargetGroup(request -> request
                .name("tcp-regression-tg")
                .protocol(ProtocolEnum.TCP)
                .port(backend.actualPort())
                .vpcId(Ec2Service.defaultVpcId("us-east-1", "000000000000"))
                .targetType(TargetTypeEnum.IP)
                .healthCheckProtocol(ProtocolEnum.HTTP)
                .healthCheckPort(Integer.toString(healthBackend.actualPort()))
                .healthCheckIntervalSeconds(5)
                .healthyThresholdCount(2))
                .targetGroups().getFirst().targetGroupArn();
        // A deregistered target leaves at once unless a test sets a deregistration delay.
        setDeregistrationDelay(targetGroupArn, 0);
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());

        awaitHealthyTargets(1);

        try (ServerSocket reservation = new ServerSocket(0)) {
            listenerPort = reservation.getLocalPort();
        }
        listenerArn = client.createListener(request -> request
                .loadBalancerArn(loadBalancerArn)
                .protocol(ProtocolEnum.TCP)
                .port(listenerPort)
                .defaultActions(Action.builder().type(ActionTypeEnum.FORWARD)
                        .targetGroupArn(targetGroupArn).build()))
                .listeners().getFirst().listenerArn();
        await().atMost(Duration.ofSeconds(5)).ignoreException(ConnectException.class).untilAsserted(() -> {
            try (Socket socket = connect(listenerPort)) {
                assertEquals(listenerPort, socket.getPort());
            }
        });
    }

    private void awaitHealthyTargets(int count) {
        completeInitialHealthChecks(count);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertEquals(
                Collections.nCopies(count, TargetHealthStateEnum.HEALTHY), targetStates()));
    }

    private void completeInitialHealthChecks(int expectedTargets) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            List<TargetHealthDescription> descriptions = health();
            assertEquals(expectedTargets, descriptions.size());
            assertTrue(descriptions.stream().allMatch(description ->
                    description.targetHealth().state() == TargetHealthStateEnum.HEALTHY
                            || "Elb.InitialHealthChecking".equals(description.targetHealth().reasonAsString())));
        });
        // Keep the real network probes and threshold, without waiting for the periodic timer.
        healthChecker.probeAll(targetGroupArn, service.getTargetGroup("us-east-1", targetGroupArn));
    }

    @AfterEach
    void cleanup() {
        assertAll("Clean up every TCP fixture resource even if another cleanup fails",
                () -> {
                    if (client != null && listenerArn != null) {
                        client.deleteListener(request -> request.listenerArn(listenerArn));
                    }
                },
                () -> {
                    if (client != null && loadBalancerArn != null) {
                        client.deleteLoadBalancer(request -> request.loadBalancerArn(loadBalancerArn));
                    }
                },
                () -> {
                    if (client != null && targetGroupArn != null) {
                        client.deleteTargetGroup(request -> request.targetGroupArn(targetGroupArn));
                    }
                },
                () -> {
                    if (backend != null) {
                        backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    }
                },
                () -> {
                    if (healthBackend != null) {
                        healthBackend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    }
                },
                () -> {
                    if (client != null) {
                        client.close();
                    }
                });
    }

    @Test
    void tcpListenerRelaysBinaryBytesWithoutInterpretingHttp() throws Exception {
        // PostgreSQL SSLRequest: valid TCP payload, not an HTTP request.
        byte[] payload = {0, 0, 0, 8, 4, (byte) 0xd2, 0x16, 0x2f};
        try (Socket direct = connect(backend.actualPort())) {
            assertEcho(direct, payload);
        }
        try (Socket socket = connect(listenerPort)) {
            assertEcho(socket, payload);
            assertEcho(socket, new byte[]{(byte) 0xff, 0, 1, 2, 13, 10, (byte) 0x80, 42});
            byte[] larger = new byte[64 * 1024];
            for (int index = 0; index < larger.length; index++) {
                larger[index] = (byte) index;
            }
            assertEcho(socket, larger);
        }
    }

    @Test
    void tcpListenerPassesTlsThroughToTarget() throws Exception {
        NetServerOptions options = new NetServerOptions();
        CertificateGenerator.GeneratedCertificate certificate = ElbV2TlsTargets.selfSigned(options, "localhost");
        replaceBackend(options, socket -> socket.handler(socket::write));
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("target", Pem.parseCertificate(certificate.certificatePem()));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", listenerPort), 2000);
            socket.setSoTimeout(5000);
            socket.startHandshake();
            assertEquals(Pem.parseCertificate(certificate.certificatePem()),
                    socket.getSession().getPeerCertificates()[0]);
            assertEcho(socket, new byte[]{0, 1, (byte) 0xff, 13, 10});
        }
    }

    @Test
    void tcpListenerRelaysServerGreetingBeforeClientSendsBytes() throws Exception {
        byte[] greeting = {0, 5, 42, (byte) 0xff};
        replaceBackendWithGreeting(greeting);
        try (Socket socket = connect(listenerPort)) {
            assertGreetingAndEcho(socket, greeting, new byte[]{1, 2, 3});
        }
    }

    @Test
    void replacingBackendDoesNotRequireItsOccupiedPort() throws Exception {
        NetServer original = backend;
        int oldPort = original.actualPort();
        byte[] greeting = {7, 19, 31, (byte) 0xff};
        NetServer retainedBackend = mock(NetServer.class);
        try {
            backend = retainedBackend;
            when(backend.actualPort()).thenReturn(oldPort);
            when(backend.close()).thenReturn(Future.succeededFuture());
            replaceBackendWithGreeting(greeting);
            assertEquals(oldPort, original.actualPort());
            assertNotEquals(oldPort, backend.actualPort());
            assertEquals(List.of(backend.actualPort()),
                    health().stream().map(target -> target.target().port()).toList());
            try (Socket socket = connect(oldPort)) {
                assertEcho(socket, new byte[]{1, 2, 3});
            }
            try (Socket socket = connect(listenerPort)) {
                assertGreetingAndEcho(socket, greeting, new byte[]{0, 42, (byte) 0xff});
            }
        } finally {
            if (backend == retainedBackend) {
                backend = original;
            }
            original.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void tcpListenerClosesConnectionWhenNoTargetsAreRegistered() throws Exception {
        deregisterTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        try (Socket socket = connect(listenerPort)) {
            assertEquals(-1, socket.getInputStream().read());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDrainingTcpTargetGetsNoNewConnectionsAndLosesItsOpenOnesOnlyWithConnectionTermination(boolean termination)
            throws Exception {
        setDeregistrationDelay(targetGroupArn, 2);
        modifyTargetGroupAttribute(targetGroupArn, "deregistration_delay.connection_termination.enabled",
                String.valueOf(termination));
        try (Socket established = connect(listenerPort)) {
            assertOnlyNewConnectionsRefusedAfter(established, () -> {
                deregisterTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
                assertEquals(List.of(TargetHealthStateEnum.DRAINING), targetStates());
            });

            await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> assertEquals(List.of(), targetStates()));
            if (termination) {
                assertEquals(-1, established.getInputStream().read());
            } else {
                assertEcho(established, new byte[]{6, 7, 8});
            }
        }
    }

    @Test
    void tcpListenerClosesConnectionWhenTargetRefusesConnection() throws Exception {
        backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        backend = null;
        try (Socket socket = connect(listenerPort)) {
            assertEquals(-1, socket.getInputStream().read());
        }
    }

    @Test
    void modifyingTcpListenerPortReleasesOldPortAndServesNewPort() throws Exception {
        int oldPort = listenerPort;
        try (ServerSocket reservation = new ServerSocket(0)) {
            listenerPort = reservation.getLocalPort();
        }
        client.modifyListener(request -> request.listenerArn(listenerArn).port(listenerPort));
        await().atMost(Duration.ofSeconds(5)).ignoreException(ConnectException.class).untilAsserted(() -> {
            try (Socket socket = connect(listenerPort)) {
                assertEcho(socket, new byte[]{0, 7, (byte) 0xff});
            }
        });
        assertPortReleased(oldPort);
    }

    @Test
    void deletingTcpListenerReleasesItsPort() {
        client.deleteListener(request -> request.listenerArn(listenerArn));
        listenerArn = null;
        assertPortReleased(listenerPort);
    }

    @ParameterizedTest
    @EnumSource(value = ProtocolEnum.class, names = {"TCP", "HTTP"})
    void secondListenerOnTcpPortRegistersWithoutTakingThePort(ProtocolEnum protocol) throws Exception {
        String otherLbArn = client.createLoadBalancer(request -> request.name("tcp-regression-other")
                .type(protocol == ProtocolEnum.TCP ? LoadBalancerTypeEnum.NETWORK : LoadBalancerTypeEnum.APPLICATION)
                .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                        Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")))
                .loadBalancers().getFirst().loadBalancerArn();
        try {
            Action action = protocol == ProtocolEnum.TCP
                    ? Action.builder().type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroupArn).build()
                    : Action.builder().type(ActionTypeEnum.FIXED_RESPONSE).fixedResponseConfig(
                            FixedResponseActionConfig.builder().statusCode("200").contentType("text/plain").build()).build();
            Listener created = client.createListener(request -> request.loadBalancerArn(otherLbArn)
                    .protocol(protocol).port(listenerPort).defaultActions(action))
                    .listeners().getFirst();
            assertEquals(otherLbArn, created.loadBalancerArn());
            List<Listener> described = client.describeListeners(request -> request.loadBalancerArn(otherLbArn)).listeners();
            assertEquals(1, described.size());
            assertEquals(created.listenerArn(), described.getFirst().listenerArn());
            try (Socket socket = connect(listenerPort)) {
                assertEcho(socket, new byte[]{0, 8, 13, 10});
            }
        } finally {
            client.deleteLoadBalancer(request -> request.loadBalancerArn(otherLbArn));
        }
    }

    @Test
    void parkedListenerServesThePortOnceTheTcpListenerIsDeleted() throws Exception {
        LoadBalancer other = client.createLoadBalancer(
                request -> request.name("tcp-regression-parked")
                        .type(LoadBalancerTypeEnum.APPLICATION)
                        .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                                Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")))
                .loadBalancers().getFirst();
        try {
            client.createListener(request -> request.loadBalancerArn(other.loadBalancerArn())
                    .protocol(ProtocolEnum.HTTP).port(listenerPort)
                    .defaultActions(Action.builder().type(ActionTypeEnum.FIXED_RESPONSE).fixedResponseConfig(
                            FixedResponseActionConfig.builder().statusCode("200").contentType("text/plain")
                                    .messageBody("parked").build()).build()));
            try (Socket socket = connect(listenerPort)) {
                assertEcho(socket, new byte[]{0, 9, 13, 10});
            }

            client.deleteListener(request -> request.listenerArn(listenerArn));
            listenerArn = null;

            await().atMost(Duration.ofSeconds(5)).ignoreExceptions().untilAsserted(() -> {
                try (Socket socket = connect(listenerPort)) {
                    socket.setSoTimeout(2000);
                    socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + other.dnsName()
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                    assertTrue(response.startsWith("HTTP/1.1 200"), response);
                    assertTrue(response.endsWith("parked"), response);
                }
            });
        } finally {
            client.deleteLoadBalancer(request -> request.loadBalancerArn(other.loadBalancerArn()));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProtocolEnum.class, names = {"TCP", "HTTP"})
    void listenerStartsAfterExternalPortOwnerReleasesIt(ProtocolEnum protocol) throws Exception {
        LoadBalancer other = client.createLoadBalancer(request -> request.name("tcp-regression-occupied")
                .type(protocol == ProtocolEnum.TCP ? LoadBalancerTypeEnum.NETWORK : LoadBalancerTypeEnum.APPLICATION)
                .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                        Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")))
                .loadBalancers().getFirst();
        try (ServerSocket occupied = new ServerSocket(0)) {
            int port = occupied.getLocalPort();
            Action action = protocol == ProtocolEnum.TCP
                    ? Action.builder().type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroupArn).build()
                    : Action.builder().type(ActionTypeEnum.FIXED_RESPONSE).fixedResponseConfig(
                            FixedResponseActionConfig.builder().statusCode("200").contentType("text/plain")
                                    .messageBody("recovered").build()).build();
            Listener created = LogCapture.awaitRecord(ElbV2DataPlane.class, Duration.ofSeconds(5),
                    record -> record.getMessage().contains("listener port failed to start")
                            && record.getParameters() != null
                            && Arrays.asList(record.getParameters()).contains(Integer.toString(port)),
                    () -> client.createListener(request -> request.loadBalancerArn(other.loadBalancerArn())
                            .protocol(protocol).port(port).defaultActions(action)).listeners().getFirst());
            assertEquals(created.listenerArn(), client.describeListeners(request -> request
                    .loadBalancerArn(other.loadBalancerArn())).listeners().getFirst().listenerArn());
            occupied.close();

            await().atMost(Duration.ofSeconds(5)).ignoreExceptions().untilAsserted(() -> {
                try (Socket socket = connect(port)) {
                    if (protocol == ProtocolEnum.TCP) {
                        assertEcho(socket, new byte[]{0, 9, 13, 10});
                    } else {
                        socket.setSoTimeout(2000);
                        socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + other.dnsName()
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                        assertTrue(response.startsWith("HTTP/1.1 200"), response);
                        assertTrue(response.endsWith("recovered"), response);
                    }
                }
            });
        } finally {
            client.deleteLoadBalancer(request -> request.loadBalancerArn(other.loadBalancerArn()));
        }
    }

    @Test
    void tcpConnectionsUseRoundRobinAndKeepTheirSelectedTarget() throws Exception {
        NetServer second = vertx.createNetServer().connectHandler(socket -> socket.handler(buffer -> {
            byte[] bytes = buffer.getBytes();
            for (int index = 0; index < bytes.length; index++) {
                bytes[index]++;
            }
            socket.write(Buffer.buffer(bytes));
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            registerTarget(targetGroupArn, "127.0.0.1", second.actualPort());
            awaitHealthyTargets(2);
            Set<Integer> replies = new HashSet<>();
            for (int index = 0; index < 2; index++) {
                try (Socket socket = connect(listenerPort)) {
                    socket.getOutputStream().write(42);
                    int reply = socket.getInputStream().read();
                    replies.add(reply);
                    socket.getOutputStream().write(42);
                    assertEquals(reply, socket.getInputStream().read(), "A connection must keep its selected target");
                }
            }
            assertEquals(Set.of(42, 43), replies);
        } finally {
            assertAll("Deregister and close the second TCP target",
                    () -> deregisterTarget(targetGroupArn, "127.0.0.1", second.actualPort()),
                    () -> second.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void updatingForwardActionOnlyChangesNewTcpConnections() throws Exception {
        String emptyTgArn = client.createTargetGroup(request -> request.name("tcp-regression-empty")
                .protocol(ProtocolEnum.TCP).port(12345).vpcId(Ec2Service.defaultVpcId("us-east-1", "000000000000"))
                .targetType(TargetTypeEnum.IP)).targetGroups().getFirst().targetGroupArn();
        try {
            try (Socket established = connect(listenerPort)) {
                assertOnlyNewConnectionsRefusedAfter(established, () -> client.modifyListener(request -> request
                        .listenerArn(listenerArn).defaultActions(Action.builder().type(ActionTypeEnum.FORWARD)
                                .targetGroupArn(emptyTgArn).build())));
            }
        } finally {
            assertAll("Restore the listener and delete the temporary target group",
                    () -> client.modifyListener(request -> request.listenerArn(listenerArn).defaultActions(Action.builder()
                            .type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroupArn).build())),
                    () -> client.deleteTargetGroup(request -> request.targetGroupArn(emptyTgArn)));
        }
    }

    @Test
    void rejectsOutOfRangeTcpIdleTimeout() {
        InvalidConfigurationRequestException tooLow = assertThrows(InvalidConfigurationRequestException.class,
                () -> client.modifyListenerAttributes(request -> request.listenerArn(listenerArn)
                        .attributes(ListenerAttribute.builder().key("tcp.idle_timeout.seconds").value("1").build())));
        assertEquals("InvalidConfigurationRequest", tooLow.awsErrorDetails().errorCode());

        InvalidConfigurationRequestException tooHigh = assertThrows(InvalidConfigurationRequestException.class,
                () -> client.modifyListenerAttributes(request -> request.listenerArn(listenerArn)
                        .attributes(ListenerAttribute.builder().key("tcp.idle_timeout.seconds").value("6001").build())));
        assertEquals("InvalidConfigurationRequest", tooHigh.awsErrorDetails().errorCode());

        InvalidConfigurationRequestException nonNumeric = assertThrows(InvalidConfigurationRequestException.class,
                () -> client.modifyListenerAttributes(request -> request.listenerArn(listenerArn)
                        .attributes(ListenerAttribute.builder().key("tcp.idle_timeout.seconds").value("not-a-number").build())));
        assertEquals("InvalidConfigurationRequest", nonNumeric.awsErrorDetails().errorCode());
    }

    @Test
    void relayReadsConfiguredTcpIdleTimeout() {
        assertEquals(350_000L, dataPlane.tcpIdleTimeoutMillis(listenerArn, "us-east-1"));

        client.modifyListenerAttributes(request -> request.listenerArn(listenerArn)
                .attributes(ListenerAttribute.builder().key("tcp.idle_timeout.seconds").value("120").build()));
        assertEquals(120_000L, dataPlane.tcpIdleTimeoutMillis(listenerArn, "us-east-1"));
    }

    private void replaceBackend(NetServerOptions options, Handler<NetSocket> handler) throws Exception {
        int oldPort = backend.actualPort();
        backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        backend = vertx.createNetServer(options).connectHandler(handler);
        backend.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        deregisterTarget(targetGroupArn, "127.0.0.1", oldPort);
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        awaitHealthyTargets(1);
    }

    private List<TargetHealthDescription> health() {
        return client.describeTargetHealth(request -> request.targetGroupArn(targetGroupArn)).targetHealthDescriptions();
    }

    private List<TargetHealthStateEnum> targetStates() {
        return health().stream().map(description -> description.targetHealth().state()).toList();
    }

    /**
     * Checks that {@code established} echoes, then makes {@code change}: a new connection then gets nothing, while
     * {@code established} still reaches its target and echoes.
     */
    private void assertOnlyNewConnectionsRefusedAfter(Socket established, Runnable change) throws IOException {
        assertEcho(established, new byte[]{0, 1, 2});
        change.run();
        try (Socket next = connect(listenerPort)) {
            assertEquals(-1, next.getInputStream().read());
        }
        assertEcho(established, new byte[]{3, 4, 5});
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(3000);
            return socket;
        } catch (IOException failure) {
            try {
                socket.close();
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private static void assertPortReleased(int port) {
        await().atMost(Duration.ofSeconds(5)).ignoreException(BindException.class).untilAsserted(() -> {
            assertThrows(ConnectException.class, () -> {
                try (Socket socket = connect(port)) {
                    assertEquals(port, socket.getPort());
                }
            });
            try (ServerSocket reservation = new ServerSocket()) {
                reservation.setReuseAddress(true);
                reservation.bind(new InetSocketAddress("0.0.0.0", port));
                assertEquals(port, reservation.getLocalPort());
            }
        });
    }

    private void replaceBackendWithGreeting(byte[] greeting) throws Exception {
        replaceBackend(new NetServerOptions(), socket -> {
            socket.write(Buffer.buffer(greeting));
            socket.handler(socket::write);
        });
    }

    private static void assertGreetingAndEcho(Socket socket, byte[] greeting, byte[] payload) throws IOException {
        assertArrayEquals(greeting, socket.getInputStream().readNBytes(greeting.length));
        assertEcho(socket, payload);
    }

    private static void assertEcho(Socket socket, byte[] payload) throws IOException {
        socket.getOutputStream().write(payload);
        socket.getOutputStream().flush();
        assertArrayEquals(payload, socket.getInputStream().readNBytes(payload.length),
                "TCP traffic must reach the echo target unchanged, without an HTTP response");
    }
}
