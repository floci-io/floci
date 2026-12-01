package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ApiGatewayUpdateMethodIntegrationTest {

    @Test
    void testUpdateMethodAuthorizationType() {
        String apiId = given()
                .contentType("application/json")
                .body("{\"name\":\"method-update\"}")
                .when()
                .post("/restapis")
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        String rootId = given()
                .when()
                .get("/restapis/" + apiId + "/resources")
                .then()
                .statusCode(200)
                .extract()
                .path("item[0].id");

        String childId = given()
                .contentType("application/json")
                .body("{\"pathPart\":\"items\"}")
                .when()
                .post("/restapis/" + apiId + "/resources/" + rootId)
                .then()
                .statusCode(201)
                .extract()
                .path("id");

        given()
                .contentType("application/json")
                .body("{\"httpMethod\":\"GET\",\"authorizationType\":\"NONE\"}")
                .when()
                .put("/restapis/" + apiId + "/resources/" + childId + "/methods/GET")
                .then()
                .statusCode(201);

        String patchBody = "{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/authorizationType\",\"value\":\"AWS_IAM\"}]}";
        given()
                .contentType("application/json")
                .body(patchBody)
                .when()
                .patch("/restapis/" + apiId + "/resources/" + childId + "/methods/GET")
                .then()
                .statusCode(200).body("httpMethod", equalTo("GET")).body("authorizationType", equalTo("AWS_IAM"));

        given()
                .when()
                .get("/restapis/" + apiId + "/resources/" + childId + "/methods/GET")
                .then()
                .statusCode(200)
                .body("authorizationType", equalTo("AWS_IAM"));
    }

    private String newMethod() {
        String apiId = given().contentType("application/json").body("{\"name\":\"method-patch\"}")
                .post("/restapis").then().statusCode(201).extract().path("id");
        String rootId = given().get("/restapis/" + apiId + "/resources").then().extract().path("item[0].id");
        given().contentType("application/json").body("{\"authorizationType\":\"NONE\"}")
                .put("/restapis/" + apiId + "/resources/" + rootId + "/methods/GET").then().statusCode(201);
        return "/restapis/" + apiId + "/resources/" + rootId + "/methods/GET";
    }

    private ValidatableResponse patch(String url, String ops) {
        return given().contentType("application/json").body("{\"patchOperations\":[" + ops + "]}")
                .patch(url).then();
    }

    @Test
    void testUnknownPatchPathRejectedAndNothingApplied() {
        String url = newMethod();
        patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"},"
                + "{\"op\":\"replace\",\"path\":\"/httpMethod\",\"value\":\"POST\"}")
                .statusCode(400).body("message", equalTo("Invalid patch path /httpMethod"));
        given().get(url).then().statusCode(200).body("apiKeyRequired", equalTo(false));
    }

    @Test
    void testCustomAuthorizationTypeWithoutAuthorizerRejected() {
        String url = newMethod();
        patch(url, "{\"op\":\"replace\",\"path\":\"/authorizationType\",\"value\":\"CUSTOM\"}")
                .statusCode(400).body("message", equalTo("Invalid authorizer ID specified. Setting the "
                        + "authorization type to CUSTOM or COGNITO_USER_POOLS requires a valid authorizer."));
        given().get(url).then().body("authorizationType", equalTo("NONE"));
        String apiId = url.split("/")[2];
        String authorizerId = given().contentType("application/json")
                .body("{\"name\":\"auth\",\"type\":\"COGNITO_USER_POOLS\","
                        + "\"providerARNs\":[\"arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_abc\"],"
                        + "\"identitySource\":\"method.request.header.Authorization\"}")
                .post("/restapis/" + apiId + "/authorizers").then().statusCode(201).extract().path("id");
        patch(url, "{\"op\":\"replace\",\"path\":\"/authorizationType\",\"value\":\"COGNITO_USER_POOLS\"},"
                + "{\"op\":\"replace\",\"path\":\"/authorizerId\",\"value\":\"" + authorizerId + "\"}")
                .statusCode(200).body("authorizationType", equalTo("COGNITO_USER_POOLS"));
    }

    @Test
    void testAuthorizationScopesPatchedPerEntry() {
        String url = newMethod();
        patch(url, "{\"op\":\"add\",\"path\":\"/authorizationScopes/a\"},"
                + "{\"op\":\"add\",\"path\":\"/authorizationScopes/b\"}").statusCode(200);
        patch(url, "{\"op\":\"remove\",\"path\":\"/authorizationScopes/a\"}").statusCode(200);
        given().get(url).then().body("authorizationScopes", contains("b"));
    }

    @Test
    void testAuthorizationScopeInValueAddedAndRemoved() {
        String url = newMethod();
        patch(url, "{\"op\":\"add\",\"path\":\"/authorizationScopes\",\"value\":\"x\"}").statusCode(200);
        given().get(url).then().body("authorizationScopes", contains("x"));
        patch(url, "{\"op\":\"remove\",\"path\":\"/authorizationScopes\",\"value\":\"x\"}").statusCode(200);
        given().get(url).then().body("authorizationScopes", anyOf(nullValue(), empty()));
    }

    @Test
    void testReplaceOnOneScopeRefusedAndNothingApplied() {
        String url = newMethod();
        patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"},"
                + "{\"op\":\"replace\",\"path\":\"/authorizationScopes/a\",\"value\":\"a\"}")
                .statusCode(400);
        given().get(url).then().body("apiKeyRequired", equalTo(false))
                .body("authorizationScopes", anyOf(nullValue(), empty()));
    }

    @Test
    void testOperationTheApplyLoopWouldSkipRefusedAndNothingApplied() {
        String url = newMethod();
        for (String skipped : new String[] {
                "{\"op\":\"move\",\"path\":\"/authorizationScopes\"}",
                "{\"op\":\"add\",\"path\":\"/authorizationType\",\"value\":\"NONE\"}",
                "{\"op\":\"remove\",\"path\":\"/requestValidatorId\"}",
                "{\"op\":\"add\",\"path\":\"/requestModels/application~1json\"}"}) {
            patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"}," + skipped)
                    .statusCode(400);
            given().get(url).then().body("apiKeyRequired", equalTo(false));
        }
    }

    @Test
    void testMalformedAuthorizationScopesRejectedAndNothingApplied() {
        String url = newMethod();
        patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"},"
                + "{\"op\":\"replace\",\"path\":\"/authorizationScopes\",\"value\":\"not json\"}")
                .statusCode(400);
        patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"},"
                + "{\"op\":\"replace\",\"path\":\"/authorizationScopes\",\"value\":\"[\\\"a\\\"] {}\"}")
                .statusCode(400);
        given().get(url).then().statusCode(200).body("apiKeyRequired", equalTo(false));
    }

    @Test
    void testBareScopeAddWithoutValueRefusedAndNothingApplied() {
        String url = newMethod();
        patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"},"
                + "{\"op\":\"add\",\"path\":\"/authorizationScopes\"}")
                .statusCode(400);
        given().get(url).then().body("apiKeyRequired", equalTo(false))
                .body("authorizationScopes", anyOf(nullValue(), empty()));
    }

    @Test
    void testBareScopeAddWithBlankValueRefused() {
        String url = newMethod();
        patch(url, "{\"op\":\"add\",\"path\":\"/authorizationScopes\",\"value\":\"\"}").statusCode(400);
        given().get(url).then().body("authorizationScopes", anyOf(nullValue(), empty()));
    }

    @Test
    void testDuplicateBareScopeAddKeepsOneEntry() {
        String url = newMethod();
        patch(url, "{\"op\":\"add\",\"path\":\"/authorizationScopes\",\"value\":\"x\"},"
                + "{\"op\":\"add\",\"path\":\"/authorizationScopes\",\"value\":\"x\"}").statusCode(200);
        given().get(url).then().body("authorizationScopes", contains("x"));
    }

    @Test
    void testPatchNotTouchingAuthorizationAllowedOnCustomMethodWithoutAuthorizer() {
        String apiId = given().contentType("application/json").body("{\"name\":\"method-custom\"}")
                .post("/restapis").then().statusCode(201).extract().path("id");
        String rootId = given().get("/restapis/" + apiId + "/resources").then().extract().path("item[0].id");
        String url = "/restapis/" + apiId + "/resources/" + rootId + "/methods/GET";
        given().contentType("application/json").body("{\"authorizationType\":\"CUSTOM\"}")
                .put(url).then().statusCode(201);
        patch(url, "{\"op\":\"replace\",\"path\":\"/apiKeyRequired\",\"value\":\"true\"}").statusCode(200);
        given().get(url).then().body("apiKeyRequired", equalTo(true));
    }

    @Test
    void testNullPathRefusedAsBadRequest() {
        String url = newMethod();
        patch(url, "{\"op\":\"replace\",\"path\":null,\"value\":\"x\"}").statusCode(400);
    }

    @Test
    void testEmptyScopeNameRefusedAndNothingStored() {
        String url = newMethod();
        patch(url, "{\"op\":\"add\",\"path\":\"/authorizationScopes/\"}").statusCode(400);
        given().get(url).then().body("authorizationScopes", anyOf(nullValue(), empty()));
    }
}
