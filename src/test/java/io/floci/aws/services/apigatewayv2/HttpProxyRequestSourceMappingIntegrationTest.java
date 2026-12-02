package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class HttpProxyRequestSourceMappingIntegrationTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> HEADERS = List.of("x-order", "x-backend", "x-stage", "x-route", "x-api",
            "x-account", "x-path", "x-epoch", "x-missing", "x-missing-stage", "x-request-id", "x-extended-request-id");
    private final AtomicReference<JsonNode> received = new AtomicReference<>();
    private HttpServer backend;
    private String apiId;

    @BeforeEach
    void startBackend() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            ObjectNode request = MAPPER.createObjectNode();
            for (String header : HEADERS) {
                request.put(header, exchange.getRequestHeaders().getFirst(header));
            }
            request.put("path", exchange.getRequestURI().getPath());
            request.put("query", exchange.getRequestURI().getRawQuery());
            received.set(request);
            byte[] bytes = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        backend.start();
    }

    @AfterEach
    void cleanUp() {
        try {
            if (apiId != null) {
                given().delete("/v2/apis/" + apiId).then().statusCode(204);
            }
        } finally {
            if (backend != null) {
                backend.stop(0);
            }
        }
    }

    @Test
    void mapsBodyStageVariablesAndContextToHeadersQueryAndPath() {
        configureApi();
        long before = System.currentTimeMillis();
        invoke("{\"order\":{\"id\":\"o-42\"}}");
        JsonNode request = received.get();
        assertNotNull(request);
        assertEquals("o-42", request.path("x-order").asString());
        assertEquals("blue", request.path("x-backend").asString());
        assertEquals("test", request.path("x-stage").asString());
        assertEquals("POST /orders", request.path("x-route").asString());
        assertEquals(apiId, request.path("x-api").asString());
        assertEquals("000000000000", request.path("x-account").asString());
        assertEquals("/test/orders", request.path("x-path").asString());
        assertTrue(Long.parseLong(request.path("x-epoch").asString()) >= before - 1000);
        assertTrue(request.path("x-missing").isNull());
        assertTrue(request.path("x-missing-stage").isNull());
        assertEquals("/orders/o-42/test", request.path("path").asString());
        assertEquals("order=o-42", request.path("query").asString());
    }

    @Test
    void extendedRequestIdMatchesRequestIdAndResponseRequestId() {
        configureApi();
        String responseRequestId = invoke("{}");
        JsonNode request = received.get();
        String requestId = request.path("x-request-id").asString();
        assertFalse(requestId.isEmpty());
        assertEquals(requestId, request.path("x-extended-request-id").asString());
        assertEquals(requestId, responseRequestId);
    }

    @Test
    void requestIdOverrideReachesMappingsAndResponse() {
        configureApi();
        String override = UUID.randomUUID().toString();
        String responseRequestId = given().contentType(ContentType.JSON).header("x-amzn-RequestId", override)
                .body("{}").post("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200).extract().header("x-amzn-RequestId");
        JsonNode request = received.get();
        assertEquals(override, request.path("x-request-id").asString());
        assertEquals(override, request.path("x-extended-request-id").asString());
        assertEquals(override, responseRequestId);
    }

    @Test
    void invalidRequestIdOverrideIsReplacedInMappingsAndResponse() {
        configureApi();
        String responseRequestId = given().contentType(ContentType.JSON).header("x-amzn-RequestId", "not-a-uuid")
                .body("{}").post("/execute-api/" + apiId + "/test/orders")
                .then().statusCode(200).extract().header("x-amzn-RequestId");
        JsonNode request = received.get();
        assertTrue(responseRequestId.endsWith("_REPLACED_INVALID_REQUEST_ID"));
        assertEquals(responseRequestId, request.path("x-request-id").asString());
        assertEquals(responseRequestId, request.path("x-extended-request-id").asString());
    }

    @Test
    void bodyThatIsNotJsonSkipsBodyMappings() {
        configureApi();
        invoke("not json");
        JsonNode request = received.get();
        assertTrue(request.path("x-order").isNull());
        assertTrue(request.path("query").isNull());
        assertEquals("blue", request.path("x-backend").asString());
    }

    @Test
    void indexedBodyValueFillsAnEmbeddedPath() {
        configureApi(Map.of("overwrite:path", "/orders/$request.body.items[1].id/lines"));
        invoke("{\"items\":[{\"id\":\"i-1\"},{\"id\":\"i-2\"}]}");
        assertEquals("/orders/i-2/lines", received.get().path("path").asString());
    }

    @Test
    void wholeBodyCarryingALineBreakIsRejectedBeforeTheBackend() {
        configureApi(Map.of("overwrite:header.x-order", "$request.body"));
        invokeExpectingRejectedHeader("o-1\r\nX-Injected: 1", "x-order");
    }

    @Test
    void wholeBodyCarryingALineBreakIsRejectedWhenTheHostIsMapped() {
        configureApi(Map.of("overwrite:header.Host", "orders.internal",
                "overwrite:header.x-order", "$request.body"));
        invokeExpectingRejectedHeader("o-1\r\nX-Injected: 1", "x-order");
    }

    private void configureApi() {
        configureApi(Map.ofEntries(
                Map.entry("overwrite:header.x-order", "$request.body.order.id"),
                Map.entry("overwrite:header.x-backend", "$stageVariables.backend"),
                Map.entry("overwrite:header.x-stage", "$context.stage"),
                Map.entry("overwrite:header.x-route", "$context.routeKey"),
                Map.entry("overwrite:header.x-api", "$context.apiId"),
                Map.entry("overwrite:header.x-account", "$context.accountId"),
                Map.entry("overwrite:header.x-path", "$context.path"),
                Map.entry("overwrite:header.x-epoch", "$context.requestTimeEpoch"),
                Map.entry("overwrite:header.x-request-id", "$context.requestId"),
                Map.entry("overwrite:header.x-extended-request-id", "$context.extendedRequestId"),
                Map.entry("overwrite:header.x-missing", "$request.body.order.missing"),
                Map.entry("overwrite:header.x-missing-stage", "$stageVariables.missing"),
                Map.entry("overwrite:querystring.order", "$request.body.order.id"),
                Map.entry("overwrite:path", "/orders/$request.body.order.id/$context.stage")));
    }

    private void configureApi(Map<String, String> requestParameters) {
        apiId = HttpProxyApiFixtures.createProxyApi("request-source-mapping", "", "test", Map.of("backend", "blue"),
                "POST", backend.getAddress().getPort(), "/orders");
        String apiPath = "/v2/apis/" + apiId;
        String integrationId = given().get(apiPath + "/integrations").then().statusCode(200)
                .extract().path("items[0].integrationId");
        given().contentType(ContentType.JSON).body(Map.of("requestParameters", requestParameters))
                .patch(apiPath + "/integrations/" + integrationId).then().statusCode(200);
    }

    private String invoke(String body) {
        return given().contentType(ContentType.JSON).body(body)
                .post("/execute-api/" + apiId + "/test/orders").then().statusCode(200)
                .extract().header("x-amzn-RequestId");
    }

    private void invokeExpectingRejectedHeader(String body, String header) {
        given().contentType(ContentType.TEXT).body(body)
                .post("/execute-api/" + apiId + "/test/orders").then().statusCode(502)
                .body("message", equalTo("Bad Gateway: invalid request header value for " + header));
        assertNull(received.get());
    }
}
