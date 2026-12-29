package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/** DeleteAccessLogSettings, DeleteRouteSettings, DeleteRouteRequestParameter and ResetAuthorizersCache. */
@QuarkusTest
class ApiGatewayV2DeleteSettingsIntegrationTest {

    private static final String PET_ID = "route.request.querystring.petId";
    private static final String TENANT = "route.request.header.X-Tenant";

    private String api;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createApi() {
        api = "/v2/apis/" + post("/v2/apis", "{\"name\":\"delete-settings\",\"protocolType\":\"HTTP\"}")
                .extract().path("apiId");
    }

    @AfterEach
    void deleteApi() {
        given().delete(api).then().statusCode(204);
    }

    @Test
    void accessLogSettingsAreRemovedAndAStageWithoutAnyTakesTheCallToo() {
        post(api + "/stages", """
                {"stageName":"beta","description":"kept","accessLogSettings":
                 {"destinationArn":"arn:aws:logs:us-east-1:000000000000:log-group:g","format":"$context.requestId"}}""")
                .body("accessLogSettings", notNullValue());

        for (int call = 0; call < 2; call++) {
            given().delete(api + "/stages/beta/accesslogsettings").then().statusCode(204);
            given().get(api + "/stages/beta").then().statusCode(200)
                    .body("$", not(hasKey("accessLogSettings")))
                    .body("description", equalTo("kept"));
        }
    }

    @Test
    void routeSettingsAreRemovedByTheirRouteKey() {
        post(api + "/stages", """
                {"stageName":"beta","routeSettings":{"GET /pets/{id}":{"throttlingBurstLimit":100},
                 "$default":{"throttlingBurstLimit":5}}}""");

        String settings = api + "/stages/beta/routesettings/GET%20%2Fpets%2F%7Bid%7D";
        given().urlEncodingEnabled(false).delete(settings).then().statusCode(204);

        given().get(api + "/stages/beta").then().statusCode(200)
                .body("routeSettings", equalTo(Map.of("$default", Map.of("throttlingBurstLimit", 5))));
        notFound(settings, "The settings for the Route with key 'GET /pets/{id}' does not exist");
    }

    @Test
    void aRouteKeepsItsRequestParametersUntilEachIsDeleted() {
        String route = api + "/routes/" + post(api + "/routes", "{\"routeKey\":\"GET /pets\",\"requestParameters\":{\""
                + PET_ID + "\":{\"required\":true}}}")
                .body("requestParameters", equalTo(Map.of(PET_ID, Map.of("required", true))))
                .extract().path("routeId");
        given().contentType(ContentType.JSON)
                .body("{\"requestParameters\":{\"" + TENANT + "\":{\"required\":false}}}")
                .patch(route).then().statusCode(200)
                .body("requestParameters", equalTo(Map.of(PET_ID, Map.of("required", true),
                        TENANT, Map.of("required", false))));

        given().delete(route + "/requestparameters/" + PET_ID).then().statusCode(204);

        given().get(route).then().statusCode(200)
                .body("requestParameters", equalTo(Map.of(TENANT, Map.of("required", false))));
        notFound(route + "/requestparameters/" + PET_ID, "Invalid request parameter specified");
        given().delete(route + "/requestparameters/" + TENANT).then().statusCode(204);
        given().get(route).then().statusCode(200).body("$", not(hasKey("requestParameters")));
    }

    @Test
    void aRequestParameterThatIsNoObjectIsRefusedAndChangesNothing() {
        String route = api + "/routes/" + post(api + "/routes", "{\"routeKey\":\"GET /pets\"}")
                .extract().path("routeId");

        given().contentType(ContentType.JSON)
                .body("{\"routeKey\":\"GET /cats\",\"requestParameters\":{\"" + PET_ID + "\":true}}")
                .patch(route).then().statusCode(400);

        given().contentType(ContentType.JSON)
                .body("{\"routeKey\":\"GET /cats\",\"requestParameters\":{\"" + PET_ID + "\":{\"required\":\"no\"}}}")
                .patch(route).then().statusCode(400);

        given().get(route).then().statusCode(200).body("routeKey", equalTo("GET /pets"))
                .body("$", not(hasKey("requestParameters")));
    }

    @Test
    void json11ServesTheFourOperationsToo() {
        String apiId = api.substring(api.lastIndexOf('/') + 1);
        post(api + "/stages", """
                {"stageName":"beta","routeSettings":{"GET /pets":{"throttlingBurstLimit":100}},"accessLogSettings":
                 {"destinationArn":"arn:aws:logs:us-east-1:000000000000:log-group:g","format":"$context.requestId"}}""");
        String routeId = json11("CreateRoute", Map.of("ApiId", apiId, "RouteKey", "GET /pets", "RequestParameters",
                Map.of(PET_ID, Map.of("Required", true)))).statusCode(201)
                .body("RequestParameters", equalTo(Map.of(PET_ID, Map.of("Required", true))))
                .extract().path("RouteId");

        json11("DeleteAccessLogSettings", Map.of("ApiId", apiId, "StageName", "beta")).statusCode(204);
        json11("DeleteRouteSettings", Map.of("ApiId", apiId, "StageName", "beta", "RouteKey", "GET /pets"))
                .statusCode(204);
        json11("ResetAuthorizersCache", Map.of("ApiId", apiId, "StageName", "beta")).statusCode(200)
                .body("$", anEmptyMap());
        json11("DeleteRouteRequestParameter", Map.of("ApiId", apiId, "RouteId", routeId, "RequestParameterKey",
                PET_ID)).statusCode(204);

        given().get(api + "/stages/beta").then().statusCode(200)
                .body("$", not(hasKey("accessLogSettings"))).body("$", not(hasKey("routeSettings")));
        given().get(api + "/routes/" + routeId).then().statusCode(200).body("$", not(hasKey("requestParameters")));
        json11("ResetAuthorizersCache", Map.of("ApiId", apiId, "StageName", "absent")).statusCode(404);
    }

    private static ValidatableResponse json11(String action, Map<String, ?> request) {
        return RestAssuredJsonUtils.awsAction("AmazonApiGatewayV2", action,
                JacksonConfig.jsonMapper().writeValueAsString(request)).then();
    }

    @Test
    void theAuthorizerCacheOfAStageIsReset() {
        post(api + "/stages", "{\"stageName\":\"beta\"}");

        given().delete(api + "/stages/beta/cache/authorizers").then().statusCode(200).body("$", anEmptyMap());
    }

    @Test
    void aMissingStageRouteOrApiIsNamedAsApiGatewayDoes() {
        for (String settings : new String[] {"accesslogsettings", "routesettings/GET%20%2Fpets", "cache/authorizers"}) {
            notFound(api + "/stages/none/" + settings, "Invalid stage identifier specified");
            notFound("/v2/apis/missing/stages/none/" + settings,
                    "Invalid API identifier specified 000000000000:missing");
        }
        notFound(api + "/routes/none/requestparameters/" + PET_ID, "Invalid route identifier specified");
        notFound("/v2/apis/missing/routes/none/requestparameters/" + PET_ID,
                "Invalid API identifier specified 000000000000:missing");
    }

    private static ValidatableResponse post(String path, String body) {
        return given().contentType(ContentType.JSON).body(body).post(path).then().statusCode(201);
    }

    private static void notFound(String path, String message) {
        given().urlEncodingEnabled(false).delete(path).then().statusCode(404).body("message", equalTo(message));
    }
}
