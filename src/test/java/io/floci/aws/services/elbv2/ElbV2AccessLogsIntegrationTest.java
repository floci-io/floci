package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.tls.TlsCipherSuiteNames;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static io.floci.aws.testing.AlbFixtures.awaitListenerSocket;
import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.exchange;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.floci.aws.testing.S3Listings.keys;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Access logs through a real listener socket, against the Application Load Balancers guide's "Access logs for your
 * Application Load Balancer" and the entries AWS writes for a forwarded and a fixed-response request.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2AccessLogsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261101/us-east-1/elasticloadbalancing/aws4_request";

    @Inject
    Vertx vertx;

    @Inject
    ElbV2AccessLogs accessLogs;

    @Inject
    AcmService acmService;

    private HttpServer backend;
    private int listenerPort;
    private String loadBalancerArn;
    private String targetGroupArn;
    private final List<String> listenerArns = new ArrayList<>();

    @BeforeEach
    void startBackend() throws Exception {
        backend = vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> {
                    if ("websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
                        request.toWebSocket().onSuccess(socket -> socket.textMessageHandler(socket::writeTextMessage));
                        return;
                    }
                    if ("/cut".equals(request.path())) {
                        // Promises more of the body than it sends, then drops the connection.
                        request.response().putHeader("Content-Length", "100").write("partial")
                                .onComplete(ignored -> request.connection().close());
                        return;
                    }
                    request.response().end("logged");
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("access-logs-lb");
        targetGroupArn = createTargetGroup("access-logs-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        listenerArns.add(createListener(loadBalancerArn, targetGroupArn, listenerPort));
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> given()
                .baseUri("http://127.0.0.1").port(listenerPort)
                .get("/").then().statusCode(200));
    }

    @AfterEach
    void stopBackend() throws Exception {
        listenerArns.forEach(listenerArn -> deleteListener(listenerArn));
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        backend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void enablingAccessLogsWritesTheTestFileAndAForwardedRequestIsDelivered() throws Exception {
        given().put("/alb-logs-forward").then().statusCode(200);
        enableAccessLogs("alb-logs-forward", "alb").then().statusCode(200);
        assertEquals(List.of("alb/AWSLogs/" + ACCOUNT + "/ELBAccessLogTestFile"),
                keys("alb-logs-forward", "alb/AWSLogs/" + ACCOUNT + "/ELBAccessLogTestFile"));

        String request = "GET /logged?x=1 HTTP/1.1\r\nHost: 127.0.0.1:" + listenerPort + "\r\n"
                + "User-Agent: access-log-test/1\r\nConnection: close\r\n\r\n";
        byte[] response = rawExchange(request);

        String folder = "alb/AWSLogs/" + ACCOUNT + "/elasticloadbalancing/us-east-1/";
        List<String> keys = delivered("alb-logs-forward", folder);
        String loadBalancerId = ElbV2AccessLogs.loadBalancerId(loadBalancerArn);
        assertTrue(keys.get(0).matches(folder + "(\\d{4})/(\\d{2})/(\\d{2})/" + ACCOUNT
                + "_elasticloadbalancing_us-east-1_" + loadBalancerId.replace('/', '.').replace(".", "\\.")
                + "_\\d{8}T\\d{4}Z_[0-9.]+_[0-9a-z]+\\.log\\.gz"), keys.get(0));
        List<List<String>> entries = entries("alb-logs-forward", keys.get(0));
        List<String> logged = entries.stream().filter(fields -> fields.get(13).equals("access-log-test/1"))
                .findFirst().orElseThrow();

        assertEquals(36, logged.size(), logged.toString());
        assertEquals("http", logged.get(0));
        assertTrue(logged.get(1).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z"), logged.get(1));
        assertEquals(loadBalancerId, logged.get(2));
        assertTrue(logged.get(3).matches("127\\.0\\.0\\.1:\\d+"), logged.get(3));
        assertEquals("127.0.0.1:" + backend.actualPort(), logged.get(4));
        for (int field = 5; field <= 7; field++) {
            assertTrue(logged.get(field).matches("\\d+\\.\\d{3}"), logged.toString());
        }
        assertEquals("200", logged.get(8));
        assertEquals("200", logged.get(9));
        assertEquals(String.valueOf(request.length()), logged.get(10));
        assertEquals(String.valueOf(response.length), logged.get(11));
        assertEquals("GET http://127.0.0.1:" + listenerPort + "/logged?x=1 HTTP/1.1", logged.get(12));
        assertEquals(List.of("-", "-"), logged.subList(14, 16));
        assertEquals(targetGroupArn, logged.get(16));
        assertTrue(logged.get(17).matches("Root=1-[0-9a-f]{8}-[0-9a-f]{24}"), logged.get(17));
        assertEquals(List.of("-", "-", "0"), logged.subList(18, 21));
        assertEquals("forward", logged.get(22));
        assertEquals(List.of("-", "-", "127.0.0.1:" + backend.actualPort(), "200", "-", "-"),
                logged.subList(23, 29));
        assertTrue(logged.get(29).matches("TID_[0-9a-f]{16}"), logged.get(29));
        assertEquals(List.of("-", "-", "-"), logged.subList(30, 33));
        // The node that handled the request, which also names the file.
        assertTrue(keys.get(0).contains("Z_" + logged.get(33) + "_"), logged.get(33));
        assertEquals(List.of("-", "-"), logged.subList(34, 36));
    }

    @Test
    void aFixedResponseIsLoggedWithoutATarget() throws Exception {
        int fixedPort = FreePorts.anyInterfacePort();
        listenerArns.add(given()
                .formParam("Action", "CreateListener")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Protocol", "HTTP")
                .formParam("Port", fixedPort)
                .formParam("DefaultActions.member.1.Type", "fixed-response")
                .formParam("DefaultActions.member.1.FixedResponseConfig.StatusCode", "418")
                .formParam("DefaultActions.member.1.FixedResponseConfig.ContentType", "text/plain")
                .formParam("DefaultActions.member.1.FixedResponseConfig.MessageBody", "teapot")
                .header("Authorization", AUTH)
                .post("/")
                .then().statusCode(200)
                .extract().path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn"));
        awaitListenerSocket(fixedPort);
        given().put("/alb-logs-fixed").then().statusCode(200);
        enableAccessLogs("alb-logs-fixed", "").then().statusCode(200);

        given().baseUri("http://127.0.0.1").port(fixedPort).header("User-Agent", "access-log-test/fixed")
                .get("/anything").then().statusCode(418);

        List<String> keys = delivered("alb-logs-fixed", "AWSLogs/" + ACCOUNT + "/elasticloadbalancing/");
        List<String> logged = entries("alb-logs-fixed", keys.get(0)).stream()
                .filter(fields -> fields.get(13).equals("access-log-test/fixed")).findFirst().orElseThrow();
        assertEquals("-", logged.get(4));
        assertEquals(List.of("-1", "-1", "-1", "418", "-"), logged.subList(5, 10));
        assertEquals("-", logged.get(16));
        // Answered by the load balancer itself, the request still has a trace ID.
        assertTrue(logged.get(17).matches("Root=1-[0-9a-f]{8}-[0-9a-f]{24}"), logged.get(17));
        assertEquals("0", logged.get(20));
        assertEquals("fixed-response", logged.get(22));
        assertEquals(List.of("-", "-", "-", "-"), logged.subList(23, 27));
    }

    @Test
    void anHttpsEntryNamesTheTlsSessionAndTheCertificatePresented() throws Exception {
        String host = "access-logs.elb.invalid";
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                host, List.of(), KeyAlgorithm.RSA_2048);
        Certificate certificate = acmService.importCertificate(pair.certificatePem(), pair.privateKeyPem(),
                null, null, Map.of(), "us-east-1");
        int httpsPort = FreePorts.anyInterfacePort();
        String httpsListenerArn = given()
                .formParam("Action", "CreateListener")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Protocol", "HTTPS")
                .formParam("Port", httpsPort)
                .formParam("SslPolicy", "ELBSecurityPolicy-TLS13-1-2-2021-06")
                .formParam("Certificates.member.1.CertificateArn", certificate.getArn())
                .formParam("DefaultActions.member.1.Type", "forward")
                .formParam("DefaultActions.member.1.TargetGroupArn", targetGroupArn)
                .header("Authorization", AUTH)
                .post("/")
                .then().statusCode(200)
                .extract().path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");
        try {
            ElbV2TlsReadiness.await(() -> {
                try (SSLSocket socket = ElbV2TlsReadiness.connect(
                        () -> openTlsConnection(host, httpsPort, pair.certificatePem()))) {
                    tlsExchange(socket, host, "/ready");
                }
            });
            given().put("/alb-logs-https").then().statusCode(200);
            enableAccessLogs("alb-logs-https", "").then().statusCode(200);

            SSLSession session = tlsExchange(host, httpsPort, pair.certificatePem(), "/tls");

            List<String> logged = entries("alb-logs-https",
                    delivered("alb-logs-https", "AWSLogs/" + ACCOUNT + "/elasticloadbalancing/").get(0)).stream()
                    .filter(fields -> fields.get(12).contains("/tls ")).findFirst().orElseThrow();
            assertEquals("https", logged.get(0));
            assertEquals("GET https://" + host + ":" + httpsPort + "/tls HTTP/1.1", logged.get(12));
            assertEquals(TlsCipherSuiteNames.openSsl(session.getCipherSuite()), logged.get(14));
            assertEquals(session.getProtocol(), logged.get(15));
            assertEquals(host, logged.get(18));
            assertEquals(certificate.getArn(), logged.get(19));
        } finally {
            deleteListener(httpsListenerArn);
            acmService.deleteCertificate(certificate.getArn(), "us-east-1");
        }
    }

    @Test
    void aWebSocketIsLoggedOnceItClosesWithTheBytesItCarried() throws Exception {
        given().put("/alb-logs-ws").then().statusCode(200);
        enableAccessLogs("alb-logs-ws", "").then().statusCode(200);
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = client.connect(new WebSocketConnectOptions()
                            .setHost("127.0.0.1").setPort(listenerPort).setURI("/socket"))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("a".repeat(1000), exchange(socket, "a".repeat(1000)));
            socket.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }

        List<String> logged = entries("alb-logs-ws",
                delivered("alb-logs-ws", "AWSLogs/" + ACCOUNT + "/elasticloadbalancing/").get(0)).get(0);
        assertEquals("ws", logged.get(0));
        assertEquals(List.of("101", "101"), logged.subList(8, 10));
        // The frames each way, beyond the handshake.
        assertTrue(Long.parseLong(logged.get(10)) > 1000, logged.get(10));
        assertTrue(Long.parseLong(logged.get(11)) > 1000, logged.get(11));
        assertEquals("GET http://127.0.0.1:" + listenerPort + "/socket HTTP/1.1", logged.get(12));
        assertEquals("127.0.0.1:" + backend.actualPort(), logged.get(4));
    }

    @Test
    void aResponseTheTargetCutsShortIsStillLogged() throws Exception {
        given().put("/alb-logs-cut").then().statusCode(200);
        enableAccessLogs("alb-logs-cut", "").then().statusCode(200);

        rawExchange("GET /cut HTTP/1.1\r\nHost: 127.0.0.1:" + listenerPort + "\r\n"
                + "User-Agent: access-log-cut/1\r\nConnection: close\r\n\r\n");

        String key = delivered("alb-logs-cut", "AWSLogs/" + ACCOUNT + "/elasticloadbalancing/").get(0);
        List<String> logged = entries("alb-logs-cut", key).stream()
                .filter(fields -> fields.get(13).equals("access-log-cut/1")).findFirst().orElseThrow();
        assertEquals(List.of("200", "200"), logged.subList(8, 10));
        assertEquals("GET http://127.0.0.1:" + listenerPort + "/cut HTTP/1.1", logged.get(12));
    }

    @Test
    void enablingAccessLogsOntoAMissingBucketIsRefusedAndChangesNothing() {
        enableAccessLogs("alb-logs-no-such-bucket", "")
                .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidConfigurationRequest"))
                .body("ErrorResponse.Error.Message",
                        equalTo("Access Denied for bucket: alb-logs-no-such-bucket. Please check S3bucket permission"));
        assertAccessLogsOff();
    }

    @Test
    void enablingAccessLogsWithoutABucketIsRefusedAndChangesNothing() {
        modifyAttributes(List.of(Map.entry("access_logs.s3.enabled", "true")))
                .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message",
                        equalTo("The key 'access_logs.s3.bucket' must set in order to enable access logs"));
        assertAccessLogsOff();
    }

    @Test
    void aPrefixInTheAwsLogsFolderIsRefusedWithoutWritingTheTestFile() {
        given().put("/alb-logs-awslogs-prefix").then().statusCode(200);
        enableAccessLogs("alb-logs-awslogs-prefix", "AWSLogs/tigris")
                .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message",
                        equalTo("The value of 'access_logs.s3.prefix' cannot start with 'AWSLogs'"));
        assertAccessLogsOff();
        assertEquals(List.of(), keys("alb-logs-awslogs-prefix", ""));
    }

    @Test
    void aSwitchValueOtherThanTrueOrFalseIsRefused() {
        modifyAttributes(List.of(Map.entry("access_logs.s3.enabled", "TRUE")))
                .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message",
                        equalTo("The value of 'access_logs.s3.enabled' must be 'true' or 'false', but was 'TRUE'"));
        assertAccessLogsOff();
    }

    private void assertAccessLogsOff() {
        given()
                .formParam("Action", "DescribeLoadBalancerAttributes")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .header("Authorization", AUTH)
                .post("/")
                .then()
                .statusCode(200)
                .body("DescribeLoadBalancerAttributesResponse.DescribeLoadBalancerAttributesResult.Attributes.member"
                        + ".find { it.Key == 'access_logs.s3.enabled' }.Value", equalTo("false"))
                .body("DescribeLoadBalancerAttributesResponse.DescribeLoadBalancerAttributesResult.Attributes.member"
                        + ".find { it.Key == 'access_logs.s3.bucket' }.Value", equalTo(""))
                .body("DescribeLoadBalancerAttributesResponse.DescribeLoadBalancerAttributesResult.Attributes.member"
                        + ".find { it.Key == 'access_logs.s3.prefix' }.Value", equalTo(""));
    }

    private Response enableAccessLogs(String bucket, String prefix) {
        return modifyAttributes(List.of(Map.entry("access_logs.s3.enabled", "true"),
                Map.entry("access_logs.s3.bucket", bucket), Map.entry("access_logs.s3.prefix", prefix)));
    }

    private Response modifyAttributes(List<Map.Entry<String, String>> attributes) {
        RequestSpecification request = given()
                .formParam("Action", "ModifyLoadBalancerAttributes")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .header("Authorization", AUTH);
        for (int i = 0; i < attributes.size(); i++) {
            request.formParam("Attributes.member." + (i + 1) + ".Key", attributes.get(i).getKey())
                    .formParam("Attributes.member." + (i + 1) + ".Value", attributes.get(i).getValue());
        }
        return request.post("/");
    }

    // A request over TLS with the given SNI name, trusting only the listener's certificate; the session it used.
    private static SSLSession tlsExchange(String host, int port, String certificatePem, String path) throws Exception {
        try (SSLSocket socket = openTlsConnection(host, port, certificatePem)) {
            return tlsExchange(socket, host, path);
        }
    }

    private static SSLSocket openTlsConnection(String host, int port, String certificatePem) throws Exception {
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("listener", CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificatePem.getBytes(StandardCharsets.US_ASCII))));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        Socket transport = new Socket();
        try {
            transport.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(transport, host, port, true);
            try {
                socket.setSoTimeout(5_000);
                socket.startHandshake();
                return socket;
            } catch (Exception failure) {
                try (socket) {
                    throw failure;
                }
            }
        } catch (Exception failure) {
            try (transport) {
                throw failure;
            }
        }
    }

    private static SSLSession tlsExchange(SSLSocket socket, String host, String path) throws IOException {
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close"
                + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(response.startsWith("HTTP/1.1 200"), response);
        return socket.getSession();
    }

    // The bytes the load balancer sent back for exactly these request bytes.
    private byte[] rawExchange(String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = socket.getInputStream();
            return in.readAllBytes();
        }
    }

    // The log files once the entry is delivered: it is recorded as the response ends, which the client can see first.
    private List<String> delivered(String bucket, String prefix) {
        return await().atMost(Duration.ofSeconds(5)).until(() -> {
            accessLogs.deliver();
            return keys(bucket, prefix);
        }, keys -> keys.size() == 1);
    }

    private static List<List<String>> entries(String bucket, String key) throws IOException {
        byte[] gzipped = given().get("/" + bucket + "/" + key).then().statusCode(200).extract().asByteArray();
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(ElbV2AccessLogsIntegrationTest::fields).toList();
        }
    }

    // The fields of an entry, a quoted one taken without its quotes even where it holds spaces.
    private static List<String> fields(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (char c : line.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            } else if (c == ' ' && !quoted) {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        fields.add(field.toString());
        return fields;
    }
}
