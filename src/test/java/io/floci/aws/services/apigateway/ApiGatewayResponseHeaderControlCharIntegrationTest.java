package io.floci.aws.services.apigateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.RawHttpResponse;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.StringJoiner;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A REST API can copy the caller's query string into a response header: through a
 * {@code $context.responseOverride.header} assignment or a {@code responseParameters} mapping on a
 * MOCK or an HTTP integration response, and through a gateway response's
 * {@code gatewayresponse.header.*} mapping. A value holding CR, LF or another control character
 * besides tab is left out of the response. Before, Vert.x never answered such a request, and sent a
 * line break followed by a space as a folded header line.
 *
 * <p>The requests go over a plain socket and the response head is read as bytes, since an HTTP
 * client would unfold or refuse exactly what this checks.
 */
@QuarkusTest
class ApiGatewayResponseHeaderControlCharIntegrationTest {

    private static final String ECHO_OVERRIDE = "#set($context.responseOverride.header[\"X-Echo\"] = $input.params('h'))";

    /** Neither type is one Quarkus would pick for a response left with no Content-Type. */
    private static final String BACKEND_CONTENT_TYPE = "application/x-echo+json";
    private static final String GATEWAY_RESPONSE_CONTENT_TYPE = "text/html";

    private static HttpServer backend;

    private String apiId;

    @BeforeAll
    static void startBackend() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", ApiGatewayResponseHeaderControlCharIntegrationTest::echoQuery);
        backend.start();
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    /** Answers a JSON object with the decoded {@code h} and {@code ct} query parameters it was sent. */
    private static void echoQuery(HttpExchange exchange) throws IOException {
        StringJoiner fields = new StringJoiner(",", "{", "}");
        String query = exchange.getRequestURI().getRawQuery();
        for (String pair : query == null ? new String[0] : query.split("&")) {
            int equals = pair.indexOf('=');
            String name = equals < 0 ? pair : pair.substring(0, equals);
            if (name.equals("h") || name.equals("ct")) {
                String value = URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
                fields.add("\"" + name + "\":" + jsonString(value));
            }
        }
        byte[] response = fields.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", BACKEND_CONTENT_TYPE);
        exchange.sendResponseHeaders(200, response.length);
        try (OutputStream body = exchange.getResponseBody()) {
            body.write(response);
        }
    }

