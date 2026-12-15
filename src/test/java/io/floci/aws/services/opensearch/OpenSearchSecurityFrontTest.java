package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.OwnedSecretKey;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.AwsRequestSigner;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// Binds ephemeral ports for a node and its front.
@ResourceLock(ParallelLocks.PORTS)
class OpenSearchSecurityFrontTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String USER_KEY = "AKIAUSERKEY000000001";
    private static final String USER_SECRET = "user-secret";
    private static final String USER_ARN = "arn:aws:iam::123456789012:user/alice";
    private static final String SESSION_KEY = "ASIASESSIONKEY000001";
    private static final String SESSION_SECRET = "session-secret";
    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/LambdaRole";
    private static final byte[] KEY_BYTES = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final String KEY = Base64.getEncoder().encodeToString(KEY_BYTES);
    private static final int MAX_BODY = 64;

    private final IamService iamService = mock(IamService.class);
    private final AtomicReference<String> nodeSaw = new AtomicReference<>();
    private final AtomicReference<MultiMap> nodeHeaders = new AtomicReference<>();
    private Vertx vertx;
    private HttpClient client;
    private OpenSearchSecurityFront front;

    private record Answered(int status, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        when(iamService.findSecretKeyInAnyAccount(USER_KEY, null))
                .thenReturn(Optional.of(new OwnedSecretKey(USER_SECRET, ACCOUNT)));
        when(iamService.resolveCallerArns(USER_KEY)).thenReturn(Optional.of(new CallerArns(USER_ARN, USER_ARN,
                CallerArns.TYPE_USER, "AIDAEXAMPLE", "alice", false, Map.of())));
        when(iamService.findSecretKeyInAnyAccount(SESSION_KEY, "token"))
                .thenReturn(Optional.of(new OwnedSecretKey(SESSION_SECRET, ACCOUNT)));
        when(iamService.resolveCallerArns(SESSION_KEY)).thenReturn(Optional.of(new CallerArns(
                "arn:aws:sts::123456789012:assumed-role/LambdaRole/fn", ROLE_ARN, CallerArns.TYPE_ASSUMED_ROLE,
                "AROAEXAMPLE:fn", null, false, Map.of())));

        vertx = Vertx.vertx();
        int nodePort = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
            nodeSaw.set(request.method() + " " + request.uri() + " " + body);
            nodeHeaders.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
            request.response().setStatusCode(201).end("indexed");
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        front = new OpenSearchSecurityFront(vertx, iamService, Clock.systemUTC(), "secured", REGION, KEY,
                "http://127.0.0.1:" + nodePort, MAX_BODY);
        front.start(0);
        client = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        front.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aRequestAnIamUserSignedReachesTheNodeAsThatUser() throws Exception {
        String body = "{\"title\":\"one\"}";

        Answered answer = send(HttpMethod.PUT, "/books/_doc/1?refresh=true", body,
                signed(AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion(REGION), "PUT",
                        "/books/_doc/1?refresh=true", body));

        assertEquals(201, answer.status());
        assertEquals("indexed", answer.body());
        assertEquals("PUT /books/_doc/1?refresh=true " + body, nodeSaw.get());
        JsonNode claims = claims(nodeHeaders.get().get("Authorization"));
        assertEquals(USER_ARN, claims.path("sub").asString());
        assertTrue(claims.path("roles").isMissingNode());
    }

    @Test
    void aRequestARoleSessionSignedReachesTheNodeAsTheRoleWithoutItsSessionToken() throws Exception {
        Answered answer = send(HttpMethod.GET, "/_cluster/health", "", signed(AwsRequestSigner.signedAs(SESSION_KEY,
                SESSION_SECRET, "es").inRegion(REGION).withSessionToken("token"), "GET", "/_cluster/health", ""));

        assertEquals(201, answer.status());
        JsonNode claims = claims(nodeHeaders.get().get("Authorization"));
        assertEquals(ROLE_ARN, claims.path("sub").asString());
        assertEquals(ROLE_ARN, claims.path("roles").path(0).asString());
        assertNull(nodeHeaders.get().get("X-Amz-Security-Token"));
    }

    @Test
    void aPresignedRequestReachesTheNodeAsItsSignerWithoutTheSignaturesParameters() throws Exception {
        URI presigned = AwsRequestSigner.signedAs(SESSION_KEY, SESSION_SECRET, "es").inRegion(REGION).presignedUri(
                "GET", URI.create("http://127.0.0.1:" + front.port() + "/_cluster/health"),
                Map.of("pretty", "true", "X-Amz-Security-Token", "token"), new byte[0]);

        Answered answer = send(HttpMethod.GET, presigned.getRawPath() + "?" + presigned.getRawQuery(), "", Map.of());

        assertEquals(201, answer.status());
        assertEquals("GET /_cluster/health?pretty=true ", nodeSaw.get());
        assertEquals(ROLE_ARN, claims(nodeHeaders.get().get("Authorization")).path("sub").asString());
    }

    @Test
    void aTokenAClientPresentsDoesNotReachTheNode() throws Exception {
        String captured = OpenSearchSecurityPlugin.token(KEY, new CallerArns(USER_ARN, USER_ARN, CallerArns.TYPE_USER,
                "AIDAEXAMPLE", "alice", false, Map.of()), Instant.now());

        send(HttpMethod.GET, "/", "", Map.of("Authorization", "bearer " + captured));

        assertNull(nodeHeaders.get().get("Authorization"), "the node takes only the tokens the front signs");
    }

    @Test
    void aRequestWithoutAGoodSignatureForEsInTheDomainsRegionGoesOnAsSent() throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("master:pass".getBytes(StandardCharsets.UTF_8));
        send(HttpMethod.GET, "/", "", Map.of("Authorization", basic));
        assertEquals(basic, nodeHeaders.get().get("Authorization"), "HTTP basic, for the plugin's user database");

        Map<String, AwsRequestSigner> refused = Map.of(
                "a stale secret", AwsRequestSigner.signedAs(USER_KEY, "wrong", "es").inRegion(REGION),
                "another Region", AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion("us-west-2"),
                "another service", AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "s3").inRegion(REGION));
        for (Map.Entry<String, AwsRequestSigner> signer : refused.entrySet()) {
            Map<String, String> headers = signed(signer.getValue(), "GET", "/", "");
            send(HttpMethod.GET, "/", "", headers);
            assertEquals(headers.get("Authorization"), nodeHeaders.get().get("Authorization"), signer.getKey());
        }
    }

    @Test
    void aSignatureThatDoesNotCoverTheBodySentGoesOnAsSent() throws Exception {
        Map<String, String> headers = signed(AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion(REGION),
                "POST", "/books/_search", "{\"size\":1}");

        send(HttpMethod.POST, "/books/_search", "{\"size\":1000}", headers);

        assertEquals(headers.get("Authorization"), nodeHeaders.get().get("Authorization"));
    }

    @Test
    void aBodyOverTheLimitIsRefusedWithoutReachingTheNode() throws Exception {
        Answered answer = send(HttpMethod.POST, "/_bulk", "x".repeat(MAX_BODY + 1), Map.of());

        assertEquals(413, answer.status());
        assertNull(nodeSaw.get());
        assertFalse(answer.body().contains("indexed"));
    }

    private Map<String, String> signed(AwsRequestSigner signer, String method, String pathAndQuery, String body)
            throws Exception {
        return new HashMap<>(signer.headersFor(method, URI.create("http://127.0.0.1:" + front.port() + pathAndQuery),
                Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private Answered send(HttpMethod method, String uri, String body, Map<String, String> headers) throws Exception {
        return client.request(new RequestOptions().setHost("127.0.0.1").setPort(front.port()).setMethod(method)
                        .setURI(uri))
                .compose(request -> {
                    headers.forEach(request::putHeader);
                    return request.send(Buffer.buffer(body));
                })
                .compose((HttpClientResponse response) -> response.body()
                        .map(answer -> new Answered(response.statusCode(), answer.toString())))
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    // The claims of a token the front signed with the domain's key; fails on any other.
    private static JsonNode claims(String authorization) throws Exception {
        assertTrue(authorization.startsWith("Bearer "), authorization);
        String[] parts = authorization.substring("Bearer ".length()).split("\\.");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY_BYTES, "HmacSHA256"));
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(
                mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII))), parts[2]);
        return JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
    }
}
