package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A REST API hands a Lambda proxy integration the method the caller used, on each of the three
 * execute paths. A {@code HEAD} the container answers through the {@code @GET} method arrives as
 * {@code GET} in the event, which is what a function that branches on the method reads. The method
 * here is {@code ANY}, so the value also shows the fallback keeps the caller's verb rather than one
 * of the names the resource was declared under.
 */
@QuarkusTest
class ApiGatewayHeadProxyEventIntegrationTest {

    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:head-method-echo";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    LambdaService lambdaService;

    private String apiId;

    @BeforeEach
    void createApi() {
        apiId = given().contentType(ContentType.JSON).body(Map.of("name", "head-method"))
                .post("/restapis").then().statusCode(201).extract().path("id");
        String rootId = given().get("/restapis/" + apiId + "/resources").then().extract().path("item[0].id");
        String resourceId = given().contentType(ContentType.JSON).body(Map.of("pathPart", "items"))
                .post("/restapis/" + apiId + "/resources/" + rootId).then().statusCode(201).extract().path("id");
        String method = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/ANY";
        given().contentType(ContentType.JSON).body(Map.of("authorizationType", "NONE")).put(method)
                .then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("type", "AWS_PROXY", "httpMethod", "POST",
                        "uri", "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/" + FUNCTION
                                + "/invocations"))
                .put(method + "/integration").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("stageName", "test"))
                .post("/restapis/" + apiId + "/deployments").then().statusCode(201);
        when(lambdaService.invokeTarget(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenReturn(new InvokeResult(200, null,
                        "{\"statusCode\":200,\"body\":\"seen\"}".getBytes(StandardCharsets.UTF_8), null,
                        "head-method-request"));
    }

    @AfterEach
    void deleteApi() {
        given().delete("/restapis/" + apiId).then().statusCode(202);
    }

    @Test
    void everyExecutePathHandsTheFunctionTheHeadMethod() throws Exception {
        for (String path : List.of("/execute-api/" + apiId + "/test/items",
                "/_aws/execute-api/" + apiId + "/test/items",
                "/restapis/" + apiId + "/test/_user_request_/items")) {
            given().when().head(path).then().statusCode(200);
        }
        ArgumentCaptor<byte[]> events = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, times(3)).invokeTarget(anyString(), eq(FUNCTION), events.capture(),
                eq(InvocationType.RequestResponse));
        for (byte[] event : events.getAllValues()) {
            assertEquals("HEAD", MAPPER.readTree(event).path("httpMethod").asString());
        }
    }

    /**
     * The WebSocket {@code @connections} path is a management API, not a route, so a {@code HEAD} there
     * stays on the branch that answers it. Dispatched as a method of its own it would match the API's
     * {@code $default} route, which is the catch-all every unmatched path falls back to, and call an
     * integration for a URL AWS serves no route from. A connection that was never made is the case that
     * shows which answered: the branch reports it {@code 410}, a route would have returned what the
     * function said.
     */
    @Test
    void headToTheConnectionsApiAnswersTheConnectionBranchInsteadOfAnIntegration() {
        String wsApiId = given().contentType(ContentType.JSON)
                .body(Map.of("name", "head-connections", "protocolType", "WEBSOCKET",
                        "routeSelectionExpression", "$request.body.action"))
                .post("/v2/apis").then().statusCode(201).extract().path("apiId");
        try {
            String integrationId = given().contentType(ContentType.JSON)
                    .body(Map.of("integrationType", "AWS_PROXY", "integrationMethod", "POST",
                            "integrationUri", "arn:aws:lambda:us-east-1:000000000000:function:"
                                    + "head-method-echo/invocations"))
                    .post("/v2/apis/" + wsApiId + "/integrations").then().statusCode(201)
                    .extract().path("integrationId");
            given().contentType(ContentType.JSON)
                    .body(Map.of("routeKey", "$default", "target", "integrations/" + integrationId))
                    .post("/v2/apis/" + wsApiId + "/routes").then().statusCode(201);
            given().contentType(ContentType.JSON).body(Map.of("stageName", "test"))
                    .post("/v2/apis/" + wsApiId + "/stages").then().statusCode(201);

            String connections = "/execute-api/" + wsApiId + "/test/@connections/no-such-connection";
            given().when().get(connections).then().statusCode(410);
            given().when().head(connections).then().statusCode(410);
            verify(lambdaService, never()).invokeTarget(anyString(), anyString(), any(byte[].class),
                    any(InvocationType.class));
        } finally {
            given().delete("/v2/apis/" + wsApiId).then().statusCode(204);
        }
    }
}
