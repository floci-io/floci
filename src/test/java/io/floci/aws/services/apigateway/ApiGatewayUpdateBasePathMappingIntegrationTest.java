package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class ApiGatewayUpdateBasePathMappingIntegrationTest {

    private static final String V1_MAPPING_OF_V2_API = "Mixing of REST APIs and HTTP APIs on the same domain name "
            + "can only be accomplished through API Gateway's V2 DomainName interface. Currently, WebSocket APIs can "
            + "only be attached to a domain name with other WebSocket APIs. This must also occur through API "
            + "Gateway's V2 DomainName interface.";

    @Test
    void testCreateAndUpdateBasePathMapping() {
        String apiId = createRestApi("mapping-api");
        given().contentType("application/json").body("{\"domainName\":\"mapping.example.test\"}").when().post("/domainnames").then().statusCode(201);
        String basePath = "v1";
        String stageBefore = "before";
        String createBody = "{\"basePath\":\"" + basePath + "\",\"restApiId\":\"" + apiId + "\",\"stage\":\"" + stageBefore + "\"}";
        given().contentType("application/json").body(createBody).when().post("/domainnames/mapping.example.test/basepathmappings").then().statusCode(201);
        patch("mapping.example.test", "v1", "/stage", "after").statusCode(200).body("basePath", equalTo(basePath)).body("restApiId", equalTo(apiId)).body("stage", equalTo("after"));
        given().when().get("/domainnames/mapping.example.test/basepathmappings/v1").then().statusCode(200).body("stage", equalTo("after"));
    }

    @Test
    void aV1MappingRefusesAnHttpOrWebSocketApi() {
        String restApiId = createRestApi("v1-refuses-rest");
        String webSocketApiId = createV2Api("v1-refuses-ws", "WEBSOCKET");
        String httpApiId = createV2Api("v1-refuses-http", "HTTP");
        given().contentType("application/json").body("{\"domainName\":\"v1-refuses.example.test\"}")
                .when().post("/domainnames").then().statusCode(201);

        for (String v2ApiId : new String[] {webSocketApiId, httpApiId}) {
            given().contentType("application/json")
                    .body("{\"basePath\":\"v2\",\"restApiId\":\"" + v2ApiId + "\",\"stage\":\"prod\"}")
                    .when().post("/domainnames/v1-refuses.example.test/basepathmappings")
                    .then().statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        }

        given().contentType("application/json")
                .body("{\"basePath\":\"v1\",\"restApiId\":\"" + restApiId + "\",\"stage\":\"prod\"}")
                .when().post("/domainnames/v1-refuses.example.test/basepathmappings").then().statusCode(201);
        for (String v2ApiId : new String[] {webSocketApiId, httpApiId}) {
            patch("v1-refuses.example.test", "v1", "/restApiId", v2ApiId)
                    .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        }
        given().when().get("/domainnames/v1-refuses.example.test/basepathmappings/v1")
                .then().statusCode(200).body("restApiId", equalTo(restApiId));
    }

    @Test
    void aWebSocketMappingTheV2ApiMadeCanOnlyBeRetargetedToARestApi() {
        String restApiId = createRestApi("retarget-rest");
        String webSocketApiId = createV2Api("retarget-ws", "WEBSOCKET");
        for (String stage : new String[] {"prod", "next"}) {
            given().contentType("application/json").body("{\"stageName\":\"" + stage + "\"}")
                    .when().post("/v2/apis/" + webSocketApiId + "/stages").then().statusCode(201);
        }
        given().contentType("application/json")
                .body("{\"domainName\":\"retarget-ws.example.test\","
                        + "\"domainNameConfigurations\":[{\"endpointType\":\"REGIONAL\"}]}")
                .when().post("/v2/domainnames").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"apiId\":\"" + webSocketApiId + "\",\"stage\":\"prod\",\"apiMappingKey\":\"ws\"}")
                .when().post("/v2/domainnames/retarget-ws.example.test/apimappings").then().statusCode(201);

        patch("retarget-ws.example.test", "ws", "/stage", "next")
                .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        // A patch that leaves the WebSocket target as it is is refused as well.
        patch("retarget-ws.example.test", "ws", "/stage", "prod")
                .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        patch("retarget-ws.example.test", "ws", "/restApiId", webSocketApiId)
                .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        patch("retarget-ws.example.test", "ws", "/restApiId", restApiId)
                .statusCode(200).body("restApiId", equalTo(restApiId));

        // The mapping is a REST mapping now, so another REST mapping can join it on the domain.
        given().contentType("application/json")
                .body("{\"basePath\":\"rest\",\"restApiId\":\"" + restApiId + "\",\"stage\":\"prod\"}")
                .when().post("/domainnames/retarget-ws.example.test/basepathmappings").then().statusCode(201);
    }

    private static String createRestApi(String name) {
        return given().contentType("application/json").body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis").then().statusCode(201).extract().path("id");
    }

    private static String createV2Api(String name, String protocolType) {
        String routeSelection = "WEBSOCKET".equals(protocolType)
                ? ",\"routeSelectionExpression\":\"$request.body.action\"" : "";
        return given().contentType("application/json")
                .body("{\"name\":\"" + name + "\",\"protocolType\":\"" + protocolType + "\"" + routeSelection + "}")
                .when().post("/v2/apis").then().statusCode(201).extract().path("apiId");
    }

    private static ValidatableResponse patch(String domainName, String basePath, String path, String value) {
        return given().contentType("application/json")
                .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"" + path + "\",\"value\":\""
                        + value + "\"}]}")
                .when().patch("/domainnames/" + domainName + "/basepathmappings/" + basePath).then();
    }
}
