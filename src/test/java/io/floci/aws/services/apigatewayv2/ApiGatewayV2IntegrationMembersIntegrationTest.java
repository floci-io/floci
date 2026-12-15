package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ApiGatewayV2IntegrationMembersIntegrationTest {

    private static final String AMZ_JSON = "application/x-amz-json-1.1";
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260519/us-east-1/apigatewayv2/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void restReturnsPassthroughBehaviorContentHandlingAndDefaultConnectionType() {
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"int-members\",\"protocolType\":\"WEBSOCKET\","
                        + "\"routeSelectionExpression\":\"$request.body.action\"}")
                .when().post("/v2/apis").then().statusCode(201).extract().path("apiId");

        String integrationId = given().contentType(ContentType.JSON)
                .body("""
                        {"integrationType":"HTTP_PROXY","integrationUri":"https://example.com",
                         "passthroughBehavior":"WHEN_NO_MATCH","contentHandlingStrategy":"CONVERT_TO_TEXT"}
                        """)
                .when().post("/v2/apis/" + apiId + "/integrations")
                .then().statusCode(201)
                .body("connectionType", equalTo("INTERNET"))
                .extract().path("integrationId");

        given().when().get("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then().statusCode(200)
                .body("connectionType", equalTo("INTERNET"))
                .body("passthroughBehavior", equalTo("WHEN_NO_MATCH"))
                .body("contentHandlingStrategy", equalTo("CONVERT_TO_TEXT"));

        given().contentType(ContentType.JSON)
                .body("{\"passthroughBehavior\":\"NEVER\",\"contentHandlingStrategy\":\"CONVERT_TO_BINARY\"}")
                .when().patch("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then().statusCode(200);

        given().when().get("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then().statusCode(200)
                .body("passthroughBehavior", equalTo("NEVER"))
                .body("contentHandlingStrategy", equalTo("CONVERT_TO_BINARY"));
    }

    @Test
    void aNonStringMemberIsRefusedAndChangesNothing() {
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"int-members-bad\",\"protocolType\":\"WEBSOCKET\","
                        + "\"routeSelectionExpression\":\"$request.body.action\"}")
                .when().post("/v2/apis").then().statusCode(201).extract().path("apiId");
        String integrations = "/v2/apis/" + apiId + "/integrations";
        String integrationId = given().contentType(ContentType.JSON)
                .body("{\"integrationType\":\"MOCK\",\"passthroughBehavior\":\"WHEN_NO_MATCH\"}")
                .when().post(integrations).then().statusCode(201).extract().path("integrationId");

        given().contentType(ContentType.JSON)
                .body("{\"passthroughBehavior\":\"NEVER\",\"contentHandlingStrategy\":123}")
                .when().patch(integrations + "/" + integrationId).then().statusCode(400);
        given().contentType(ContentType.JSON)
                .body("{\"integrationType\":\"MOCK\",\"passthroughBehavior\":123}")
                .when().post(integrations).then().statusCode(400);

        given().when().get(integrations + "/" + integrationId).then().statusCode(200)
                .body("passthroughBehavior", equalTo("WHEN_NO_MATCH"));
    }

    @Test
    void json11ReturnsPassthroughBehaviorContentHandlingAndDefaultConnectionType() {
        String apiId = given().contentType(AMZ_JSON)
                .header("X-Amz-Target", "AmazonApiGatewayV2.CreateApi").header("Authorization", AUTH)
                .body("{\"Name\":\"int-members-json11\",\"ProtocolType\":\"WEBSOCKET\","
                        + "\"RouteSelectionExpression\":\"$request.body.action\"}")
                .when().post("/").then().statusCode(201).extract().path("ApiId");

        String integrationId = given().contentType(AMZ_JSON)
                .header("X-Amz-Target", "AmazonApiGatewayV2.CreateIntegration").header("Authorization", AUTH)
                .body("{\"ApiId\":\"" + apiId + "\",\"IntegrationType\":\"HTTP_PROXY\","
                        + "\"IntegrationUri\":\"https://example.com\",\"PassthroughBehavior\":\"NEVER\","
                        + "\"ContentHandlingStrategy\":\"CONVERT_TO_TEXT\"}")
                .when().post("/").then().statusCode(201).extract().path("IntegrationId");

        given().contentType(AMZ_JSON)
                .header("X-Amz-Target", "AmazonApiGatewayV2.GetIntegration").header("Authorization", AUTH)
                .body("{\"ApiId\":\"" + apiId + "\",\"IntegrationId\":\"" + integrationId + "\"}")
                .when().post("/").then().statusCode(200)
                .body("ConnectionType", equalTo("INTERNET"))
                .body("PassthroughBehavior", equalTo("NEVER"))
                .body("ContentHandlingStrategy", equalTo("CONVERT_TO_TEXT"));
    }

    @Test
    void httpApiDoesNotReturnWebSocketOnlyMembers() {
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"int-members-http\",\"protocolType\":\"HTTP\"}")
                .when().post("/v2/apis").then().statusCode(201).extract().path("apiId");

        String integrationId = given().contentType(ContentType.JSON)
                .body("""
                        {"integrationType":"HTTP_PROXY","integrationUri":"https://example.com",
                         "passthroughBehavior":"WHEN_NO_MATCH","contentHandlingStrategy":"CONVERT_TO_TEXT"}
                        """)
                .when().post("/v2/apis/" + apiId + "/integrations")
                .then().statusCode(201).extract().path("integrationId");

        given().contentType(ContentType.JSON)
                .body("{\"passthroughBehavior\":\"NEVER\",\"contentHandlingStrategy\":\"CONVERT_TO_BINARY\"}")
                .when().patch("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then().statusCode(200);

        given().when().get("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then().statusCode(200)
                .body("connectionType", equalTo("INTERNET"))
                .body("passthroughBehavior", nullValue())
                .body("contentHandlingStrategy", nullValue());
    }
}
