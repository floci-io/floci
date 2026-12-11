package io.floci.aws.services.apigateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.apigateway.ApiGatewayMethodParameters.methodDeclaring;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the REST (v1) {@code HTTP_PROXY} integration type: API Gateway forwards the request to an
 * arbitrary HTTP backend and relays the backend's response verbatim, with no VTL mapping and no
 * integration-response selection (AWS applies neither to {@code HTTP_PROXY}).
 *
 * <p>{@code putIntegration} already accepted {@code "type":"HTTP_PROXY"}, but dispatch handled only
 * {@code AWS_PROXY}/{@code AWS}/{@code MOCK} and fell through to a 500 "Unsupported integration
 * type": so a REST API fronting an HTTP microservice, the shape CDK's
 * {@code HttpIntegration}/{@code addProxy} emits, could be created but never invoked.
 */
@QuarkusTest
class ApiGatewayHttpProxyIntegrationTest {

    private static HttpServer backendServer;
    private static int backendPort;
    /** A port nothing is listening on, for the connection-failure case. */
    private static int deadPort;

    private static final AtomicReference<String> lastMethod = new AtomicReference<>();
    private static final AtomicReference<String> lastPath = new AtomicReference<>();
    private static final AtomicReference<String> lastQuery = new AtomicReference<>();
    private static final AtomicReference<String> lastBody = new AtomicReference<>();
    private static final AtomicReference<String> lastForwardedHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private static final AtomicReference<String> lastAmzDate = new AtomicReference<>();
    private static final AtomicReference<String> lastCallerAuthorization = new AtomicReference<>();
    private static final AtomicReference<String> lastHost = new AtomicReference<>();
    private static final AtomicReference<List<String>> lastTraceHeaders = new AtomicReference<>();

    private final List<String> createdApis = new ArrayList<>();

    @BeforeAll
    static void startBackend() throws IOException {
        backendServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backendServer.createContext("/", ApiGatewayHttpProxyIntegrationTest::handle);
        backendServer.start();
        backendPort = backendServer.getAddress().getPort();

        deadPort = FreePorts.anyInterfacePort();
    }

