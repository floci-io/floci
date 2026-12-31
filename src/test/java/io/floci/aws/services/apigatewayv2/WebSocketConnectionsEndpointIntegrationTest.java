package io.floci.aws.services.apigatewayv2;

import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * A WebSocket API whose default execute-api endpoint is disabled answers a call to its {@code @connections} API
 * through that endpoint as the endpoint's host does, {@code 404}, and still serves it through a custom domain mapped
 * to the API: the developer guide disables the default endpoint "To ensure that clients can access your API only by
 * using a custom domain name".
 *
 * <p>The connection is registered with the connection manager as an upgrade registers one, without a socket, so a
 * call that reaches it is a GET, which reads the connection's record alone.
 */
@QuarkusTest
class WebSocketConnectionsEndpointIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String STAGE = "dev";

    @Inject
    WebSocketConnectionManager connections;

    private String apiId;
    private String domain;
    private String connectionId;

    @BeforeEach
    void createApiDomainAndConnection() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        apiId = given().contentType(ContentType.JSON)
                .body(Map.of("name", "connections-endpoint-" + suffix, "protocolType", "WEBSOCKET",
                        "routeSelectionExpression", "$request.body.action", "disableExecuteApiEndpoint", true))
                .post("/v2/apis").then().statusCode(201).body("disableExecuteApiEndpoint", equalTo(true))
                .extract().path("apiId");
        given().contentType(ContentType.JSON).body(Map.of("stageName", STAGE))
                .post("/v2/apis/" + apiId + "/stages").then().statusCode(201);
        domain = "connections-" + suffix + ".localhost.floci.io";
        given().contentType(ContentType.JSON).body("""
                        {"domainName":"%s","domainNameConfigurations":[
                            {"certificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/connections",
                             "endpointType":"REGIONAL","securityPolicy":"TLS_1_2"}]}
                        """.formatted(domain))
                .post("/v2/domainnames").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("apiId", apiId, "stage", STAGE))
                .post("/v2/domainnames/" + domain + "/apimappings").then().statusCode(201);
        connectionId = "Ep" + suffix + "w";
        long now = System.currentTimeMillis();
        connections.register(connectionId, new ConnectionInfo(connectionId, apiId, STAGE, REGION, now, now,
                "203.0.113.7", "connections-endpoint-test"));
    }

    @AfterEach
    void tearDown() {
        connections.unregister(connectionId);
        given().delete("/v2/domainnames/" + domain);
        given().delete("/v2/apis/" + apiId).then().statusCode(204);
    }

    /** No verb reaches a connection through the disabled endpoint: a DELETE leaves it connected. */
    @Test
    void aCallThroughTheDisabledDefaultEndpointIsNotFound() {
        for (String method : new String[]{"GET", "POST", "DELETE"}) {
            given().urlEncodingEnabled(false).when()
                    .request(method, "/execute-api/" + apiId + "/" + STAGE + "/@connections/" + connectionId)
                    .then().statusCode(404).body("message", equalTo("Not Found"));
        }

        given().urlEncodingEnabled(false).header("Host", domain).when().get("/@connections/" + connectionId)
                .then().statusCode(200).body("connectedAt", notNullValue());
    }
}
