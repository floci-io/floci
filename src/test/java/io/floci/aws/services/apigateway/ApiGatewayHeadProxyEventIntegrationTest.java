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
}