    @AfterAll
    static void stopBackend() {
        if (backendServer != null) backendServer.stop(0);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        lastMethod.set(exchange.getRequestMethod());
        lastPath.set(exchange.getRequestURI().getPath());
        lastQuery.set(exchange.getRequestURI().getQuery());
        lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        lastForwardedHeader.set(exchange.getRequestHeaders().getFirst("X-Forwarded-Tenant"));
        lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        lastAmzDate.set(exchange.getRequestHeaders().getFirst("X-Amz-Date"));
        lastCallerAuthorization.set(exchange.getRequestHeaders().getFirst("X-Caller-Authorization"));
        lastHost.set(exchange.getRequestHeaders().getFirst("Host"));
        List<String> trace = exchange.getRequestHeaders().get("X-Trace");
        lastTraceHeaders.set(trace == null ? null : List.copyOf(trace));

        // /missing exercises relaying a backend error status untouched.
        int status = exchange.getRequestURI().getPath().endsWith("/missing") ? 404 : 200;
        byte[] response = ("{\"from\":\"backend\",\"path\":\"" + exchange.getRequestURI().getPath() + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("X-Backend-Marker", "hit");
        // Two separate Set-Cookie lines, the canonical repeated response header. The Expires
        // attribute carries its own comma, so a comma-joined relay cannot be split back apart.
        exchange.getResponseHeaders().add("Set-Cookie",
                "session=abc; Path=/; Expires=Wed, 21 Oct 2026 07:28:00 GMT");
        exchange.getResponseHeaders().add("Set-Cookie", "tracking=xyz; Path=/");
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }

    private void resetRecordings() {
        lastMethod.set(null);
        lastPath.set(null);
        lastQuery.set(null);
        lastBody.set(null);
        lastForwardedHeader.set(null);
        lastAuthorization.set(null);
        lastAmzDate.set(null);
        lastCallerAuthorization.set(null);
        lastHost.set(null);
        lastTraceHeaders.set(null);
    }

    /**
     * Creates a REST API with a greedy {@code /{proxy+}} resource whose ANY method is an
     * HTTP_PROXY integration pointing at {@code targetUri}, deployed to stage {@code test}.
     */
    private String createProxyApi(String name, String targetUri, String requestParametersJson) {
        return createProxyApi(name, targetUri, requestParametersJson, "NONE");
    }

    private String createProxyApi(String name, String targetUri, String requestParametersJson,
                                  String authorizationType) {
        return createProxyApi(name, targetUri, requestParametersJson, authorizationType, "/{proxy+}", "ANY");
    }

    private String createProxyApi(String name, String targetUri, String requestParametersJson,
                                  String authorizationType, String resourcePath, String httpMethod) {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis")
                .then().statusCode(201).body("id", notNullValue())
                .extract().path("id");
        createdApis.add(apiId);

        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");

        String resourceId = rootId;
        for (String pathPart : resourcePath.substring(1).split("/")) {
            resourceId = given()
                    .contentType(ContentType.JSON)
                    .body(Map.of("pathPart", pathPart))
                    .when().post("/restapis/" + apiId + "/resources/" + resourceId)
                    .then().statusCode(201).extract().path("id");
        }

        Collection<String> mappingSources = requestParametersJson == null ? List.of()
                : JsonPath.from(requestParametersJson).<String, String>getMap("$").values();
        given().contentType(ContentType.JSON)
                .body(methodDeclaring(authorizationType, mappingSources))
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/" + httpMethod)
                .then().statusCode(201);

        String integrationBody = "{\"type\":\"HTTP_PROXY\",\"httpMethod\":\"ANY\",\"uri\":\"" + targetUri + "\""
                + (requestParametersJson == null ? "" : ",\"requestParameters\":" + requestParametersJson)
                + "}";
        given().contentType(ContentType.JSON)
                .body(integrationBody)
                .when().put("/restapis/" + apiId + "/resources/" + resourceId + "/methods/" + httpMethod + "/integration")
                .then().statusCode(201);

        createStage(apiId, deploy(apiId));

        return apiId;
    }

    private String backendUri() {
        return "http://127.0.0.1:" + backendPort + "/{proxy}";
    }

    private String importProxyApi(String spec) {
        String apiId = given()
                .contentType(ContentType.JSON)
                .queryParam("mode", "import")
                .body(String.format(Locale.ROOT, spec, backendPort))
                .when().post("/restapis")
                .then().statusCode(201)
                .extract().path("id");
        createdApis.add(apiId);
        return apiId;
    }

    private String deploy(String apiId) {
        return given()
                .contentType(ContentType.JSON)
                .body("{}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201)
                .extract().path("id");
    }

    private void createStage(String apiId, String deploymentId) {
        given()
                .contentType(ContentType.JSON)
                .body("{\"stageName\":\"test\",\"deploymentId\":\"" + deploymentId + "\"}")
                .when().post("/restapis/" + apiId + "/stages")
                .then().statusCode(201);
    }

    @AfterEach
    void cleanup() {
        for (String apiId : createdApis) {
            given().when().delete("/restapis/" + apiId).then().statusCode(202);
        }
        createdApis.clear();
    }

    @Test
    void forwardsPathAndQueryToTheBackendAndRelaysItsResponse() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-get-api", backendUri(), null);

        given()
                .when().get("/execute-api/" + apiId + "/test/orders/42?limit=5")
                .then().statusCode(200)
                .header("X-Backend-Marker", "hit")
                .body("from", Matchers.equalTo("backend"));

        assertEquals("GET", lastMethod.get());
        assertEquals("/orders/42", lastPath.get());
        assertEquals("limit=5", lastQuery.get());
    }

    @ParameterizedTest
    @CsvSource({
            "/{proxy+}, /checkpoint/status, /checkpoint/status",
            "/api/v1/auth/signup/{proxy+}, /api/v1/auth/signup/status, /status",
            "/api/v1/auth/signup/{proxy+}, /api/v1/auth/signup/checkpoint/status, /checkpoint/status"
    })
    void mapsOnlyTheGreedySuffixIntoTheIntegrationPath(String resourcePath, String requestPath,
                                                      String expectedSuffix) {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-greedy-path-api",
                "http://127.0.0.1:" + backendPort + "/api/v1/auth/signup/{proxy}",
                "{\"integration.request.path.proxy\":\"method.request.path.proxy\"}",
                "NONE", resourcePath, "ANY");

        given().when().get("/execute-api/" + apiId + "/test" + requestPath)
                .then().statusCode(200);

        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/auth/signup" + expectedSuffix, lastPath.get());
    }

