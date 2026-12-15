package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiGatewayV2IntegrationTest {

    @Inject
    ApiGatewayV2Service apiGatewayV2Service;

    private static String apiId;
    private static String routeId;
    private static String integrationId;
    private static String authorizerId;
    private static String deploymentId;

    // ──────────────────────────── API lifecycle ────────────────────────────

    @Test @Order(1)
    void createApi() {
        apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"test-http-api","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then()
                .statusCode(201)
                .body("apiId", notNullValue())
                .body("name", equalTo("test-http-api"))
                .body("protocolType", equalTo("HTTP"))
                // Floci's own execute-api host, so a client calling the endpoint reaches Floci
                .body("apiEndpoint", matchesPattern(
                        "http://[a-z0-9]+\\.execute-api\\.us-east-1\\.localhost\\.floci\\.io(:\\d+)?"))
                // AWS defaults must be populated
                .body("routeSelectionExpression", equalTo("${request.method} ${request.path}"))
                .body("apiKeySelectionExpression", equalTo("$request.header.x-api-key"))
                .extract().path("apiId");
    }

    @Test @Order(2)
    void getApi() {
        given()
                .when().get("/v2/apis/" + apiId)
                .then()
                .statusCode(200)
                .body("apiId", equalTo(apiId))
                .body("name", equalTo("test-http-api"))
                .body("routeSelectionExpression", equalTo("${request.method} ${request.path}"))
                .body("apiKeySelectionExpression", equalTo("$request.header.x-api-key"));
    }

    @Test @Order(3)
    void listApis() {
        given()
                .when().get("/v2/apis")
                .then()
                .statusCode(200)
                .body("items.apiId", hasItem(apiId));
    }

    @Test @Order(4)
    void getApiNotFound() {
        given()
                .when().get("/v2/apis/doesnotexist")
                .then()
                .statusCode(404);
    }

    // ──────────────────────────── Integrations ────────────────────────────

    @Test @Order(10)
    void createIntegration() {
        integrationId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"integrationType":"HTTP_PROXY","integrationUri":"https://example.com","payloadFormatVersion":"2.0"}
                        """)
                .when().post("/v2/apis/" + apiId + "/integrations")
                .then()
                .statusCode(201)
                .body("integrationId", notNullValue())
                .body("integrationType", equalTo("HTTP_PROXY"))
                .body("integrationUri", equalTo("https://example.com"))
                .body("payloadFormatVersion", equalTo("2.0"))
                .extract().path("integrationId");
    }

    @Test @Order(11)
    void getIntegration() {
        given()
                .when().get("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then()
                .statusCode(200)
                .body("integrationId", equalTo(integrationId))
                .body("integrationType", equalTo("HTTP_PROXY"));
    }

    @Test @Order(12)
    void listIntegrations() {
        given()
                .when().get("/v2/apis/" + apiId + "/integrations")
                .then()
                .statusCode(200)
                .body("items.integrationId", hasItem(integrationId));
    }

    @Test @Order(13)
    void getIntegrationNotFound() {
        given()
                .when().get("/v2/apis/" + apiId + "/integrations/doesnotexist")
                .then()
                .statusCode(404);
    }

    // ──────────────────────────── Routes ────────────────────────────

    @Test @Order(20)
    void createRoute() {
        routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /users","target":"integrations/%s"}
                        """.formatted(integrationId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then()
                .statusCode(201)
                .body("routeId", notNullValue())
                .body("routeKey", equalTo("GET /users"))
                .body("target", equalTo("integrations/" + integrationId))
                .extract().path("routeId");
    }

    @Test @Order(21)
    void getRoute() {
        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then()
                .statusCode(200)
                .body("routeId", equalTo(routeId))
                .body("routeKey", equalTo("GET /users"));
    }

    @Test @Order(22)
    void listRoutes() {
        given()
                .when().get("/v2/apis/" + apiId + "/routes")
                .then()
                .statusCode(200)
                .body("items.routeId", hasItem(routeId));
    }

    @Test @Order(23)
    void duplicateRouteKeyIsRejected() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /users","target":"integrations/%s"}
                        """.formatted(integrationId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then()
                .statusCode(409);
    }

    @Test @Order(24)
    void restoringRouteRemovesAConflictingReplacement() {
        Route oldRoute = new Route();
        oldRoute.setRouteId("restored-route");
        oldRoute.setRouteKey("GET /users");
        oldRoute.setAuthorizationType("NONE");
        oldRoute.setAuthorizationScopes(List.of("read:users"));
        oldRoute.setTarget("integrations/" + integrationId);

        String replacementRouteId = routeId;
        apiGatewayV2Service.restoreRoute("us-east-1", apiId, oldRoute, Set.of(replacementRouteId));

        assertEquals(1, apiGatewayV2Service.getRoutes("us-east-1", apiId).stream()
                .filter(route -> "GET /users".equals(route.getRouteKey()))
                .count());
        assertEquals("restored-route",
                apiGatewayV2Service.findRouteByKey("us-east-1", apiId, "GET /users").getRouteId());
        assertEquals(List.of("read:users"),
                apiGatewayV2Service.getRoute("us-east-1", apiId, "restored-route").getAuthorizationScopes());
        assertThrows(AwsException.class,
                () -> apiGatewayV2Service.getRoute("us-east-1", apiId, replacementRouteId));
        routeId = oldRoute.getRouteId();
    }

    @Test @Order(25)
    void restoringRouteDoesNotDeleteAnIndependentConflict() {
        Route independent = apiGatewayV2Service.createRoute("us-east-1", apiId,
                Map.of("routeKey", "GET /independent"));
        Route snapshot = new Route();
        snapshot.setRouteId("rollback-snapshot");
        snapshot.setRouteKey("GET /independent");

        assertThrows(AwsException.class,
                () -> apiGatewayV2Service.restoreRoute("us-east-1", apiId, snapshot, Set.of("other-route")));
        assertEquals(independent.getRouteId(), apiGatewayV2Service
                .findRouteByKey("us-east-1", apiId, "GET /independent").getRouteId());
        assertThrows(AwsException.class,
                () -> apiGatewayV2Service.getRoute("us-east-1", apiId, snapshot.getRouteId()));

        apiGatewayV2Service.deleteRoute("us-east-1", apiId, independent.getRouteId());
    }

    // ──────────────────────────── Authorizers ────────────────────────────

    @Test @Order(30)
    void createAuthorizer() {
        authorizerId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizerType":"JWT","name":"test-jwt-auth","identitySource":["$request.header.Authorization"],"jwtConfiguration":{"issuer":"https://example.com","audience":["api"]}}
                        """)
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then()
                .statusCode(201)
                .body("authorizerId", notNullValue())
                .body("name", equalTo("test-jwt-auth"))
                .body("authorizerType", equalTo("JWT"))
                .body("identitySource", hasItem("$request.header.Authorization"))
                .body("jwtConfiguration.issuer", equalTo("https://example.com"))
                .body("jwtConfiguration.audience", hasItem("api"))
                .extract().path("authorizerId");
    }

    @Test @Order(31)
    void getAuthorizer() {
        given()
                .when().get("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then()
                .statusCode(200)
                .body("authorizerId", equalTo(authorizerId))
                .body("authorizerType", equalTo("JWT"))
                .body("name", equalTo("test-jwt-auth"))
                .body("identitySource", hasItem("$request.header.Authorization"))
                .body("jwtConfiguration.issuer", equalTo("https://example.com"))
                .body("jwtConfiguration.audience", hasItem("api"));
    }

    @Test @Order(32)
    void listAuthorizers() {
        given()
                .when().get("/v2/apis/" + apiId + "/authorizers")
                .then()
                .statusCode(200)
                .body("items.authorizerId", hasItem(authorizerId));
    }

    @Test @Order(33)
    void restoreAuthorizerPreservesEnforcementConfiguration() {
        Authorizer snapshot = apiGatewayV2Service.getAuthorizer("us-east-1", apiId, authorizerId);
        apiGatewayV2Service.deleteAuthorizer("us-east-1", apiId, authorizerId);
        apiGatewayV2Service.restoreAuthorizer("us-east-1", apiId, snapshot);

        Authorizer restored = apiGatewayV2Service.getAuthorizer("us-east-1", apiId, authorizerId);
        assertEquals("JWT", restored.getAuthorizerType());
        assertEquals(List.of("$request.header.Authorization"), restored.getIdentitySource());
        assertEquals("https://example.com", restored.getJwtConfiguration().issuer());
        assertEquals(List.of("api"), restored.getJwtConfiguration().audience());
    }

    @ParameterizedTest @Order(34)
    @ValueSource(ints = {0, 3600})
    void createAuthorizer_acceptsResultTtlAtTheBounds(int ttl) {
        given()
                .contentType(ContentType.JSON)
                .body(requestAuthorizer("ttl-create-" + ttl, ttl))
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then()
                .statusCode(201)
                .body("authorizerResultTtlInSeconds", equalTo(ttl));
    }

    @ParameterizedTest @Order(35)
    @ValueSource(ints = {-1, 3601})
    void createAuthorizer_rejectsResultTtlOutOfRange(int ttl) {
        String name = "ttl-create-rejected-" + ttl;
        given()
                .contentType(ContentType.JSON)
                .body(requestAuthorizer(name, ttl))
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", containsString("between 0 and 3600"));

        given()
                .when().get("/v2/apis/" + apiId + "/authorizers")
                .then()
                .statusCode(200)
                .body("items.name", not(hasItem(name)));
    }

    @ParameterizedTest @Order(36)
    @ValueSource(ints = {0, 3600})
    void updateAuthorizer_acceptsResultTtlAtTheBounds(int ttl) {
        String id = createRequestAuthorizer("ttl-update-" + ttl, 300);

        given()
                .contentType(ContentType.JSON)
                .body("{\"authorizerResultTtlInSeconds\":" + ttl + "}")
                .when().patch("/v2/apis/" + apiId + "/authorizers/" + id)
                .then()
                .statusCode(200)
                .body("authorizerResultTtlInSeconds", equalTo(ttl));
    }

    @ParameterizedTest @Order(37)
    @ValueSource(ints = {-1, 3601})
    void updateAuthorizer_rejectsResultTtlOutOfRangeWithoutApplyingThePatch(int ttl) {
        String name = "ttl-update-rejected-" + ttl;
        String id = createRequestAuthorizer(name, 300);

        given()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"renamed\",\"authorizerResultTtlInSeconds\":" + ttl + "}")
                .when().patch("/v2/apis/" + apiId + "/authorizers/" + id)
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", containsString("between 0 and 3600"));

        // The name in the same patch must not stick either: the store returns the live authorizer.
        given()
                .when().get("/v2/apis/" + apiId + "/authorizers/" + id)
                .then()
                .statusCode(200)
                .body("name", equalTo(name))
                .body("authorizerResultTtlInSeconds", equalTo(300));
    }

    private static String requestAuthorizer(String name, int ttl) {
        return """
                {"authorizerType":"REQUEST","name":"%s","identitySource":["$request.header.Authorization"],"authorizerUri":"arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:auth/invocations","authorizerPayloadFormatVersion":"2.0","authorizerResultTtlInSeconds":%d}
                """.formatted(name, ttl);
    }

    private static String createRequestAuthorizer(String name, int ttl) {
        return given()
                .contentType(ContentType.JSON)
                .body(requestAuthorizer(name, ttl))
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then()
                .statusCode(201)
                .extract().path("authorizerId");
    }

    // ──────────────────────────── Deployments ────────────────────────────

    @Test @Order(40)
    void createDeployment() {
        deploymentId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"description":"v1"}
                        """)
                .when().post("/v2/apis/" + apiId + "/deployments")
                .then()
                .statusCode(201)
                .body("deploymentId", notNullValue())
                .body("deploymentStatus", equalTo("DEPLOYED"))
                .body("description", equalTo("v1"))
                .extract().path("deploymentId");
    }

    @Test @Order(41)
    void getDeployment() {
        given()
                .when().get("/v2/apis/" + apiId + "/deployments/" + deploymentId)
                .then()
                .statusCode(200)
                .body("deploymentId", equalTo(deploymentId))
                .body("deploymentStatus", equalTo("DEPLOYED"))
                .body("description", equalTo("v1"));
    }

    @Test @Order(42)
    void listDeployments() {
        given()
                .when().get("/v2/apis/" + apiId + "/deployments")
                .then()
                .statusCode(200)
                .body("items.deploymentId", hasItem(deploymentId));
    }

    // ──────────────────────────── Stages ────────────────────────────

    @Test @Order(50)
    void createStage() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"stageName":"prod","deploymentId":"%s","autoDeploy":false,"tags":{"environment":"test","owner":"platform","floci:internal":"hidden"}}
                        """.formatted(deploymentId))
                .when().post("/v2/apis/" + apiId + "/stages")
                .then()
                .statusCode(201)
                .body("stageName", equalTo("prod"))
                .body("autoDeploy", equalTo(false))
                .body("deploymentId", equalTo(deploymentId))
                .body("tags.environment", equalTo("test"))
                .body("tags.owner", equalTo("platform"))
                .body("tags", not(hasKey("floci:internal")));
    }

    @Test @Order(51)
    void getStage() {
        given()
                .when().get("/v2/apis/" + apiId + "/stages/prod")
                .then()
                .statusCode(200)
                .body("stageName", equalTo("prod"))
                .body("deploymentId", equalTo(deploymentId))
                .body("autoDeploy", equalTo(false))
                .body("tags.environment", equalTo("test"))
                .body("tags.owner", equalTo("platform"));
    }

    @Test @Order(52)
    void listStages() {
        given()
                .when().get("/v2/apis/" + apiId + "/stages")
                .then()
                .statusCode(200)
                .body("items.stageName", hasItem("prod"))
                .body("items.find { it.stageName == 'prod' }.tags.environment", equalTo("test"))
                .body("items.find { it.stageName == 'prod' }.tags.owner", equalTo("platform"));
    }

    @Test @Order(53)
    void updateStageReturnsTags() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"autoDeploy":true}
                        """)
                .when().patch("/v2/apis/" + apiId + "/stages/prod")
                .then()
                .statusCode(200)
                .body("autoDeploy", equalTo(true))
                .body("tags.environment", equalTo("test"))
                .body("tags.owner", equalTo("platform"));
    }

    // ──────────────────────────── Cleanup ────────────────────────────

    @Test @Order(60)
    void deleteStage() {
        given()
                .when().delete("/v2/apis/" + apiId + "/stages/prod")
                .then()
                .statusCode(204);
    }

    @Test @Order(61)
    void deleteDeployment() {
        given()
                .when().delete("/v2/apis/" + apiId + "/deployments/" + deploymentId)
                .then()
                .statusCode(204);
    }

    @Test @Order(62)
    void deleteAuthorizer() {
        given()
                .when().delete("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then()
                .statusCode(204);
    }

    @Test @Order(63)
    void deleteRoute() {
        given()
                .when().delete("/v2/apis/" + apiId + "/routes/" + routeId)
                .then()
                .statusCode(204);
    }

    @Test @Order(64)
    void deleteIntegration() {
        given()
                .when().delete("/v2/apis/" + apiId + "/integrations/" + integrationId)
                .then()
                .statusCode(204);
    }

    @Test @Order(65)
    void deleteApi() {
        given()
                .when().delete("/v2/apis/" + apiId)
                .then()
                .statusCode(204);
    }

    @Test @Order(66)
    void getDeletedApiReturns404() {
        given()
                .when().get("/v2/apis/" + apiId)
                .then()
                .statusCode(404);
    }

    // ──────────────────────────── Override IDs ────────────────────────────

    @Test @Order(100)
    void createApi_deprecatedCustomIdTag_usesTagValueAsApiId() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"custom-id-api","protocolType":"HTTP","tags":{"_custom_id_":"MYV2CUSTOM","env":"test"}}
                        """)
                .when().post("/v2/apis")
                .then()
                .statusCode(201)
                .body("apiId", equalTo("MYV2CUSTOM"))
                .body("tags._custom_id_", nullValue())
                .body("tags.env", equalTo("test"));
    }

    @Test @Order(101)
    void createApi_flociOverrideIdTag_usesTagValueAsApiId() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"override-id-api","protocolType":"HTTP","tags":{"floci:override-id":"MYV2OVERRIDE"}}
                        """)
                .when().post("/v2/apis")
                .then()
                .statusCode(201)
                .body("apiId", equalTo("MYV2OVERRIDE"))
                .body("tags.'floci:override-id'", nullValue());
    }

    @Test @Order(102)
    void createApi_blankOverrideId_isRejected() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"blank-override","protocolType":"HTTP","tags":{"floci:override-id":"  "}}
                        """)
                .when().post("/v2/apis")
                .then()
                .statusCode(400);
    }

    @Test @Order(103)
    void createApi_duplicateOverrideId_isRejectedWithConflict() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"duplicate-override","protocolType":"HTTP","tags":{"floci:override-id":"MYV2OVERRIDE"}}
                        """)
                .when().post("/v2/apis")
                .then()
                .statusCode(409)
                .body("message", containsString("already exists"));
        given()
                .when().get("/v2/apis/MYV2OVERRIDE")
                .then()
                .statusCode(200)
                .body("name", equalTo("override-id-api"));
    }

    @Test @Order(104)
    void getApi_overrideId_resolvesById() {
        given()
                .when().get("/v2/apis/MYV2CUSTOM")
                .then()
                .statusCode(200)
                .body("apiId", equalTo("MYV2CUSTOM"));
    }

    @Test @Order(105)
    void tagApi_withOverrideKey_isIdempotent() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"tags":{"floci:override-id":"MYV2OVERRIDE","repeat":"accepted"}}
                        """)
                .when().post("/v2/tags/arn:aws:apigateway:us-east-1::/apis/MYV2OVERRIDE")
                .then()
                .statusCode(201);

        given()
                .when().get("/v2/tags/arn:aws:apigateway:us-east-1::/apis/MYV2OVERRIDE")
                .then()
                .statusCode(200)
                .body("tags.'floci:override-id'", nullValue())
                .body("tags.repeat", equalTo("accepted"));
    }

    @Test @Order(106)
    void tagApi_withDeprecatedCustomIdKey_isIdempotent() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"tags":{"_custom_id_":"MYV2CUSTOM","repeat":"accepted"}}
                        """)
                .when().post("/v2/tags/arn:aws:apigateway:us-east-1::/apis/MYV2CUSTOM")
                .then()
                .statusCode(201);

        given()
                .when().get("/v2/tags/arn:aws:apigateway:us-east-1::/apis/MYV2CUSTOM")
                .then()
                .statusCode(200)
                .body("tags._custom_id_", nullValue())
                .body("tags.repeat", equalTo("accepted"));
    }

    @Test @Order(107)
    void tagApi_withChangedOverrideId_isRejected() {
        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"tags":{"floci:override-id":"TOOLATE"}}
                        """)
                .when().post("/v2/tags/arn:aws:apigateway:us-east-1::/apis/MYV2OVERRIDE")
                .then()
                .statusCode(400);

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"tags":{"_custom_id_":"TOOLATE"}}
                        """)
                .when().post("/v2/tags/arn:aws:apigateway:us-east-1::/apis/MYV2CUSTOM")
                .then()
                .statusCode(400);
    }

    @Test @Order(108)
    void deleteApis_customAndOverrideId() {
        given().when().delete("/v2/apis/MYV2CUSTOM").then().statusCode(204);
        given().when().delete("/v2/apis/MYV2OVERRIDE").then().statusCode(204);
    }
}
