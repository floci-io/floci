package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An HTTP API names the verb in its route key, so {@code HEAD /x} is a route of its own and a
 * {@code HEAD} the container answers through the {@code @GET} handler is matched as
 * {@code GET /x}: it misses a {@code HEAD} route and hits a {@code GET} one. Each case here is told
 * apart by the method the in-process backend is asked for, since a {@code HEAD} answer carries no body.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HttpApiHeadRouteMatchingIntegrationTest {

    private static HttpServer backendServer;
    private static final AtomicInteger backendHits = new AtomicInteger();
    private static final AtomicReference<String> backendMethod = new AtomicReference<>();

    private static String apiId;

    @BeforeAll
    static void startBackend() throws Exception {
        backendServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backendServer.createContext("/", exchange -> {
            backendHits.incrementAndGet();
            backendMethod.set(exchange.getRequestMethod());
            byte[] body = "reached the integration".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backendServer.start();
    }

    @AfterAll
    static void stopBackend() {
        if (backendServer != null) {
            backendServer.stop(0);
        }
    }

    @Test
    @Order(1)
    void setup() {
        apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"http-api-head-route-test\",\"protocolType\":\"HTTP\"}")
                .when().post("/v2/apis").then().statusCode(201).extract().path("apiId");
        given().contentType(ContentType.JSON).body("{\"stageName\":\"test\"}")
                .when().post("/v2/apis/" + apiId + "/stages").then().statusCode(201);

        String backendUrl = "http://127.0.0.1:" + backendServer.getAddress().getPort();
        String integrationId = given().contentType(ContentType.JSON)
                .body("""
                        {"integrationType":"HTTP_PROXY","integrationUri":"%s","payloadFormatVersion":"1.0"}
                        """.formatted(backendUrl))
                .when().post("/v2/apis/" + apiId + "/integrations").then().statusCode(201)
                .extract().path("integrationId");

        for (String routeKey : new String[] { "GET /pets", "HEAD /headonly", "ANY /anyroute" }) {
            given().contentType(ContentType.JSON)
                    .body("{\"routeKey\":\"" + routeKey + "\",\"target\":\"integrations/" + integrationId + "\"}")
                    .when().post("/v2/apis/" + apiId + "/routes").then().statusCode(201);
        }
    }

    @Test
    @Order(2)
    void headRouteIsMatchedRatherThanTheGetRouteBesideIt() {
        backendHits.set(0);
        backendMethod.set(null);

        given().when().head("/execute-api/" + apiId + "/test/headonly").then().statusCode(200);
        assertEquals(1, backendHits.get(), "a HEAD must reach the integration behind its own route");
        assertEquals("HEAD", backendMethod.get(), "the HTTP_PROXY must forward the method it was routed as");

        backendHits.set(0);
        given().when().get("/execute-api/" + apiId + "/test/headonly").then().statusCode(404);
        assertEquals(0, backendHits.get(), "a GET has no route here, so HEAD cannot borrow one");
    }

    @Test
    @Order(3)
    void getRouteDoesNotAnswerAHead() {
        backendHits.set(0);

        // Only GET /pets exists, so the HEAD has no route of its own to fall back on either.
        given().when().head("/execute-api/" + apiId + "/test/pets").then().statusCode(404);
        assertEquals(0, backendHits.get());

        backendHits.set(0);
        backendMethod.set(null);
        given().when().get("/execute-api/" + apiId + "/test/pets").then().statusCode(200);
        assertEquals("GET", backendMethod.get(), "the GET route still answers a GET as it did before");
    }

    @Test
    @Order(4)
    void anyRouteCarriesTheHeadMethod() {
        backendHits.set(0);
        backendMethod.set(null);

        given().when().head("/execute-api/" + apiId + "/test/anyroute").then().statusCode(200);
        assertEquals(1, backendHits.get());
        assertEquals("HEAD", backendMethod.get(),
                "an ANY route takes the caller's verb rather than a name the route declares");
    }

    @Test
    @Order(9)
    void cleanup() {
        given().when().delete("/v2/apis/" + apiId).then().statusCode(204);
    }
}