    @Test
    void substitutesNestedGreedySuffixWithoutExplicitParameterMapping() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-implicit-greedy-api",
                "http://127.0.0.1:" + backendPort + "/files/{proxy}", null,
                "NONE", "/files/{proxy+}", "ANY");

        given().when().get("/execute-api/" + apiId + "/test/files/images/logo.png")
                .then().statusCode(200);

        assertEquals("/files/images/logo.png", lastPath.get());
    }

    @Test
    void mapsGreedyParameterWithADifferentName() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-named-greedy-api",
                "http://127.0.0.1:" + backendPort + "/static/{remainder}",
                "{\"integration.request.path.remainder\":\"method.request.path.rest\"}",
                "NONE", "/assets/{rest+}", "ANY");

        given().when().get("/execute-api/" + apiId + "/test/assets/images/logo.png")
                .then().statusCode(200);

        assertEquals("/static/images/logo.png", lastPath.get());
    }

    @Test
    void mapsOrdinaryNamedParameters() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-named-path-api",
                "http://127.0.0.1:" + backendPort + "/tenants/{tenant}/files/{file}",
                "{\"integration.request.path.tenant\":\"method.request.path.tenantId\","
                        + "\"integration.request.path.file\":\"method.request.path.fileId\"}",
                "NONE", "/accounts/{tenantId}/assets/{fileId}", "ANY");

        given().when().get("/execute-api/" + apiId + "/test/accounts/acme/assets/logo.png")
                .then().statusCode(200);

        assertEquals("/tenants/acme/files/logo.png", lastPath.get());
    }

    @Test
    void forwardsUnauthenticatedOptionsWithOnlyTheGreedySuffix() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-options-greedy-api",
                "http://127.0.0.1:" + backendPort + "/api/v1/auth/signup/{proxy}",
                "{\"integration.request.path.proxy\":\"method.request.path.proxy\"}",
                "NONE", "/api/v1/auth/signup/{proxy+}", "OPTIONS");

        given()
                .header("Origin", "https://example.com")
                .header("Access-Control-Request-Method", "GET")
                .when().options("/execute-api/" + apiId + "/test/api/v1/auth/signup/checkpoint/status")
                .then().statusCode(200);

        assertEquals("OPTIONS", lastMethod.get());
        assertEquals("/api/v1/auth/signup/checkpoint/status", lastPath.get());
        assertNull(lastAuthorization.get());
    }

    @Test
    void importsAndInvokesHttpProxyFromOpenApi() {
        resetRecordings();
        String spec = """
                {
                  "openapi": "3.0.1",
                  "info": { "title": "ImportedHttpProxy", "version": "1.0" },
                  "paths": {
                    "/orders/{proxy}": {
                      "get": {
                        "parameters": [
                          { "name": "proxy", "in": "path", "required": true,
                            "schema": { "type": "string" } }
                        ],
                        "x-amazon-apigateway-integration": {
                          "type": "http_proxy",
                          "httpMethod": "GET",
                          "uri": "http://127.0.0.1:%d/{proxy}"
                        }
                      }
                    }
                  }
                }
                """;

        String apiId = importProxyApi(spec);
        String deploymentId = deploy(apiId);
        createStage(apiId, deploymentId);

        given()
                .when().get("/execute-api/" + apiId + "/test/orders/42")
                .then()
                .statusCode(200)
                .body("from", Matchers.equalTo("backend"));

        assertEquals("/42", lastPath.get());
    }

    @Test
    void forwardsRequestBodyOnPost() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-post-api", backendUri(), null);

        given()
                .contentType(ContentType.JSON)
                .body("{\"symbol\":\"ACME\"}")
                .when().post("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200);

        assertEquals("POST", lastMethod.get());
        assertEquals("/orders", lastPath.get());
        assertEquals("{\"symbol\":\"ACME\"}", lastBody.get());
    }

    // AWS forwards a DELETE body like any other (e.g. a batch delete taking a list of ids), and
    // every execute-api URL form reaches the same dispatch, so each must hand the body over.
    @ParameterizedTest
    @CsvSource({
            "/execute-api/{apiId}/test/orders",
            "/_aws/execute-api/{apiId}/test/orders",
            "/restapis/{apiId}/test/_user_request_/orders",
    })
    void forwardsRequestBodyOnDelete(String urlTemplate) {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-delete-api", backendUri(), null);

        given()
                .contentType(ContentType.JSON)
                .body("{\"ids\":[\"a\",\"b\"]}")
                .when().delete(urlTemplate.replace("{apiId}", apiId))
                .then().statusCode(200);

        assertEquals("DELETE", lastMethod.get());
        assertEquals("/orders", lastPath.get());
        assertEquals("{\"ids\":[\"a\",\"b\"]}", lastBody.get());
    }

    @Test
    void deleteWithoutBodyStillReachesTheBackend() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-delete-empty-api", backendUri(), null);

        given()
                .when().delete("/execute-api/" + apiId + "/test/orders/42")
                .then().statusCode(200);

        assertEquals("DELETE", lastMethod.get());
        assertEquals("", lastBody.get());
    }

    @Test
    void relaysBackendErrorStatusVerbatim() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-error-api", backendUri(), null);

        // HTTP_PROXY performs no integration-response selection, so a backend 404 must reach the
        // caller as a 404 carrying the backend's own body, not be remapped to a gateway error.
        given()
                .when().get("/execute-api/" + apiId + "/test/orders/missing")
                .then().statusCode(404)
                .body("from", Matchers.equalTo("backend"));
    }

    @Test
    void unreachableBackendYields502() {
        String apiId = createProxyApi("http-proxy-dead-api", "http://127.0.0.1:" + deadPort + "/{proxy}", null);

        given()
                .when().get("/execute-api/" + apiId + "/test/anything")
                .then().statusCode(502);
    }

    @Test
    void appliesIntegrationRequestParameterMappingToOutgoingHeaders() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-params-api", backendUri(),
                "{\"integration.request.header.X-Forwarded-Tenant\":\"method.request.querystring.tenant\"}");

        given()
                .when().get("/execute-api/" + apiId + "/test/orders?tenant=acme")
                .then().statusCode(200);

        assertEquals("acme", lastForwardedHeader.get());
    }

    @Test
    void forwardsAuthorizationHeaderUnchangedOnNoneAuthRoute() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-auth-passthrough-api", backendUri(), null);

        // A NONE-auth route must not have SigV4 applied to it; the caller's Authorization header is
        // the backend's to interpret and has to arrive byte-for-byte.
        given()
                .header("Authorization", "Bearer caller-supplied-token")
                .when().get("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200);

        assertEquals("Bearer caller-supplied-token", lastAuthorization.get());
    }

    @Test
    void dropsAuthorizationHeaderOnAwsIamRoute() throws Exception {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-iam-auth-api", backendUri(), null, "AWS_IAM");
        String path = "/execute-api/" + apiId + "/test/orders";
        Map<String, String> signed = ExecuteApiRequestSigner.signedHeaders(
                "GET", path, Map.of(), "localhost:" + RestAssured.port, null,
                "test", "test", "us-east-1", Instant.now());

        // AWS drops Authorization on its way to the integration when the method is AWS_IAM; the
        // rest of the signed request, X-Amz-Date included, still reaches the backend.
        given().headers(signed)
                .when().get(path)
                .then().statusCode(200);

        assertEquals("/orders", lastPath.get());
        assertNull(lastAuthorization.get());
        assertEquals(signed.get("X-Amz-Date"), lastAmzDate.get());
    }

    @Test
    void methodRequestAuthorizationStillResolvesInParameterMappingOnAwsIamRoute() throws Exception {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-iam-auth-mapping-api", backendUri(),
                "{\"integration.request.header.X-Caller-Authorization\":\"method.request.header.Authorization\"}",
                "AWS_IAM");
        String path = "/execute-api/" + apiId + "/test/orders";
        Map<String, String> signed = ExecuteApiRequestSigner.signedHeaders(
                "GET", path, Map.of(), "localhost:" + RestAssured.port, null,
                "test", "test", "us-east-1", Instant.now());

        // Only the header the integration receives is dropped: the method request still carries
        // Authorization, so an explicit mapping from it resolves as it did before.
        given().headers(signed)
                .when().get(path)
                .then().statusCode(200);

        assertEquals(signed.get("Authorization"), lastCallerAuthorization.get());
        assertNull(lastAuthorization.get());
    }

    @Test
    void dropsSigV4AuthorizationHeaderOnNoneAuthRoute() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-sigv4-none-api", backendUri(), null);

        // No signature is verified on a NONE route, but AWS still drops an Authorization header
        // that carries one.
        given()
                .header("Authorization", "AWS4-HMAC-SHA256 "
                        + "Credential=test/20260928/us-east-1/execute-api/aws4_request, "
                        + "SignedHeaders=host;x-amz-date, Signature=abc123")
                .when().get("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200);

        assertEquals("/orders", lastPath.get());
        assertNull(lastAuthorization.get());
    }

    @Test
    void doesNotForwardTheInboundHostHeaderToTheBackend() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-host-api", backendUri(), null);

        given()
                .when().get("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200);

        // Host is hop-by-hop for this proxy: the backend must see its own authority, not the
        // gateway's, or virtual-hosted backends route the request to the wrong vhost.
        assertTrue(lastHost.get() != null && lastHost.get().contains(String.valueOf(backendPort)),
                "backend should see its own Host authority, saw: " + lastHost.get());
    }

    @Test
    void repeatedQueryParametersReachTheBackendSeparately() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-multi-query-api", backendUri(), null);

        given()
                .when().get("/execute-api/" + apiId + "/test/orders?tag=a&tag=b&limit=5")
                .then().statusCode(200);

        // AWS documents HTTP_PROXY as passing the request through, and multi-valued query strings
        // are explicitly supported. Collapsing these to "tag=a,b" is a different request: most
        // frameworks parse it as one value containing a comma, not as two values.
        //
        // Asserted per parameter rather than on the whole query string: the relative order of two
        // differently named parameters is not part of the contract and is not stable across runs.
        // The order of repeated values for one name is, and is checked.
        Map<String, List<String>> received = parseQuery(lastQuery.get());
        assertEquals(List.of("a", "b"), received.get("tag"));
        assertEquals(List.of("5"), received.get("limit"));
    }

    /** Query string to name → values, preserving the order values appear in for a given name. */
    private static Map<String, List<String>> parseQuery(String query) {
        Map<String, List<String>> parsed = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) return parsed;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            parsed.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        return parsed;
    }

    @Test
    void repeatedRequestHeadersReachTheBackendSeparately() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-multi-header-api", backendUri(), null);

        given()
                .header("X-Trace", "first")
                .header("X-Trace", "second")
                .when().get("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200);

        assertEquals(List.of("first", "second"), lastTraceHeaders.get());
    }

    @Test
    void repeatedResponseHeadersRelayToTheCallerSeparately() {
        resetRecordings();
        String apiId = createProxyApi("http-proxy-multi-response-header-api", backendUri(), null);

        List<String> cookies = given()
                .when().get("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200)
                .extract().headers().getValues("Set-Cookie");

        assertEquals(2, cookies.size(), "expected both Set-Cookie headers, got: " + cookies);
        assertTrue(cookies.contains("session=abc; Path=/; Expires=Wed, 21 Oct 2026 07:28:00 GMT"),
                "session cookie should relay with its Expires comma intact, got: " + cookies);
        assertTrue(cookies.contains("tracking=xyz; Path=/"), "got: " + cookies);
    }
}
