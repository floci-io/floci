package io.floci.aws.services.cloudfront;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.CachePolicy;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.KeyGroup;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.OriginRequestPolicy;
import io.floci.aws.services.cloudfront.model.PublicKey;
import io.floci.aws.services.cloudfront.model.ResponseHeadersPolicy;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Serves distributions from custom origins that the tests start on 127.0.0.1.
 *
 * <p>CloudFront refuses an origin at a private address unless its host is allowed. The allowance
 * for 127.0.0.1 comes from {@link IndependentServiceSettingsProfile}, which this class shares with
 * other classes that each call a different service.
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
class CloudFrontCustomOriginServingTest {

    /** The AWS managed CachingDisabled cache policy, which forwards no viewer values. */
    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";

    /** The AWS managed CachingOptimized cache policy: Accept-Encoding only, no cookies or query. */
    private static final String CACHING_OPTIMIZED = "658327ea-f89d-4fab-a63d-7e88639e58f6";

    /** A viewer Floci's TLS proxy accepted (RFC 5737): no real connection of the test has its address. */
    private static final String PROXIED_VIEWER = "198.51.100.7";

    /** What a viewer claims to be forwarded for, which no viewer address the tests expect matches. */
    private static final String VIEWER_FORWARDED_FOR = "203.0.113.9";

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    ProxyPeerAddresses proxyPeers;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private HttpServer originServer;
    private CountDownLatch originRelease;

    @ParameterizedTest
    @ValueSource(strings = {"plain", "x%25y", "trailing%25", "a%252Fb", "a%2Fb", "a%20b", "a%3Fb%23c", "caf%C3%A9"})
    void routedHostsPreserveTheRawOriginPath(String suffix) throws IOException {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        startRecordingOrigin(received, new AtomicInteger());
        Distribution distribution = customOriginDistribution(defaultBehavior("custom-origin"));
        String alias = "encoded-path.example.test";
        distribution.getConfig().setAliases(List.of(alias));
        Distribution created = createDistribution(distribution);

        for (String host : List.of(alias, created.getDomainName())) {
            given().urlEncodingEnabled(false).header("Host", host)
                    .when().get("/" + suffix)
                    .then().statusCode(200).body(equalTo("ok"));

            assertEquals("/" + suffix, received.get().path());
        }
    }

    @AfterEach
    void stopOrigin() {
        if (originRelease != null) {
            originRelease.countDown();
            originRelease = null;
        }
        if (originServer != null) {
            originServer.stop(0);
        }
    }

    @Test
    void omitsQueryByDefaultAndForwardsResponseHeadersAndHeadMetadata() throws Exception {
        AtomicReference<String> receivedQuery = new AtomicReference<>();
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedCustomHeader = new AtomicReference<>();
        AtomicReference<String> receivedExpectHeader = new AtomicReference<>();
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange ->
                respond(exchange, receivedQuery, receivedPath, receivedCustomHeader, receivedExpectHeader));
        originServer.start();

