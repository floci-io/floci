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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * A REST API gives a Lambda proxy integration the request path as the caller encoded it. Measured in us-east-1:
 * {@code GET /test/files/a%2Fb/c} on {@code /files/{proxy+}} arrives with {@code path} {@code /files/a%2Fb/c} and
 * {@code pathParameters.proxy} {@code a%2Fb/c}, and {@code /test/items/a%20b} on {@code /items/{id}} with
 * {@code id} {@code a%20b}: nothing in the path is decoded, an encoded slash included. AWS also puts the stage
 * in front of {@code requestContext.path}, which Floci does not yet, so only its encoding is checked here.
 */
@QuarkusTest
class ApiGatewayProxyEventEncodedPathIntegrationTest {

    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:encoded-path-echo";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    LambdaService lambdaService;

    private String apiId;

    @BeforeEach
    void createApi() {
        apiId = given().contentType(ContentType.JSON).body(Map.of("name", "encoded-path"))
                .post("/restapis").then().statusCode(201).extract().path("id");
        String rootId = given().get("/restapis/" + apiId + "/resources").then().extract().path("item[0].id");
        proxyTo(resource(resource(rootId, "files"), "{proxy+}"));
        proxyTo(resource(resource(rootId, "items"), "{id}"));
        given().contentType(ContentType.JSON).body(Map.of("stageName", "test"))
                .post("/restapis/" + apiId + "/deployments").then().statusCode(201);
        when(lambdaService.invokeTarget(anyString(), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenAnswer(invocation -> {
                    JsonNode event = MAPPER.readTree((byte[]) invocation.getArgument(2));
                    Map<String, Object> echoed = Map.of("path", event.path("path").asString(),
                            "contextPath", event.path("requestContext").path("path").asString(),
                            "pathParameters", event.path("pathParameters"));
                    return new InvokeResult(200, null, MAPPER.writeValueAsBytes(Map.of("statusCode", 200,
                            "body", MAPPER.writeValueAsString(echoed))), null, "encoded-path-request");
                });
    }

    @AfterEach
    void deleteApi() {
        given().delete("/restapis/" + apiId).then().statusCode(202);
    }

    @ParameterizedTest
    @CsvSource({
            "/files/a/b/c, proxy, a/b/c",
            "/files/a%2Fb/c, proxy, a%2Fb/c",
            "/files/a%2fb, proxy, a%2fb",
            "/files/a%252Fb, proxy, a%252Fb",
            "/files/a%20b, proxy, a%20b",
            "/files/a+b, proxy, a+b",
            "/files/caf%C3%A9/x, proxy, caf%C3%A9/x",
            "/items/a%20b, id, a%20b",
            "/items/a%3Fb, id, a%3Fb",
            "/items/caf%C3%A9, id, caf%C3%A9"})
    void theProxyEventKeepsThePathAsTheCallerEncodedIt(String path, String parameter, String value) {
        given().urlEncodingEnabled(false).get("/execute-api/" + apiId + "/test" + path)
                .then().statusCode(200)
                .body("path", equalTo(path))
                .body("contextPath", endsWith(path))
                .body("pathParameters." + parameter, equalTo(value));
    }

    @ParameterizedTest
    @CsvSource({"/files/a%2Fb/c, proxy, a%2Fb/c", "/items/a%20b, id, a%20b"})
    void aRequestToTheApisHostKeepsThePathAsEncodedToo(String path, String parameter, String value) {
        given().urlEncodingEnabled(false).header("Host", apiId + ".execute-api.localhost.floci.io:4566")
                .get("/test" + path)
                .then().statusCode(200)
                .body("path", equalTo(path))
                .body("contextPath", endsWith(path))
                .body("pathParameters." + parameter, equalTo(value));
    }

    private String resource(String parentId, String pathPart) {
        return given().contentType(ContentType.JSON).body(Map.of("pathPart", pathPart))
                .post("/restapis/" + apiId + "/resources/" + parentId).then().statusCode(201).extract().path("id");
    }

    private void proxyTo(String resourceId) {
        String method = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/ANY";
        given().contentType(ContentType.JSON).body(Map.of("authorizationType", "NONE")).put(method)
                .then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("type", "AWS_PROXY", "httpMethod", "POST",
                        "uri", "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/" + FUNCTION
                                + "/invocations"))
                .put(method + "/integration").then().statusCode(201);
    }
}
