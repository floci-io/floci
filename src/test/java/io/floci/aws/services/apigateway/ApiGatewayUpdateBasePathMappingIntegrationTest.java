package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.ApiGatewayRequests.createRestApi;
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
        String apiId = createRestApi("mapping-api", "before", "after");
        createDomain("mapping.example.test");
        createMapping("mapping.example.test", "v1", apiId, "before");
        patch("mapping.example.test", "v1", "/stage", "after").statusCode(200).body("basePath", equalTo("v1")).body("restApiId", equalTo(apiId)).body("stage", equalTo("after"));
        given().when().get("/domainnames/mapping.example.test/basepathmappings/v1").then().statusCode(200).body("stage", equalTo("after"));
    }

    @Test
    void aV1MappingRefusesAnHttpOrWebSocketApi() {
        String restApiId = createRestApi("v1-refuses-rest", "prod");
        String webSocketApiId = createV2Api("v1-refuses-ws", "WEBSOCKET");
        String httpApiId = createV2Api("v1-refuses-http", "HTTP");
        createDomain("v1-refuses.example.test");

        for (String v2ApiId : new String[] {webSocketApiId, httpApiId}) {
            postMapping("v1-refuses.example.test", "v2", v2ApiId, "prod")
                    .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        }

        createMapping("v1-refuses.example.test", "v1", restApiId);
        for (String v2ApiId : new String[] {webSocketApiId, httpApiId}) {
            patch("v1-refuses.example.test", "v1", "/restapiId", v2ApiId)
                    .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        }
        given().when().get("/domainnames/v1-refuses.example.test/basepathmappings/v1")
                .then().statusCode(200).body("restApiId", equalTo(restApiId));
    }

    @Test
    void aWebSocketMappingTheV2ApiMadeCanOnlyBeRetargetedToARestApi() {
        String restApiId = createRestApi("retarget-rest", "prod");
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
        patch("retarget-ws.example.test", "ws", "/restapiId", webSocketApiId)
                .statusCode(400).body("message", equalTo(V1_MAPPING_OF_V2_API));
        patch("retarget-ws.example.test", "ws", "/restapiId", restApiId)
                .statusCode(200).body("restApiId", equalTo(restApiId));

        // The mapping is a REST mapping now, so another REST mapping can join it on the domain.
        createMapping("retarget-ws.example.test", "rest", restApiId);
    }

    @Test
    void aPatchTakesOnlyAReplaceOfThePathsAwsDocuments() {
        String restApiId = createRestApi("patch-paths-rest", "prod");
        createDomain("patch-paths.example.test");
        createMapping("patch-paths.example.test", "v1", restApiId);

        for (String path : new String[] {"/restApiId", "/RestApiId", "/unknown"}) {
            patch("patch-paths.example.test", "v1", path, restApiId).statusCode(400)
                    .body("message", equalTo("Invalid patch path  '" + path + "' specified for op 'replace'. "
                            + "Must be one of: [/basePath, /restapiId, /stage]"));
        }
        for (String op : new String[] {"add", "remove"}) {
            patch("patch-paths.example.test", "v1", op, "/stage", "prod").statusCode(400)
                    .body("message", equalTo("Invalid patch path  '/stage' specified for op '" + op
                            + "'. Please choose supported operations"));
        }
    }

    @Test
    void aBasePathPatchMovesTheMappingOverOneAlreadyThere() {
        String first = createRestApi("move-first", "prod");
        String second = createRestApi("move-second", "prod");
        createDomain("move.example.test");
        createMapping("move.example.test", "one", first);
        createMapping("move.example.test", "two", second);

        patch("move.example.test", "one", "/basePath", "three").statusCode(200)
                .body("basePath", equalTo("three")).body("restApiId", equalTo(first));
        given().when().get("/domainnames/move.example.test/basepathmappings/one").then().statusCode(404);

        // AWS replaces a mapping already at the new base path.
        patch("move.example.test", "three", "/basePath", "two").statusCode(200);
        given().when().get("/domainnames/move.example.test/basepathmappings/two")
                .then().statusCode(200).body("restApiId", equalTo(first));

        patch("move.example.test", "two", "/basePath", "(none)").statusCode(200).body("basePath", equalTo("(none)"));
        for (String value : new String[] {"", "a/b"}) {
            patch("move.example.test", "(none)", "/basePath", value).statusCode(404)
                    .body("message", equalTo("Invalid base path mapping identifier specified"));
        }
        given().when().get("/domainnames/move.example.test/basepathmappings")
                .then().statusCode(200).body("item.size()", equalTo(1)).body("item[0].basePath", equalTo("(none)"));
    }

    @Test
    void aV1MappingNeedsARestApiAndAStageThatExist() {
        String apiId = createRestApi("exists-rest", "prod");
        String otherApiId = createRestApi("exists-other", "dev");
        createDomain("exists.example.test");

        postMapping("exists.example.test", "a", "abcde12345", "prod")
                .statusCode(400).body("message", equalTo("Invalid REST API identifier specified"));
        postMapping("exists.example.test", "b", apiId, "nope")
                .statusCode(400).body("message", equalTo("Invalid stage identifier specified"));
        // Without a stage, callers name it in the request path.
        postMapping("exists.example.test", "c", apiId, null).statusCode(201);

        createMapping("exists.example.test", "v1", apiId);
        patch("exists.example.test", "v1", "/restapiId", "abcde12345")
                .statusCode(400).body("message", equalTo("Invalid REST API identifier specified"));
        patch("exists.example.test", "v1", "/stage", "nope")
                .statusCode(400).body("message", equalTo("Invalid stage identifier specified"));
        // The other API has no prod stage, which the mapping keeps naming.
        patch("exists.example.test", "v1", "/restapiId", otherApiId)
                .statusCode(400).body("message", equalTo("Invalid stage identifier specified"));
        given().when().get("/domainnames/exists.example.test/basepathmappings/v1")
                .then().statusCode(200).body("restApiId", equalTo(apiId)).body("stage", equalTo("prod"));
    }

    private static void createDomain(String domainName) {
        given().contentType("application/json").body("{\"domainName\":\"" + domainName + "\"}")
                .when().post("/domainnames").then().statusCode(201);
    }

    private static void createMapping(String domainName, String basePath, String restApiId) {
        createMapping(domainName, basePath, restApiId, "prod");
    }

    private static void createMapping(String domainName, String basePath, String restApiId, String stage) {
        postMapping(domainName, basePath, restApiId, stage).statusCode(201);
    }

    /** Posts a mapping; a null {@code stage} leaves the field out. */
    private static ValidatableResponse postMapping(String domainName, String basePath, String restApiId,
                                                   String stage) {
        String stageField = stage == null ? "" : ",\"stage\":\"" + stage + "\"";
        return given().contentType("application/json")
                .body("{\"basePath\":\"" + basePath + "\",\"restApiId\":\"" + restApiId + "\"" + stageField + "}")
                .when().post("/domainnames/" + domainName + "/basepathmappings").then();
    }

    private static String createV2Api(String name, String protocolType) {
        String routeSelection = "WEBSOCKET".equals(protocolType)
                ? ",\"routeSelectionExpression\":\"$request.body.action\"" : "";
        return given().contentType("application/json")
                .body("{\"name\":\"" + name + "\",\"protocolType\":\"" + protocolType + "\"" + routeSelection + "}")
                .when().post("/v2/apis").then().statusCode(201).extract().path("apiId");
    }

    private static ValidatableResponse patch(String domainName, String basePath, String path, String value) {
        return patch(domainName, basePath, "replace", path, value);
    }

    private static ValidatableResponse patch(String domainName, String basePath, String op, String path,
                                             String value) {
        return given().contentType("application/json")
                .body("{\"patchOperations\":[{\"op\":\"" + op + "\",\"path\":\"" + path + "\",\"value\":\""
                        + value + "\"}]}")
                .when().patch("/domainnames/" + domainName + "/basepathmappings/" + basePath).then();
    }
}