    private static String jsonString(String value) {
        StringBuilder json = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') {
                json.append('\\').append(c);
            } else if (c < ' ' || c == 0x7F) {
                json.append(String.format("\\u%04x", (int) c));
            } else {
                json.append(c);
            }
        }
        return json.append('"').toString();
    }

    @BeforeEach
    void createApi() {
        apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"response-header-control-chars\"}")
                .when().post("/restapis")
                .then().statusCode(201)
                .extract().path("id");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");

        String mock = method(rootId, "mock");
        given().contentType(ContentType.JSON)
                .body(Map.of("type", "MOCK", "requestTemplates", Map.of("application/json", "{\"statusCode\": 200}")))
                .when().put(mock + "/integration")
                .then().statusCode(201);
        integrationResponse(mock, ECHO_OVERRIDE + "{\"h\": \"$util.escapeJavaScript($input.params('h'))\"}");

        String http = method(rootId, "http");
        given().contentType(ContentType.JSON)
                .body(Map.of("type", "HTTP", "httpMethod", "GET",
                        "uri", "http://127.0.0.1:" + backend.getAddress().getPort() + "/echo",
                        "requestParameters", Map.of("integration.request.querystring.h", "method.request.querystring.h",
                                "integration.request.querystring.ct", "method.request.querystring.ct")))
                .when().put(http + "/integration")
                .then().statusCode(201);
        integrationResponse(http, ECHO_OVERRIDE + "$input.body");

        given().contentType(ContentType.JSON)
                .body(Map.of("responseParameters", Map.of("gatewayresponse.header.X-Gw", "method.request.querystring.h",
                                "gatewayresponse.header.Content-Type", "method.request.querystring.ct"),
                        "responseTemplates", Map.of(GATEWAY_RESPONSE_CONTENT_TYPE, "$context.error.messageString")))
                .when().put("/restapis/" + apiId + "/gatewayresponses/DEFAULT_4XX")
                .then().statusCode(201);

        String deploymentId = given().contentType(ContentType.JSON)
                .body("{}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body(Map.of("stageName", "test", "deploymentId", deploymentId))
                .when().post("/restapis/" + apiId + "/stages")
                .then().statusCode(201);
    }

    private String method(String rootId, String pathPart) {
        String resourceId = given().contentType(ContentType.JSON)
                .body(Map.of("pathPart", pathPart))
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");
        String method = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET";
        given().contentType(ContentType.JSON)
                .body(Map.of("authorizationType", "NONE", "requestParameters",
                        Map.of("method.request.querystring.h", false, "method.request.querystring.ct", false)))
                .when().put(method)
                .then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body(Map.of("responseParameters",
                        Map.of("method.response.header.X-Echo", false, "method.response.header.X-Map", false,
                                "method.response.header.Content-Type", false)))
                .when().put(method + "/responses/200")
                .then().statusCode(201);
        return method;
    }

    private static void integrationResponse(String method, String template) {
        given().contentType(ContentType.JSON)
                .body(Map.of("responseTemplates", Map.of("application/json", template),
                        "responseParameters", Map.of("method.response.header.X-Map", "integration.response.body.h",
                                "method.response.header.Content-Type", "integration.response.body.ct")))
                .when().put(method + "/integration/responses/200")
                .then().statusCode(201);
    }

    @AfterEach
    void deleteApi() {
        if (apiId != null) {
            given().when().delete("/restapis/" + apiId).then().statusCode(202);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "a%0D%0AX-Injected:%20yes", "a%0D%0A%20folded", "a%0D%0A%09folded", "a%0Db", "a%0Ab", "a%00b", "a%01b",
            "a%7Fb"
    })
    void leavesOutAMappedHeaderWhoseValueHoldsAControlCharacter(String value) throws IOException {
        RawHttpResponse mock = get("/mock?h=" + value);
        assertEquals(200, mock.status());
        assertNull(mock.header("X-Echo"));
        assertNull(mock.header("X-Map"));

        RawHttpResponse http = get("/http?h=" + value);
        assertEquals(200, http.status());
        assertNull(http.header("X-Echo"));
        assertNull(http.header("X-Map"));

        RawHttpResponse gatewayResponse = get("/missing?h=" + value);
        assertEquals(403, gatewayResponse.status());
        assertNull(gatewayResponse.header("X-Gw"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "a%09tab"})
    void keepsAMappedHeaderThatCanBeSent(String value) throws IOException {
        String expected = URLDecoder.decode(value, StandardCharsets.UTF_8);

        RawHttpResponse mock = get("/mock?h=" + value);
        assertEquals(expected, mock.header("X-Echo"));
        assertEquals(expected, mock.header("X-Map"));

        RawHttpResponse http = get("/http?h=" + value);
        assertEquals(expected, http.header("X-Echo"));
        assertEquals(expected, http.header("X-Map"));

        assertEquals(expected, get("/missing?h=" + value).header("X-Gw"));
    }

    @ParameterizedTest
    @CsvSource({"/http, " + BACKEND_CONTENT_TYPE, "/missing, " + GATEWAY_RESPONSE_CONTENT_TYPE})
    void answersTheDefaultContentTypeWhenTheMappedOneHoldsALineBreak(String path, String defaultContentType)
            throws IOException {
        RawHttpResponse injected = get(path + "?ct=text/plain%0D%0AX-Injected:%20yes");
        assertTrue(injected.header("Content-Type").startsWith(defaultContentType), injected.header("Content-Type"));

        RawHttpResponse plain = get(path + "?ct=text/plain");
        assertTrue(plain.header("Content-Type").startsWith("text/plain"), plain.header("Content-Type"));
    }

    @Test
    void answersJsonWhenTheGatewayResponseTemplateMediaTypeHoldsALineBreak() throws IOException {
        given().contentType(ContentType.JSON)
                .body(Map.of("responseTemplates", Map.of("text/html\r\nX-Injected: yes", "$context.error.messageString")))
                .when().put("/restapis/" + apiId + "/gatewayresponses/DEFAULT_4XX")
                .then().statusCode(201);

        RawHttpResponse missing = get("/missing");

        assertEquals(403, missing.status());
        assertTrue(missing.header("Content-Type").startsWith("application/json"), missing.header("Content-Type"));
    }

    @Test
    void sendsTheRestOfTheResponseWithoutTheHeader() throws IOException {
        RawHttpResponse mock = get("/mock?h=a%0D%0AX-Injected:%20yes");

        assertEquals(200, mock.status());
        assertTrue(mock.body().contains("X-Injected"), mock.body());
    }

    /** Sends the request and checks every header line of the answer stands alone, none of them injected. */
    private RawHttpResponse get(String pathAndQuery) throws IOException {
        RawHttpResponse response = RawHttpResponse.get(RestAssured.port, "/execute-api/" + apiId + "/test" + pathAndQuery);
        response.assertEveryHeaderLineStandsAlone();
        assertNull(response.header("X-Injected"));
        return response;
    }
}