        Origin customOrigin = new Origin();
        customOrigin.setId("custom-origin");
        // The embedded port is deliberately wrong. CustomOriginConfig.HTTPPort is authoritative.
        customOrigin.setDomainName("127.0.0.1:1");
        customOrigin.setCustomOriginConfig(customOriginConfig(originServer.getAddress().getPort()));
        customOrigin.setCustomHeaders(List.of(
                new LinkedHashMap<>(Map.of(
                        "HeaderName", "X-Origin-Verify", "HeaderValue", "shared-secret-42")),
                new LinkedHashMap<>(Map.of(
                        "HeaderName", "Expect", "HeaderValue", "100-continue"))));

        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(customOrigin));
        config.setDefaultCacheBehavior(defaultBehavior("custom-origin"));

        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        Distribution created = createDistribution(distribution);

        given()
            .urlEncodingEnabled(false)
            .header("Host", created.getDomainName())
            .header("Origin", "https://viewer.example")
        .when()
            .get("/resource?x=1&x=2&encoded=a%2Fb")
        .then()
            .statusCode(200)
            .body(equalTo("origin-body"))
            .header("Access-Control-Allow-Origin", equalTo("https://viewer.example"))
            .header("Cache-Control", equalTo("public, max-age=60"))
            .header("ETag", equalTo("\"origin-etag\""))
            .header("X-Origin-Header", equalTo("preserved"));

        assertNull(receivedQuery.get());
        assertEquals("shared-secret-42", receivedCustomHeader.get());
        assertEquals("100-continue", receivedExpectHeader.get());

        given()
            .urlEncodingEnabled(false)
            .header("Host", created.getDomainName())
        .when()
            .get("/encoded%2Fpath")
        .then()
            .statusCode(200);

        assertEquals("/encoded%2Fpath", receivedPath.get());

        given()
            .header("Host", created.getDomainName())
        .when()
            .head("/resource")
        .then()
            .statusCode(200)
            .header("Content-Length", equalTo("123"))
            .body(equalTo(""));
    }

    @Test
    void responseHeadersPolicyRemovesOverridesAndPreservesOriginHeaderValues() throws Exception {
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", CloudFrontCustomOriginServingTest::respondWithPolicyHeaders);
        originServer.start();

        Map<String, Object> policyConfig = new LinkedHashMap<>();
        policyConfig.put("RemoveHeadersConfig", List.of("X-Remove", "X-Readd", "Server", "Date"));
        policyConfig.put("CustomHeadersConfig", List.of(
                policyHeader("X-Readd", "policy-readded", false),
                policyHeader("X-Override", "policy-override", true),
                policyHeader("X-Preserve", "policy-ignored", false),
                policyHeader("X-New", "policy-new", false),
                policyHeader("X-Hop", "policy-hop", true),
                policyHeader("sErVeR", "policy-server", false),
                policyHeader("dAtE", "Thu, 02 Jan 2020 00:00:00 GMT", false)));
        policyConfig.put("SecurityHeadersConfig", Map.of(
                "StrictTransportSecurity", Map.of(
                        "AccessControlMaxAgeSec", "31536000",
                        "IncludeSubdomains", "true",
                        "Preload", "false",
                        "Override", "true")));
        policyConfig.put("ServerTimingHeadersConfig", Map.of(
                "Enabled", "true", "SamplingRate", "100"));
        policyConfig.put("CorsConfig", new LinkedHashMap<>(Map.of(
                "AccessControlAllowCredentials", "false",
                "AccessControlAllowHeaders", List.of("Content-Type"),
                "AccessControlAllowOrigins", List.of("https://viewer.example"),
                "AccessControlAllowMethods", List.of("GET"),
                "OriginOverride", "false")));
        ResponseHeadersPolicy policy = new ResponseHeadersPolicy();
        policy.setName("custom-origin-policy-" + System.nanoTime());
        policy.setConfig(policyConfig);
        ResponseHeadersPolicy createdPolicy = createResponseHeadersPolicy(policy);

        Origin customOrigin = new Origin();
        customOrigin.setId("custom-origin");
        customOrigin.setDomainName("127.0.0.1");
        customOrigin.setCustomOriginConfig(customOriginConfig(originServer.getAddress().getPort()));

        DefaultCacheBehavior behavior = defaultBehavior("custom-origin");
        behavior.setResponseHeadersPolicyId(createdPolicy.getId());
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(customOrigin));
        config.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        Distribution created = createDistribution(distribution);

        Response response = given()
                .header("Host", created.getDomainName())
                .header("Origin", "https://viewer.example")
                .when().get("/resource")
                .then().statusCode(200)
                .extract().response();

        assertEquals("policy-readded", response.getHeader("X-Readd"));
        assertEquals("policy-override", response.getHeader("X-Override"));
        assertEquals("origin-preserve", response.getHeader("X-Preserve"));
        assertEquals("policy-new", response.getHeader("X-New"));
        assertEquals("https://origin.example", response.getHeader("Access-Control-Allow-Origin"));
        assertNull(response.getHeader("X-Remove"));
        assertEquals("policy-hop", response.getHeader("X-Hop"));
        assertNull(response.getHeader("Connection"));
        assertEquals("max-age=31536000; includeSubDomains",
                response.getHeader("Strict-Transport-Security"));
        assertEquals("policy-server", response.getHeader("Server"));
        List<String> dateValues = response.getHeaders().getValues("Date");
        assertTrue(dateValues.contains("Thu, 02 Jan 2020 00:00:00 GMT"),
                dateValues.toString());
        assertFalse(dateValues.contains("Wed, 01 Jan 2020 00:00:00 GMT"),
                dateValues.toString());
        assertTrue(response.getHeader("Server-Timing").contains("origin;dur=5"));
        assertTrue(response.getHeader("Server-Timing").contains("cdn-cache-miss"));
        List<String> cookies = response.getHeaders().getValues("Set-Cookie");
        assertEquals(2, cookies.size());
        assertTrue(cookies.contains("session=a"), cookies.toString());
        assertTrue(cookies.contains("preference=b"), cookies.toString());

        ResponseHeadersPolicy removeOnly = new ResponseHeadersPolicy();
        removeOnly.setName("remove-server-date-" + System.nanoTime());
        removeOnly.setConfig(Map.of("RemoveHeadersConfig", List.of("Server", "Date")));
        removeOnly = createResponseHeadersPolicy(removeOnly);
        DefaultCacheBehavior removeOnlyBehavior = defaultBehavior("custom-origin");
        removeOnlyBehavior.setResponseHeadersPolicyId(removeOnly.getId());
        DistributionConfig removeOnlyConfig = new DistributionConfig();
        removeOnlyConfig.setEnabled(true);
        removeOnlyConfig.setOrigins(List.of(customOrigin));
        removeOnlyConfig.setDefaultCacheBehavior(removeOnlyBehavior);
        Distribution removeOnlyDistribution = new Distribution();
        removeOnlyDistribution.setConfig(removeOnlyConfig);
        Distribution removeOnlyCreated = createDistribution(removeOnlyDistribution);

        Response removeOnlyResponse = given()
                .header("Host", removeOnlyCreated.getDomainName())
                .when().get("/resource")
                .then().statusCode(200)
                .extract().response();
        assertEquals("CloudFront", removeOnlyResponse.getHeader("Server"));
        assertNotEquals("Wed, 01 Jan 2020 00:00:00 GMT",
                removeOnlyResponse.getHeader("Date"));
    }

    @Test
    void forwardsWriteMethodsWithTheirBodyToTheOrigin() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));

        String json = "{\"name\":\"widget\",\"note\":\"café\"}";
        given()
            .header("Host", created.getDomainName())
            .contentType("application/json; charset=UTF-8")
            .body(json.getBytes(StandardCharsets.UTF_8))
        .when()
            .post("/api/things")
        .then()
            .statusCode(201)
            .header("X-Origin-Method", equalTo("POST"))
            .body(equalTo("created"));
        ReceivedRequest post = received.get();
        assertEquals("POST", post.method());
        assertEquals("/api/things", post.path());
        assertEquals("application/json; charset=UTF-8", post.header("Content-Type"));
        assertEquals(Integer.toString(json.getBytes(StandardCharsets.UTF_8).length),
                post.header("Content-Length"));
        assertArrayEquals(json.getBytes(StandardCharsets.UTF_8), post.body());

        byte[] binary = new byte[] {0, 1, 2, (byte) 0xff, (byte) 0xfe, 10, 13};
        given()
            .header("Host", created.getDomainName())
            .contentType("application/octet-stream")
            .body(binary)
        .when()
            .put("/api/things/1")
        .then()
            .statusCode(200)
            .header("X-Origin-Method", equalTo("PUT"));
        assertEquals("PUT", received.get().method());
        assertTrue(received.get().header("Content-Type").startsWith("application/octet-stream"));
        assertArrayEquals(binary, received.get().body());

        given()
            .header("Host", created.getDomainName())
            .contentType("application/x-www-form-urlencoded")
            .body("name=widget&size=2")
        .when()
            .patch("/api/things/1")
        .then()
            .statusCode(200)
            .header("X-Origin-Method", equalTo("PATCH"));
        assertEquals("PATCH", received.get().method());
        assertTrue(received.get().header("Content-Type")
                .startsWith("application/x-www-form-urlencoded"));
        assertEquals("name=widget&size=2",
                new String(received.get().body(), StandardCharsets.UTF_8));

        given()
            .header("Host", created.getDomainName())
        .when()
            .delete("/api/things/1")
        .then()
            .statusCode(200)
            .header("X-Origin-Method", equalTo("DELETE"));
        assertEquals("DELETE", received.get().method());
        assertEquals("/api/things/1", received.get().path());
        assertEquals(0, received.get().body().length);
        assertNull(received.get().header("Content-Type"));

        given()
            .header("Host", created.getDomainName())
        .when()
            .post("/api/empty")
        .then()
            .statusCode(201);
        assertEquals("0", received.get().header("Content-Length"));
        assertEquals(5, hits.get());
    }

    @Test
    void answers504AndStopsWaitingWhenTheOriginExceedsTheReadTimeout() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        startHoldingOrigin(hits);
        Distribution created = cloudFrontService.createDistribution(
                customOriginDistribution(allMethodsBehavior(), null, 1, 1), Map.of());

        long started = System.nanoTime();
        given().header("Host", created.getDomainName()).when().get("/page")
                .then().statusCode(504)
                .body(equalTo(CloudFrontServingController.ORIGIN_TIMEOUT_MESSAGE));
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertEquals(1, hits.get());
        assertTrue(elapsedMillis < 10000,
                "expected the 1 s origin read timeout to end the request, took " + elapsedMillis + " ms");
    }

    @Test
    void retriesTheReadTimeoutForGetUpToConnectionAttempts() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        startHoldingOnlyTheFirstRequest(hits);
        Distribution created = cloudFrontService.createDistribution(
                customOriginDistribution(allMethodsBehavior(), null, 1, 2), Map.of());

        given().header("Host", created.getDomainName()).when().get("/page")
                .then().statusCode(200)
                .body(equalTo("origin-body"));

        assertEquals(2, hits.get(), "a GET that timed out should be retried once");
    }

    @Test
    void doesNotRetryTheReadTimeoutForPost() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        startHoldingOrigin(hits);
        Distribution created = cloudFrontService.createDistribution(
                customOriginDistribution(allMethodsBehavior(), null, 1, 2), Map.of());

        long started = System.nanoTime();
        given().header("Host", created.getDomainName()).when().post("/page")
                .then().statusCode(504)
                .body(equalTo(CloudFrontServingController.ORIGIN_TIMEOUT_MESSAGE));
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertEquals(1, hits.get(), "a POST that hit a read timeout must not be retried");
        assertTrue(elapsedMillis < 10000,
                "expected the 1 s origin read timeout to end the request, took " + elapsedMillis + " ms");
    }

    @Test
    void endsTheViewerResponseWhenTheOriginDoesNotCompleteItInTime() throws Exception {
        // The origin answers with its headers, then trickles a body in for longer than the
        // completion timeout allows. The viewer has its status line by then, so the response ends
        // with the body the origin managed to send.
        int bodyBytes = 100;
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        originServer.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, bodyBytes);
            try (OutputStream out = exchange.getResponseBody()) {
                for (int sent = 0; sent < bodyBytes; sent++) {
                    out.write('x');
                    out.flush();
                    Thread.sleep(100);
                }
            } catch (IOException | InterruptedException expected) {
                // The origin connection ended, which is what the completion timeout does.
            } finally {
                exchange.close();
            }
        });
        originServer.start();
        Distribution created = createDistribution(
                customOriginDistribution(allMethodsBehavior(), null, 2, 1, 2));

        long started = System.nanoTime();
        byte[] response = readViewerResponse(created.getDomainName(), "/page");
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertTrue(new String(response, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 200"),
                "expected the origin's status line, got " + new String(response, StandardCharsets.ISO_8859_1));
        int sent = 0;
        for (byte value : response) {
            if (value == 'x') {
                sent++;
            }
        }
        assertTrue(sent < bodyBytes,
                "expected the response to end before the whole body, got " + sent + " of " + bodyBytes + " bytes");
        assertTrue(elapsedMillis < 5000,
                "expected the 2 s completion timeout to end the response, took " + elapsedMillis + " ms");
    }

    @Test
    void streamsALargeOriginResponseWithItsLength() throws Exception {
        byte[] video = randomBytes(3 * 1024 * 1024 + 1);
        startServingOrigin(video, true);
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));

        Response response = given().header("Host", created.getDomainName()).when().get("/video.bin");

        assertEquals(200, response.statusCode());
        assertEquals(Integer.toString(video.length), response.header("Content-Length"));
        assertArrayEquals(video, response.asByteArray());
    }

    @Test
    void passesAChunkedOriginResponseThroughChunked() throws Exception {
        byte[] video = randomBytes(3 * 1024 * 1024 + 1);
        startServingOrigin(video, false);
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));

        Response response = given().header("Host", created.getDomainName()).when().get("/video.bin");

        assertEquals(200, response.statusCode());
        assertNull(response.header("Content-Length"), "an origin that sent no length was given one");
        assertArrayEquals(video, response.asByteArray());
    }

    @Test
    void streamsALargeViewerBodyToTheOriginWithItsLength() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        startRecordingOrigin(received, new AtomicInteger());
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));
        byte[] upload = randomBytes(3 * 1024 * 1024 + 1);

        given()
            .header("Host", created.getDomainName())
            .contentType("application/octet-stream")
            .body(upload)
        .when()
            .put("/uploads/video.bin")
        .then()
            .statusCode(200);

        assertEquals(Integer.toString(upload.length), received.get().header("Content-Length"));
        assertArrayEquals(upload, received.get().body());
    }

    @Test
    void forwardsAChunkedViewerBodyChunked() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        startRecordingOrigin(received, new AtomicInteger());
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));
        byte[] upload = randomBytes(200_001);

        int status = assertTimeoutPreemptively(Duration.ofSeconds(60),
                () -> postChunked(created.getDomainName(), "/uploads", upload));

        assertEquals(201, status);
        assertEquals("chunked", received.get().header("Transfer-Encoding"));
        assertNull(received.get().header("Content-Length"));
        assertArrayEquals(upload, received.get().body());
    }

    @Test
    void releasesOriginConnectionsWhenViewersDisconnectBeforeOriginHeaders() throws Exception {
        BlockingQueue<CountDownLatch> pendingResponses = new LinkedBlockingQueue<>();
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange -> {
            CountDownLatch sendResponse = new CountDownLatch(1);
            pendingResponses.add(sendResponse);
            try {
                if (!sendResponse.await(10, TimeUnit.SECONDS)) {
                    throw new IOException("Timed out waiting for viewer disconnect");
                }
                byte[] body = "origin-ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Origin response interrupted", e);
            } finally {
                exchange.close();
            }
        });
        originServer.createContext("/after-disconnects", exchange -> {
            byte[] body = "origin-ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        originServer.start();
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));

        for (int i = 0; i < CloudFrontOriginHttpClient.MAX_CONNECTIONS + 10; i++) {
            disconnectViewerBeforeOriginHeaders(created.getDomainName(), i, pendingResponses);
        }

        given().header("Host", created.getDomainName()).when().get("/after-disconnects")
                .then().statusCode(200).body(equalTo("origin-ok"));
    }

    @Test
    void releasesTheOriginConnectionOfEveryResponseItDoesNotSend() throws Exception {
        // The origin client keeps a fixed number of connections. An error response replaced by a custom
        // error page, or a HEAD's, that kept its connection would leave a request past that number
        // waiting for one.
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange -> {
            boolean errorPage = "/errors/404.html".equals(exchange.getRequestURI().getRawPath());
            byte[] body = (errorPage ? "error-page" : "x".repeat(100_000)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            boolean head = "HEAD".equals(exchange.getRequestMethod());
            exchange.sendResponseHeaders(errorPage ? 200 : 404, head ? -1 : body.length);
            if (!head) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        originServer.start();
        Map<String, Object> errorPage = new LinkedHashMap<>(Map.of(
                "ErrorCode", "404", "ResponseCode", "200", "ResponsePagePath", "/errors/404.html"));
        Distribution distribution = customOriginDistribution(allMethodsBehavior());
        distribution.getConfig().setCustomErrorResponses(List.of(errorPage));
        Distribution created = createDistribution(distribution);

        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            for (int i = 0; i < CloudFrontOriginHttpClient.MAX_CONNECTIONS + 10; i++) {
                given().header("Host", created.getDomainName()).when().get("/missing/" + i)
                        .then().statusCode(200).body(equalTo("error-page"));
                given().header("Host", created.getDomainName()).when().head("/missing/" + i)
                        .then().statusCode(200);
            }
        });
    }

    @Test
    void forwardsARangeGetWhateverTheCachePolicyAndPassesThePartialResponse() throws Exception {
        byte[] video = randomBytes(1000);
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        startRangeOrigin(video, received);
        // CachingDisabled forwards no viewer headers, but CloudFront still forwards a range GET.
        Distribution created = createDistribution(
                customOriginDistribution(policyBehavior(CACHING_DISABLED, null)));

        Response response = given().header("Host", created.getDomainName())
                .header("Range", "bytes=100-199").header("If-Range", "\"v1\"")
                .when().get("/video.bin");

        assertEquals(206, response.statusCode());
        assertEquals("bytes 100-199/1000", response.header("Content-Range"));
        assertEquals("100", response.header("Content-Length"));
        assertArrayEquals(Arrays.copyOfRange(video, 100, 200), response.asByteArray());
        assertEquals("bytes=100-199", received.get().header("Range"));
        assertEquals("\"v1\"", received.get().header("If-Range"));
    }

    @Test
    void cachingOptimizedForwardsOnlyNormalizedAcceptEncoding() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        startRecordingOrigin(received, new AtomicInteger());
        Distribution created = createDistribution(
                customOriginDistribution(policyBehavior(CACHING_OPTIMIZED, null)));

        given()
            .header("Host", created.getDomainName())
            .header("Accept-Encoding", "gzip, deflate, br")
            .header("Cookie", "session=abc")
            .queryParam("color", "blue")
        .when()
            .get("/asset.js")
        .then()
            .statusCode(200);

        assertEquals("br,gzip", received.get().header("Accept-Encoding"));
        assertNull(received.get().header("Cookie"));
        assertNull(received.get().query());
    }

    @Test
    void forwardsTheViewerAuthorizationOnWriteMethodsOnly() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);
        Distribution created = createDistribution(customOriginDistribution(allMethodsBehavior()));

        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            given()
                .header("Host", created.getDomainName())
                .header("Authorization", "Bearer viewer-token")
            .when()
                .request(method, "/api/things/1")
            .then()
                .header("X-Origin-Method", equalTo(method));
            assertEquals("Bearer viewer-token", received.get().header("Authorization"), method);
        }

        // CloudFront removes Authorization from GET and HEAD requests.
        given()
            .header("Host", created.getDomainName())
            .header("Authorization", "Bearer viewer-token")
        .when()
            .get("/api/things/1")
        .then()
            .statusCode(200)
            .header("X-Origin-Method", equalTo("GET"));
        assertNull(received.get().header("Authorization"));
        assertEquals(5, hits.get());
    }

    @Test
    void customErrorPageForAWriteIsFetchedWithoutTheViewerAuthorization() throws Exception {
        Map<String, String> authorizationByRequest = new ConcurrentHashMap<>();
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange -> {
            String request = exchange.getRequestMethod() + " "
                    + exchange.getRequestURI().getRawPath();
            authorizationByRequest.put(request,
                    String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            boolean errorPage = "GET /errors/500.html".equals(request);
            byte[] body = (errorPage ? "error-page" : "failed").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(errorPage ? 200 : 500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        originServer.start();

        Map<String, Object> errorPage = new LinkedHashMap<>(Map.of(
                "ErrorCode", "500", "ResponseCode", "503", "ResponsePagePath", "/errors/500.html"));
        Distribution distribution = customOriginDistribution(allMethodsBehavior());
        distribution.getConfig().setCustomErrorResponses(List.of(errorPage));
        Distribution created = createDistribution(distribution);

        given()
            .header("Host", created.getDomainName())
            .header("Authorization", "Bearer viewer-token")
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/api/things")
        .then()
            .statusCode(503)
            .body(equalTo("error-page"));
        assertEquals(Map.of(
                "POST /api/things", "Bearer viewer-token",
                "GET /errors/500.html", "null"), authorizationByRequest);
    }

    @Test
    void rejectsMethodsTheMatchedBehaviorDoesNotAllowWithoutContactingTheOrigin() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);

        CacheBehavior readOnly = new CacheBehavior();
        readOnly.setPathPattern("/static/*");
        readOnly.setTargetOriginId("custom-origin");
        readOnly.setViewerProtocolPolicy("allow-all");
        readOnly.setAllowedMethods(List.of("GET", "HEAD"));
        DistributionConfig config = customOriginDistribution(allMethodsBehavior()).getConfig();
        config.setCacheBehaviors(List.of(readOnly));
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        Distribution created = createDistribution(distribution);

        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            given()
                .header("Host", created.getDomainName())
                .body("ignored")
            .when()
                .request(method, "/static/app.js")
            .then()
                .statusCode(403)
                .body(equalTo("Invalid method."));
        }
        assertEquals(0, hits.get());

        // A behavior without AllowedMethods keeps CloudFront's GET/HEAD minimum.
        Distribution defaultsOnly = createDistribution(
                customOriginDistribution(defaultBehavior("custom-origin")));
        given()
            .header("Host", defaultsOnly.getDomainName())
            .body("ignored")
        .when()
            .post("/api/things")
        .then()
            .statusCode(403)
            .body(equalTo("Invalid method."));
        assertEquals(0, hits.get());
    }

    @Test
    void signedBehaviorsRequireASignatureForWriteMethods() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);

        TrustedKey key = createTrustedKey();

        DefaultCacheBehavior behavior = allMethodsBehavior();
        behavior.setTrustedKeyGroups(List.of(key.keyGroupId()));
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setOriginRequestPolicyId(
                CloudFrontService.MANAGED_ALL_VIEWER_ORIGIN_REQUEST_POLICY_ID);
        Distribution created = createDistribution(customOriginDistribution(behavior));

        given()
            .header("Host", created.getDomainName())
            .contentType("application/json")
            .body("{\"unsigned\":true}")
        .when()
            .post("/api/things")
        .then()
            .statusCode(403);
        assertEquals(0, hits.get());

        long expires = Instant.now().getEpochSecond() + 3600;
        String policy = "{\"Statement\":[{\"Resource\":\"*\",\"Condition\":{\"DateLessThan\":"
                + "{\"AWS:EpochTime\":" + expires + "}}}]}";

        given()
            .header("Host", created.getDomainName())
            .queryParam("color", "blue")
            .queryParam("Policy", cfBase64(policy.getBytes(StandardCharsets.UTF_8)))
            .queryParam("Signature", key.sign(policy))
            .queryParam("Key-Pair-Id", key.keyPairId())
            .contentType("application/json")
            .body("{\"signed\":true}")
        .when()
            .post("/api/things")
        .then()
            .statusCode(201);
        assertEquals(1, hits.get());
        assertEquals("{\"signed\":true}",
                new String(received.get().body(), StandardCharsets.UTF_8));
        // AllViewer forwards every query string, but never CloudFront's signing parameters.
        assertEquals("color=blue", received.get().query());
        assertEquals(created.getDomainName(), received.get().header("Host"));
    }

    @Test
    void allViewerExceptHostHeaderForwardsViewerCookiesHeadersAndQuery() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);
        DefaultCacheBehavior behavior = policyBehavior(CACHING_DISABLED,
                CloudFrontService.MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID);
        Distribution created = createDistribution(customOriginDistribution(behavior, originVerifyHeader()));

        Response response = given()
            .header("Host", created.getDomainName())
            .header("Cookie", "session=abc123; csrf=xyz")
            .header("Authorization", "Bearer t")
            .header("X-Custom", "custom")
            .header("User-Agent", "viewer-agent/1.0")
            .header("X-Origin-Verify", "forged")
            .header("X-Origin-Verify", "forged-again")
        .when()
            .get("/api/me?x=1")
        .then()
            .statusCode(200)
            .extract().response();

        ReceivedRequest request = received.get();
        assertEquals("/api/me", request.path());
        assertEquals("x=1", request.query());
        assertEquals("csrf=xyz; session=abc123", request.header("Cookie"));
        assertEquals("Bearer t", request.header("Authorization"));
        assertEquals("custom", request.header("X-Custom"));
        assertEquals("viewer-agent/1.0", request.header("User-Agent"));
        assertEquals(List.of("s3cr3t"), request.headers().get("X-Origin-Verify"));
        assertEquals("127.0.0.1:" + originServer.getAddress().getPort(), request.header("Host"));
        assertEquals("1.1 " + created.getDomainName() + " (CloudFront)", request.header("Via"));
        assertFalse(request.header("X-Forwarded-For").isBlank());
        assertEquals(56, request.header("X-Amz-Cf-Id").length());
        assertEquals("http", request.header("CloudFront-Forwarded-Proto"));
        assertEquals(List.of("session=renewed; Path=/; HttpOnly"),
                response.getHeaders().getValues("Set-Cookie"));
    }

    @Test
    void cachePolicyWithoutAnOriginRequestPolicyForwardsNoViewerValues() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);
        DefaultCacheBehavior behavior = policyBehavior(CACHING_DISABLED, null);
        Distribution created = createDistribution(customOriginDistribution(behavior, originVerifyHeader()));

        given()
            .header("Host", created.getDomainName())
            .header("Cookie", "session=abc123")
            .header("Authorization", "Bearer t")
            .header("X-Custom", "custom")
            .header("User-Agent", "viewer-agent/1.0")
        .when()
            .get("/api/me?x=1")
        .then()
            .statusCode(200);
        ReceivedRequest get = received.get();
        assertNull(get.query());
        assertNull(get.header("Cookie"));
        assertNull(get.header("Authorization"));
        assertNull(get.header("X-Custom"));
        assertEquals("Amazon CloudFront", get.header("User-Agent"));
        assertEquals("s3cr3t", get.header("X-Origin-Verify"));
        assertEquals("127.0.0.1:" + originServer.getAddress().getPort(), get.header("Host"));

        // CloudFront never strips Authorization from methods it does not cache.
        given()
            .header("Host", created.getDomainName())
            .header("Cookie", "session=abc123")
            .header("Authorization", "Bearer t")
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/api/things")
        .then()
            .statusCode(201);
        ReceivedRequest post = received.get();
        assertEquals("Bearer t", post.header("Authorization"));
        assertTrue(post.header("Content-Type").startsWith("application/json"));
        assertNull(post.header("Cookie"));
    }

    @Test
    void customPoliciesFilterCookiesHeadersAndQueryStrings() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);

        CachePolicy cachePolicy = new CachePolicy();
        cachePolicy.setName("forwarding-cache-policy-" + System.nanoTime());
        cachePolicy.setConfig(CloudFrontPolicyConfigCodec.parseCachePolicy("""
                <CachePolicyConfig>
                  <MinTTL>0</MinTTL><DefaultTTL>0</DefaultTTL><MaxTTL>0</MaxTTL>
                  <ParametersInCacheKeyAndForwardedToOrigin>
                    <EnableAcceptEncodingGzip>false</EnableAcceptEncodingGzip>
                    <HeadersConfig><HeaderBehavior>whitelist</HeaderBehavior>
                      <Headers><Quantity>1</Quantity><Items><Name>Accept-Language</Name></Items></Headers>
                    </HeadersConfig>
                    <CookiesConfig><CookieBehavior>none</CookieBehavior></CookiesConfig>
                    <QueryStringsConfig><QueryStringBehavior>none</QueryStringBehavior></QueryStringsConfig>
                  </ParametersInCacheKeyAndForwardedToOrigin>
                </CachePolicyConfig>
                """));
        cachePolicy = createCachePolicy(cachePolicy);
        OriginRequestPolicy originRequestPolicy = new OriginRequestPolicy();
        originRequestPolicy.setName("forwarding-origin-policy-" + System.nanoTime());
        originRequestPolicy.setConfig(CloudFrontPolicyConfigCodec.parseOriginRequestPolicy("""
                <OriginRequestPolicyConfig>
                  <HeadersConfig><HeaderBehavior>whitelist</HeaderBehavior>
                    <Headers><Quantity>1</Quantity><Items><Name>X-Custom</Name></Items></Headers>
                  </HeadersConfig>
                  <CookiesConfig><CookieBehavior>whitelist</CookieBehavior>
                    <Cookies><Quantity>1</Quantity><Items><Name>session</Name></Items></Cookies>
                  </CookiesConfig>
                  <QueryStringsConfig><QueryStringBehavior>allExcept</QueryStringBehavior>
                    <QueryStrings><Quantity>1</Quantity><Items><Name>utm_source</Name></Items></QueryStrings>
                  </QueryStringsConfig>
                </OriginRequestPolicyConfig>
                """));
        originRequestPolicy = createOriginRequestPolicy(originRequestPolicy);
        Distribution created = createDistribution(customOriginDistribution(
                policyBehavior(cachePolicy.getId(), originRequestPolicy.getId())));

        given()
            .urlEncodingEnabled(false)
            .header("Host", created.getDomainName())
            .header("Cookie", "tracking=1; session=abc; theme=dark")
            .header("X-Custom", "custom")
            .header("X-Other", "other")
            .header("Accept-Language", "en-GB")
        .when()
            .get("/search?q=red%20shoes&utm_source=ad&page=2")
        .then()
            .statusCode(200);

        ReceivedRequest request = received.get();
        assertEquals("q=red%20shoes&page=2", request.query());
        assertEquals("session=abc", request.header("Cookie"));
        assertEquals("custom", request.header("X-Custom"));
        assertEquals("en-GB", request.header("Accept-Language"));
        assertNull(request.header("X-Other"));
    }

    @Test
    void legacyForwardedValuesSelectQueryCookiesAndHeaders() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(received, hits);
        Map<String, Object> forwardedValues = new LinkedHashMap<>();
        forwardedValues.put("QueryString", true);
        forwardedValues.put("CookiesForward", "whitelist");
        forwardedValues.put("CookieNames", List.of("session"));
        forwardedValues.put("Headers", List.of("Authorization"));
        DefaultCacheBehavior behavior = defaultBehavior("custom-origin");
        behavior.setForwardedValues(forwardedValues);
        Distribution created = createDistribution(customOriginDistribution(behavior));

        given()
            .header("Host", created.getDomainName())
            .header("Cookie", "session=abc; other=1")
            .header("Authorization", "Bearer t")
            .header("X-Custom", "custom")
            .header("Accept-Language", "en-GB")
            .header("User-Agent", "viewer-agent/1.0")
        .when()
            .get("/legacy?x=1&y=2")
        .then()
            .statusCode(200);

        ReceivedRequest request = received.get();
        assertEquals("x=1&y=2", request.query());
        assertEquals("session=abc", request.header("Cookie"));
        assertEquals("Bearer t", request.header("Authorization"));
        assertEquals("custom", request.header("X-Custom"));
        assertNull(request.header("Accept-Language"));
        assertEquals("Amazon CloudFront", request.header("User-Agent"));
        assertEquals("127.0.0.1:" + originServer.getAddress().getPort(), request.header("Host"));
    }

    /**
     * The viewer address CloudFront appends to {@code X-Forwarded-For} and sends as {@code CloudFront-Viewer-Address}
     * is the client Floci's TLS proxy accepted, with its port, and a direct connection's own address otherwise; the
     * viewer's own {@code X-Forwarded-For} doesn't change it.
     */
    @Test
    void theOriginGetsTheAddressOfAViewerThroughTheTlsProxy() throws Exception {
        AtomicReference<ReceivedRequest> received = new AtomicReference<>();
        startRecordingOrigin(received, new AtomicInteger());
        Distribution created = createDistribution(customOriginDistribution(policyBehavior(CACHING_DISABLED,
                CloudFrontService.MANAGED_ALL_VIEWER_AND_CLOUDFRONT_HEADERS_ORIGIN_REQUEST_POLICY_ID)));

        ViewerExchange proxied = viewerGet(PROXIED_VIEWER, created.getDomainName(), "/api/me");
        assertEquals(200, proxied.status(), proxied.response());
        assertEquals(VIEWER_FORWARDED_FOR + "," + PROXIED_VIEWER, received.get().header("X-Forwarded-For"));
        assertEquals(PROXIED_VIEWER + ":" + ProxyPeerConnections.CLIENT_PORT,
                received.get().header("CloudFront-Viewer-Address"));

        ViewerExchange direct = viewerGet(null, created.getDomainName(), "/api/me");
        assertEquals(200, direct.status(), direct.response());
        assertEquals(VIEWER_FORWARDED_FOR + ",127.0.0.1", received.get().header("X-Forwarded-For"));
        assertEquals("127.0.0.1:" + direct.viewerPort(), received.get().header("CloudFront-Viewer-Address"));
    }

    /**
     * A signed URL whose custom policy allows only the viewer's address admits a viewer through Floci's TLS proxy by
     * the client the proxy accepted, not by the proxy's loopback connection, and refuses a direct connection.
     */
    @Test
    void aSignedUrlForTheViewersAddressAdmitsTheViewerThroughTheTlsProxy() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        startRecordingOrigin(new AtomicReference<>(), hits);
        TrustedKey key = createTrustedKey();
        DefaultCacheBehavior behavior = policyBehavior(CACHING_DISABLED, null);
        behavior.setTrustedKeyGroups(List.of(key.keyGroupId()));
        Distribution created = createDistribution(customOriginDistribution(behavior));
        long expires = Instant.now().getEpochSecond() + 3600;
        String policy = "{\"Statement\":[{\"Resource\":\"*\",\"Condition\":{\"DateLessThan\":"
                + "{\"AWS:EpochTime\":" + expires + "},\"IpAddress\":{\"AWS:SourceIp\":\""
                + PROXIED_VIEWER + "/32\"}}}]}";
        String signedPath = "/private/file.txt?Policy=" + cfBase64(policy.getBytes(StandardCharsets.UTF_8))
                + "&Signature=" + key.sign(policy) + "&Key-Pair-Id=" + key.keyPairId();

        ViewerExchange proxied = viewerGet(PROXIED_VIEWER, created.getDomainName(), signedPath);
        assertEquals(200, proxied.status(), proxied.response());
        assertEquals(1, hits.get());

        ViewerExchange direct = viewerGet(null, created.getDomainName(), signedPath);
        assertEquals(403, direct.status(), direct.response());
        assertEquals(1, hits.get());
    }

    private Distribution createDistribution(Distribution distribution) {
        Distribution created = cloudFrontService.createDistribution(distribution, Map.of());
        cleanup.register(() -> cloudFrontService.removeDistribution(created.getId()));
        return created;
    }

    private ResponseHeadersPolicy createResponseHeadersPolicy(ResponseHeadersPolicy policy) {
        ResponseHeadersPolicy created = cloudFrontService.createResponseHeadersPolicy(policy);
        cleanup.register(() -> cloudFrontService.deleteResponseHeadersPolicy(created.getId(), created.getEtag()));
        return created;
    }

    private CachePolicy createCachePolicy(CachePolicy policy) {
        CachePolicy created = cloudFrontService.createCachePolicy(policy);
        cleanup.register(() -> cloudFrontService.deleteCachePolicy(created.getId(), created.getEtag()));
        return created;
    }

    private OriginRequestPolicy createOriginRequestPolicy(OriginRequestPolicy policy) {
        OriginRequestPolicy created = cloudFrontService.createOriginRequestPolicy(policy);
        cleanup.register(() -> cloudFrontService.deleteOriginRequestPolicy(created.getId(), created.getEtag()));
        return created;
    }

    private PublicKey createPublicKey(PublicKey key) {
        PublicKey created = cloudFrontService.createPublicKey(key);
        cleanup.register(() -> cloudFrontService.deletePublicKey(created.getId(), created.getEtag()));
        return created;
    }

    private KeyGroup createKeyGroup(KeyGroup group) {
        KeyGroup created = cloudFrontService.createKeyGroup(group);
        cleanup.register(() -> cloudFrontService.deleteKeyGroup(created.getId(), created.getEtag()));
        return created;
    }

    /** A new RSA key pair, its public key in a key group of its own. */
    private TrustedKey createTrustedKey() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        PublicKey publicKey = new PublicKey();
        publicKey.setName("pk-" + suffix);
        publicKey.setCallerReference("cr-" + suffix);
        publicKey.setEncodedKey("-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(keyPair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----");
        publicKey = createPublicKey(publicKey);
        KeyGroup keyGroup = new KeyGroup();
        keyGroup.setName("kg-" + suffix);
        keyGroup.setItems(List.of(publicKey.getId()));
        keyGroup = createKeyGroup(keyGroup);
        return new TrustedKey(keyPair, publicKey.getId(), keyGroup.getId());
    }

    /** A key pair whose public key {@code keyPairId} is in the key group {@code keyGroupId}. */
    private record TrustedKey(KeyPair keyPair, String keyPairId, String keyGroupId) {

        /** The SHA-1 RSA signature of {@code policy}, encoded as a signed URL carries it. */
        String sign(String policy) throws Exception {
            Signature signer = Signature.getInstance("SHA1withRSA");
            signer.initSign(keyPair.getPrivate());
            signer.update(policy.getBytes(StandardCharsets.UTF_8));
            return cfBase64(signer.sign());
        }
    }

    /**
     * Sends a GET for {@code pathAndQuery} to the distribution at {@code host} as Floci's TLS proxy carries it for
     * {@code client}, or directly when {@code client} is null, claiming in {@code X-Forwarded-For} to be
     * {@link #VIEWER_FORWARDED_FOR}.
     */
    private ViewerExchange viewerGet(String client, String host, String pathAndQuery) throws IOException {
        try (ProxyPeerConnections.Connection connection =
                     ProxyPeerConnections.connect(proxyPeers, RestAssured.port, client);
             Socket viewer = connection.socket()) {
            viewer.getOutputStream().write(("GET " + pathAndQuery + " HTTP/1.1\r\nHost: " + host
                    + "\r\nX-Forwarded-For: " + VIEWER_FORWARDED_FOR + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String response = new String(viewer.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new ViewerExchange(viewer.getLocalPort(), response);
        }
    }

    /** A viewer's raw response, and the local port of the connection it was read from. */
    private record ViewerExchange(int viewerPort, String response) {

        int status() {
            return Integer.parseInt(response.substring("HTTP/1.1 ".length(), "HTTP/1.1 ".length() + 3));
        }
    }

    private static void disconnectViewerBeforeOriginHeaders(String host, int requestIndex,
                                                            BlockingQueue<CountDownLatch> pendingResponses)
            throws Exception {
        CountDownLatch sendResponse = null;
        try (Socket viewer = new Socket("127.0.0.1", RestAssured.port)) {
            viewer.setSoLinger(true, 0);
            viewer.getOutputStream().write(("GET /disconnect/" + requestIndex + " HTTP/1.1\r\nHost: "
                    + host + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            sendResponse = pendingResponses.poll(5, TimeUnit.SECONDS);
            assertNotNull(sendResponse, "No origin connection for viewer " + requestIndex);
        } finally {
            if (sendResponse != null) {
                sendResponse.countDown();
            }
        }
    }

    private void startRecordingOrigin(AtomicReference<ReceivedRequest> received, AtomicInteger hits)
            throws IOException {
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange -> {
            hits.incrementAndGet();
            received.set(new ReceivedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestURI().getRawQuery(),
                    exchange.getRequestHeaders(),
                    exchange.getRequestBody().readAllBytes()));
            byte[] body = ("POST".equals(exchange.getRequestMethod()) ? "created" : "ok")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.getResponseHeaders().add("X-Origin-Method", exchange.getRequestMethod());
            exchange.getResponseHeaders().add("Set-Cookie", "session=renewed; Path=/; HttpOnly");
            exchange.sendResponseHeaders(
                    "POST".equals(exchange.getRequestMethod()) ? 201 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        originServer.start();
    }

    /**
     * An origin that counts its hits and holds every request open until the test releases it, so an
     * attempt ends only by the client's own read timeout rather than by racing a fixed origin delay.
     */
    private void startHoldingOrigin(AtomicInteger hits) throws IOException {
        originRelease = new CountDownLatch(1);
        CountDownLatch release = originRelease;
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        originServer.createContext("/", exchange -> {
            hits.incrementAndGet();
            holdUntilReleased(release);
            answerOriginBody(exchange);
        });
        originServer.start();
    }

    /** An origin that holds its first request until the retry arrives, then answers that one. */
    private void startHoldingOnlyTheFirstRequest(AtomicInteger hits) throws IOException {
        originRelease = new CountDownLatch(1);
        CountDownLatch retryArrived = originRelease;
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        originServer.createContext("/", exchange -> {
            if (hits.incrementAndGet() == 1) {
                holdUntilReleased(retryArrived);
            } else {
                retryArrived.countDown();
            }
            answerOriginBody(exchange);
        });
        originServer.start();
    }

    /**
     * Holds the request open until {@code release} opens, with a generous cap so a client that never
     * times out fails the assertion instead of hanging the suite.
     */
    private static void holdUntilReleased(CountDownLatch release) {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void answerOriginBody(HttpExchange exchange) {
        byte[] body = "origin-body".getBytes(StandardCharsets.UTF_8);
        try {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        } catch (IOException expected) {
            // The viewer gave up on this attempt after its read timeout, which the test triggers.
        } finally {
            exchange.close();
        }
    }

    /** An origin that answers every GET with {@code body}, with its length or chunked. */
    private void startServingOrigin(byte[] body, boolean withLength) throws IOException {
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, withLength ? body.length : 0);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        originServer.start();
    }

    /** An origin that answers a GET for {@code body} with the one {@code bytes=first-last} range asked for. */
    private void startRangeOrigin(byte[] body, AtomicReference<ReceivedRequest> received) throws IOException {
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", exchange -> {
            received.set(new ReceivedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders(), new byte[0]));
            exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
            String range = exchange.getRequestHeaders().getFirst("Range");
            if (range == null) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                String[] bounds = range.substring("bytes=".length()).split("-");
                int first = Integer.parseInt(bounds[0]);
                int last = Integer.parseInt(bounds[1]);
                exchange.getResponseHeaders().add("Content-Range", "bytes " + first + "-" + last + "/" + body.length);
                exchange.sendResponseHeaders(206, last - first + 1);
                exchange.getResponseBody().write(body, first, last - first + 1);
            }
            exchange.close();
        });
        originServer.start();
    }

    /**
     * POSTs {@code body} with {@code Transfer-Encoding: chunked} over a raw connection, since an HTTP
     * client library buffers a stream it is given and sends its length instead.
     */
    private static int postChunked(String host, String path, byte[] body) throws IOException {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            // A response that never comes fails the read instead of leaving it waiting.
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked"
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            for (int offset = 0; offset < body.length; offset += 8192) {
                int size = Math.min(8192, body.length - offset);
                out.write((Integer.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body, offset, size);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String statusLine = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    private Distribution customOriginDistribution(DefaultCacheBehavior behavior) {
        return customOriginDistribution(behavior, null);
    }

    private Distribution customOriginDistribution(DefaultCacheBehavior behavior,
                                                  List<Map<String, String>> customHeaders) {
        return customOriginDistribution(behavior, customHeaders, null, null);
    }

    private Distribution customOriginDistribution(DefaultCacheBehavior behavior,
                                                  List<Map<String, String>> customHeaders,
                                                  Integer readTimeoutSeconds,
                                                  Integer connectionAttempts) {
        return customOriginDistribution(behavior, customHeaders, readTimeoutSeconds, connectionAttempts, null);
    }

    private Distribution customOriginDistribution(DefaultCacheBehavior behavior,
                                                  List<Map<String, String>> customHeaders,
                                                  Integer readTimeoutSeconds,
                                                  Integer connectionAttempts,
                                                  Integer completionTimeoutSeconds) {
        Map<String, Object> originConfig = customOriginConfig(originServer.getAddress().getPort());
        if (readTimeoutSeconds != null) {
            originConfig.put("OriginReadTimeout", readTimeoutSeconds);
        }
        Origin customOrigin = new Origin();
        customOrigin.setId("custom-origin");
        customOrigin.setDomainName("127.0.0.1");
        customOrigin.setCustomOriginConfig(originConfig);
        customOrigin.setCustomHeaders(customHeaders);
        if (connectionAttempts != null) {
            customOrigin.setConnectionAttempts(connectionAttempts);
        }
        if (completionTimeoutSeconds != null) {
            customOrigin.setResponseCompletionTimeout(completionTimeoutSeconds);
        }
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(customOrigin));
        config.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        return distribution;
    }

    /**
     * The viewer's whole response, read from a raw socket, since a response the origin ends
     * midway is not one RestAssured can read.
     */
    private static byte[] readViewerResponse(String host, String path) throws Exception {
        try (Socket viewer = new Socket("127.0.0.1", RestAssured.port)) {
            viewer.setSoTimeout(15000);
            viewer.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            viewer.getOutputStream().flush();
            return viewer.getInputStream().readAllBytes();
        }
    }

    private static List<Map<String, String>> originVerifyHeader() {
        return List.of(new LinkedHashMap<>(Map.of(
                "HeaderName", "X-Origin-Verify", "HeaderValue", "s3cr3t")));
    }

    private static DefaultCacheBehavior policyBehavior(String cachePolicyId,
                                                       String originRequestPolicyId) {
        DefaultCacheBehavior behavior = allMethodsBehavior();
        behavior.setCachePolicyId(cachePolicyId);
        behavior.setOriginRequestPolicyId(originRequestPolicyId);
        return behavior;
    }

    private static DefaultCacheBehavior allMethodsBehavior() {
        DefaultCacheBehavior behavior = defaultBehavior("custom-origin");
        behavior.setAllowedMethods(List.of("GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"));
        behavior.setCachedMethods(List.of("GET", "HEAD"));
        return behavior;
    }

    private static String cfBase64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes)
                .replace('+', '-').replace('=', '_').replace('/', '~');
    }

    private record ReceivedRequest(String method, String path, String query, Headers headers,
                                   byte[] body) {
        String header(String name) {
            return headers.getFirst(name);
        }
    }

    private static void respond(HttpExchange exchange, AtomicReference<String> receivedQuery,
                                AtomicReference<String> receivedPath,
                                AtomicReference<String> receivedCustomHeader,
                                AtomicReference<String> receivedExpectHeader) throws IOException {
        receivedQuery.set(exchange.getRequestURI().getRawQuery());
        receivedPath.set(exchange.getRequestURI().getRawPath());
        receivedCustomHeader.set(exchange.getRequestHeaders().getFirst("X-Origin-Verify"));
        receivedExpectHeader.set(exchange.getRequestHeaders().getFirst("Expect"));
        exchange.getResponseHeaders().add("Content-Type", "text/plain");
        exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "https://viewer.example");
        exchange.getResponseHeaders().add("Cache-Control", "public, max-age=60");
        exchange.getResponseHeaders().add("ETag", "\"origin-etag\"");
        exchange.getResponseHeaders().add("X-Origin-Header", "preserved");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().add("Content-Length", "123");
            exchange.sendResponseHeaders(200, -1);
        } else {
            byte[] body = "origin-body".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    private static void respondWithPolicyHeaders(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/plain");
        exchange.getResponseHeaders().add(
                "Connection", "X-Hop, Strict-Transport-Security");
        exchange.getResponseHeaders().add("X-Hop", "origin-hop-value");
        exchange.getResponseHeaders().add(
                "Strict-Transport-Security", "max-age=1");
        exchange.getResponseHeaders().add("X-Remove", "remove-me");
        exchange.getResponseHeaders().add("X-Readd", "origin-readd");
        exchange.getResponseHeaders().add("X-Override", "origin-override");
        exchange.getResponseHeaders().add("X-Preserve", "origin-preserve");
        exchange.getResponseHeaders().add("Server", "origin-server");
        exchange.getResponseHeaders().add("Date", "Wed, 01 Jan 2020 00:00:00 GMT");
        exchange.getResponseHeaders().add("Server-Timing", "origin;dur=5");
        exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "https://origin.example");
        exchange.getResponseHeaders().add("Set-Cookie", "session=a");
        exchange.getResponseHeaders().add("Set-Cookie", "preference=b");
        byte[] body = "origin-policy-body".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static Map<String, String> policyHeader(String name, String value, boolean override) {
        return new LinkedHashMap<>(Map.of(
                "Header", name,
                "Value", value,
                "Override", Boolean.toString(override)));
    }

    private static Map<String, Object> customOriginConfig(int port) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("HTTPPort", String.valueOf(port));
        config.put("HTTPSPort", "443");
        config.put("OriginProtocolPolicy", "http-only");
        return config;
    }

    private static DefaultCacheBehavior defaultBehavior(String originId) {
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(originId);
        behavior.setViewerProtocolPolicy("allow-all");
        return behavior;
    }
}
