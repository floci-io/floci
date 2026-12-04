package io.floci.aws.services.elbv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.loadBalancerDnsName;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HTTPS ALB routing when the HTTP Host header is a custom domain rather than the load balancer DNS name. */
@QuarkusTest
@TestProfile(ElbV2CustomHostHttpsIntegrationTest.Profile.class)
class ElbV2CustomHostHttpsIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261204/us-east-1/elasticloadbalancing/aws4_request";
    private static final String API_HOST = "api.example.com";
    private static final String OTHER_HOST = "tasks.example.com";

    @Inject
    AcmService acmService;

    @Inject
    TlsProxyServer proxy;

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @ConfigProperty(name = "floci.tls.aws-https-port")
    int port;

    private HttpServer backend;
    private HttpServer frontend;
    private String loadBalancerArn;
    private String loadBalancerDns;
    private String backendTargetGroup;
    private String frontendTargetGroup;
    private String listenerArn;
    private String hostRuleArn;
    private String pathRuleArn;

    @BeforeAll
    static void configureResponses() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createListenerWithCustomHostRule() throws Exception {
        assertEquals(port, proxy.boundAwsHttpsPort().toCompletionStage().toCompletableFuture()
                .get(10, TimeUnit.SECONDS), "the TLS proxy must bind the configured AWS-HTTPS port");
        backend = target("backend");
        frontend = target("frontend");
        String suffix = Long.toString(System.nanoTime(), 36);
        loadBalancerArn = createLoadBalancer("custom-host-" + suffix);
        loadBalancerDns = loadBalancerDnsName(loadBalancerArn);
        backendTargetGroup = createTargetGroup("backend-" + suffix, "ip", backend.getAddress().getPort());
        frontendTargetGroup = createTargetGroup("frontend-" + suffix, "ip", frontend.getAddress().getPort());
        registerTarget(backendTargetGroup, "127.0.0.1", backend.getAddress().getPort());
        registerTarget(frontendTargetGroup, "127.0.0.1", frontend.getAddress().getPort());
        String certificateArn = importCertificate(loadBalancerDns);
        listenerArn = createHttpsListener(certificateArn);
        hostRuleArn = createRule(5, "host-header",
                "Conditions.member.1.HostHeaderConfig.Values.member.1", API_HOST, backendTargetGroup);
        pathRuleArn = createRule(10, "path-pattern",
                "Conditions.member.1.PathPatternConfig.Values.member.1", "/health", backendTargetGroup);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            HttpResult response = request(loadBalancerDns, loadBalancerDns, "/");
            assertEquals(200, response.statusCode(), response.raw());
            assertEquals("frontend", response.body());
        });
    }

    @AfterEach
    void deleteListenerAndTargets() {
        assertAll(
                () -> deleteRule(hostRuleArn),
                () -> deleteRule(pathRuleArn),
                () -> deleteListener(listenerArn),
                () -> deleteLoadBalancer(loadBalancerArn),
                () -> deleteTargetGroup(backendTargetGroup),
                () -> deleteTargetGroup(frontendTargetGroup),
                () -> stopTarget(backend),
                () -> stopTarget(frontend));
    }

    @Test
    void customHostHeadersMatchHostRulesAndFallThroughToTheDefaultTargetGroup() throws Exception {
        assertRoutes(200, "backend", request(loadBalancerDns, API_HOST, "/"));
        assertRoutes(200, "frontend", request(loadBalancerDns, OTHER_HOST, "/"));
        assertRoutes(200, "backend", request(loadBalancerDns, OTHER_HOST, "/health"));
        assertRoutes(200, "backend", request(API_HOST, API_HOST, "/"));
        assertRoutes(200, "frontend", request(OTHER_HOST, OTHER_HOST, "/"));
    }

    @Test
    void apiGatewayCustomDomainStaysWithFlociWhileUnregisteredNameFallsBack() throws Exception {
        String gatewayHost = "gateway-" + Long.toString(System.nanoTime(), 36) + ".example.com";
        String apiId = null;
        boolean domainCreated = false;
        boolean mappingCreated = false;
        try {
            apiId = given()
                    .contentType("application/json")
                    .body("{\"name\":\"alb-claim-test-api\"}")
                .when()
                    .post("/restapis")
                .then()
                    .statusCode(201)
                    .extract().path("id");
            String rootId = given()
                .when()
                    .get("/restapis/" + apiId + "/resources")
                .then()
                    .statusCode(200)
                    .extract().path("item[0].id");
            String resourceId = given()
                    .contentType("application/json")
                    .body("{\"pathPart\":\"items\"}")
                .when()
                    .post("/restapis/" + apiId + "/resources/" + rootId)
                .then()
                    .statusCode(201)
                    .extract().path("id");
            given()
                    .contentType("application/json")
                    .body("{\"authorizationType\":\"NONE\"}")
                .when()
                    .put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET")
                .then()
                    .statusCode(201);
            given()
                    .contentType("application/json")
                    .body("{\"responseParameters\":{}}")
                .when()
                    .put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/responses/200")
                .then()
                    .statusCode(201);
            given()
                    .contentType("application/json")
                    .body("{\"type\":\"MOCK\",\"requestTemplates\":{\"application/json\":\"{\\\"statusCode\\\": 200}\"}}")
                .when()
                    .put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/integration")
                .then()
                    .statusCode(201);
            given()
                    .contentType("application/json")
                    .body("{\"selectionPattern\":\"\",\"responseTemplates\":{\"application/json\":"
                            + "\"{\\\"message\\\":\\\"custom-domain-works\\\"}\"}}")
                .when()
                    .put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET/integration/responses/200")
                .then()
                    .statusCode(201);
            String deploymentId = given()
                    .contentType("application/json")
                    .body("{\"description\":\"v1\"}")
                .when()
                    .post("/restapis/" + apiId + "/deployments")
                .then()
                    .statusCode(201)
                    .extract().path("id");
            given()
                    .contentType("application/json")
                    .body("{\"stageName\":\"prod\",\"deploymentId\":\"" + deploymentId + "\"}")
                .when()
                    .post("/restapis/" + apiId + "/stages")
                .then()
                    .statusCode(201);
            given()
                    .contentType("application/json")
                    .body("{\"domainName\":\"" + gatewayHost + "\","
                            + "\"regionalCertificateArn\":\"arn:aws:acm:us-east-1:123456789012:certificate/alb-claim\","
                            + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]}}")
                .when()
                    .post("/domainnames")
                .then()
                    .statusCode(201);
            domainCreated = true;
            given()
                    .contentType("application/json")
                    .body("{\"basePath\":\"(none)\",\"restApiId\":\"" + apiId + "\",\"stage\":\"prod\"}")
                .when()
                    .post("/domainnames/" + gatewayHost + "/basepathmappings")
                .then()
                    .statusCode(201);
            mappingCreated = true;

            HttpResult response = request(gatewayHost, gatewayHost, "/items");
            assertEquals(200, response.statusCode(), response.raw());
            assertTrue(response.body().contains("custom-domain-works"), response.raw());
            assertRoutes(200, "frontend", request(OTHER_HOST, OTHER_HOST, "/"));
        } finally {
            if (mappingCreated) {
                given().when().delete("/domainnames/" + gatewayHost + "/basepathmappings/(none)");
            }
            if (domainCreated) {
                given().when().delete("/domainnames/" + gatewayHost);
            }
            if (apiId != null) {
                given().when().delete("/restapis/" + apiId);
            }
        }
    }


    @Test
    void cloudFrontAliasStaysWithFlociWhileUnregisteredNameFallsBack() throws Exception {
        HttpServer cloudFrontOrigin = target("cloudfront");
        String alias = "cdn-" + Long.toString(System.nanoTime(), 36) + ".example.com";
        Distribution created = null;
        try {
            created = createCloudFrontDistribution(alias, cloudFrontOrigin.getAddress().getPort());

            HttpResult response = request(alias, alias, "/");
            assertEquals(200, response.statusCode(), response.raw());
            assertTrue(response.body().contains("cloudfront"), response.raw());
            assertRoutes(200, "frontend", request(OTHER_HOST, OTHER_HOST, "/"));
        } finally {
            if (created != null) {
                cloudFrontService.removeDistribution(created.getId());
            }
            stopTarget(cloudFrontOrigin);
        }
    }

    @Test
    void signedS3CustomNameStaysWithFlociWhileUnregisteredNameFallsBack() throws Exception {
        String bucket = "data-" + Long.toString(System.nanoTime(), 36);
        String host = bucket + ".example.com";
        s3Service.createBucket(bucket, "us-east-1");
        try {
            s3Service.putObject(bucket, "object", "s3-object".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
            Map<String, String> signedHeaders = S3RequestSigner.signedAs("test", "test")
                    .headersFor("GET", URI.create("https://" + host + "/object"), new byte[0]);

            HttpResult response = request(host, host, "/object", signedHeaders);
            assertEquals(200, response.statusCode(), response.raw());
            assertEquals("s3-object", response.body(), response.raw());
            assertRoutes(200, "frontend", request(OTHER_HOST, OTHER_HOST, "/"));
        } finally {
            s3Service.deleteObject(bucket, "object");
            s3Service.deleteBucket(bucket);
        }
    }

    private Distribution createCloudFrontDistribution(String alias, int originPort) {
        Origin origin = new Origin();
        origin.setId("cloudfront-origin");
        origin.setDomainName("127.0.0.1");
        Map<String, Object> originConfig = new LinkedHashMap<>();
        originConfig.put("HTTPPort", String.valueOf(originPort));
        originConfig.put("HTTPSPort", "443");
        originConfig.put("OriginProtocolPolicy", "http-only");
        origin.setCustomOriginConfig(originConfig);
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("cloudfront-origin");
        behavior.setViewerProtocolPolicy("allow-all");
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setAliases(List.of(alias));
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        return cloudFrontService.createDistribution(distribution, Map.of());
    }

    private static void assertRoutes(int statusCode, String body, HttpResult response) {
        assertEquals(statusCode, response.statusCode(), response.raw());
        assertEquals(body, response.body(), response.raw());
    }

    private HttpServer target(String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        return server;
    }

    private static void stopTarget(HttpServer server) {
        if (server != null) {
            server.stop(0);
        }
    }

    private String importCertificate(String dnsName) {
        CertificateGenerator.GeneratedCertificate certificate = new CertificateGenerator()
                .generateSelfSignedCertificate(dnsName, List.of(), KeyAlgorithm.RSA_2048);
        return acmService.importCertificate(certificate.certificatePem(), certificate.privateKeyPem(),
                null, null, Map.of(), "us-east-1").getArn();
    }

    private String createHttpsListener(String certificateArn) {
        return given()
                .formParam("Action", "CreateListener")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Protocol", "HTTPS")
                .formParam("Port", String.valueOf(port))
                .formParam("Certificates.member.1.CertificateArn", certificateArn)
                .formParam("DefaultActions.member.1.Type", "forward")
                .formParam("DefaultActions.member.1.TargetGroupArn", frontendTargetGroup)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");
    }

    private String createRule(int priority, String field, String valueParameter, String value,
                              String targetGroupArn) {
        RequestSpecification request = given()
                .formParam("Action", "CreateRule")
                .formParam("ListenerArn", listenerArn)
                .formParam("Priority", String.valueOf(priority))
                .formParam("Conditions.member.1.Field", field)
                .formParam(valueParameter, value)
                .formParam("Actions.member.1.Type", "forward")
                .formParam("Actions.member.1.TargetGroupArn", targetGroupArn)
                .header("Authorization", AUTH);
        return request
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateRuleResponse.CreateRuleResult.Rules.member.RuleArn");
    }


    private static void deleteRule(String ruleArn) {
        if (ruleArn != null) {
            given()
                    .formParam("Action", "DeleteRule")
                    .formParam("RuleArn", ruleArn)
                    .header("Authorization", AUTH)
                .when()
                    .post("/")
                .then()
                    .statusCode(200);
        }
    }

    private HttpResult request(String serverName, String host, String path) throws Exception {
        return request(serverName, host, path, Map.of());
    }

    private HttpResult request(String serverName, String host, String path, Map<String, String> headers) throws Exception {
        try (SSLSocket socket = connect(serverName)) {
            OutputStream out = socket.getOutputStream();
            StringBuilder request = new StringBuilder("GET ").append(path).append(" HTTP/1.1\r\nHost: ")
                    .append(host).append("\r\n");
            headers.forEach((name, value) -> request.append(name).append(": ").append(value).append("\r\n"));
            request.append("Connection: close\r\n\r\n");
            out.write(request.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String raw = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int statusCode = Integer.parseInt(raw.substring(9, 12));
            int bodyStart = raw.indexOf("\r\n\r\n");
            String body = bodyStart < 0 ? "" : raw.substring(bodyStart + 4);
            return new HttpResult(statusCode, body, raw);
        }
    }

    private SSLSocket connect(String serverName) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new TrustAll()}, null);
        Socket transport = new Socket();
        try {
            transport.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(transport, "127.0.0.1", port, true);
            socket.setSoTimeout(5000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(serverName)));
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return socket;
        } catch (IOException | RuntimeException exception) {
            try {
                transport.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
    }

    private record HttpResult(int statusCode, String body, String raw) {}

    private static final class TrustAll implements X509TrustManager {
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

    /** TLS as outside tests: the proxy's HTTP and HTTPS backends stay on 4510 and 4511. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(new SelfSignedTlsProfile().getConfigOverrides());
            overrides.put("quarkus.http.test-port", "4510");
            overrides.put("quarkus.http.test-ssl-port", "4511");
            overrides.put("floci.services.cloudfront.allowed-private-origin-hosts", "127.0.0.1");
            return overrides;
        }
    }
}
