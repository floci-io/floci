package io.floci.aws.services.lambda;

import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * UpdateAlias with an empty {@code AdditionalVersionWeights} clears the alias's routing weights,
 * which is how the Terraform AWS provider removes {@code routing_config}. An UpdateAlias that
 * omits {@code RoutingConfig} leaves them alone.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LambdaAliasRoutingClearIntegrationTest {

    private static final String FN = "alias-routing-clear-fn";
    private static final String ALIASES = "/2015-03-31/functions/" + FN + "/aliases";

    private static void update(String body) {
        given().contentType("application/json").body(body)
        .when().put(ALIASES + "/live")
        .then().statusCode(200);
    }

    @Test
    @Order(1)
    void createAliasWithWeights() {
        given()
            .contentType("application/json")
            .body("""
                {"FunctionName": "%s", "Runtime": "nodejs22.x",
                 "Role": "arn:aws:iam::000000000000:role/lambda-role",
                 "Handler": "index.handler", "Code": {"ZipFile": "%s"}}
                """.formatted(FN, LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => 1;\n")))
        .when().post("/2015-03-31/functions").then().statusCode(201);
        given().contentType("application/json").body("{}")
        .when().post("/2015-03-31/functions/" + FN + "/versions").then().statusCode(201)
            .body("Version", equalTo("1"));
        // publishing an unchanged function returns version 1 again
        given().contentType("application/json").body("{\"Description\": \"second\"}")
        .when().put("/2015-03-31/functions/" + FN + "/configuration").then().statusCode(200);
        given().contentType("application/json").body("{}")
        .when().post("/2015-03-31/functions/" + FN + "/versions").then().statusCode(201)
            .body("Version", equalTo("2"));

        given()
            .contentType("application/json")
            .body("""
                {"Name": "live", "FunctionVersion": "1",
                 "RoutingConfig": {"AdditionalVersionWeights": {"2": 0.25}}}
                """)
        .when().post(ALIASES).then().statusCode(201);
    }

    @Test
    @Order(2)
    void updateWithoutRoutingConfigKeepsWeights() {
        update("{\"Description\": \"d\"}");

        given().when().get(ALIASES + "/live").then().statusCode(200)
            .body("RoutingConfig.AdditionalVersionWeights.2", equalTo(0.25f));
    }

    @Test
    @Order(3)
    void updateWithEmptyWeightsClearsThem() {
        update("{\"RoutingConfig\": {\"AdditionalVersionWeights\": {}}}");

        given().when().get(ALIASES + "/live").then().statusCode(200)
            .body("RoutingConfig", nullValue());
    }

    @Test
    @Order(4)
    void updateWithRoutingConfigAndNoWeightsClearsThem() {
        // aws-sdk-go-v2 skips a nil map, so the Terraform provider's clear arrives as {"RoutingConfig":{}}.
        assertClears("{\"RoutingConfig\": {}}");
    }

    @Test
    @Order(5)
    void updateWithNullWeightsClearsThem() {
        assertClears("{\"RoutingConfig\": {\"AdditionalVersionWeights\": null}}");
    }

    @Test
    @Order(6)
    void updateWithWeightsThatAreNotAnObjectIsRefusedAndKeepsThem() {
        update("{\"RoutingConfig\": {\"AdditionalVersionWeights\": {\"2\": 0.5}}}");

        given().contentType("application/json")
            .body("{\"RoutingConfig\": {\"AdditionalVersionWeights\": []}}")
        .when().put(ALIASES + "/live").then().statusCode(400);

        given().when().get(ALIASES + "/live").then().statusCode(200)
            .body("RoutingConfig.AdditionalVersionWeights.2", equalTo(0.5f));
    }

    @Test
    @Order(7)
    void createWithWeightsThatAreNotAnObjectIsRefused() {
        given().contentType("application/json")
            .body("{\"Name\": \"bad-weights\", \"FunctionVersion\": \"1\", "
                + "\"RoutingConfig\": {\"AdditionalVersionWeights\": []}}")
        .when().post(ALIASES).then().statusCode(400);

        given().when().get(ALIASES + "/bad-weights").then().statusCode(404);
    }

    @Test
    @Order(8)
    void weightedAliasRejectsDifferentRolesWithoutChangingExistingRouting() {
        given().contentType("application/json")
            .body("{\"Role\": \"arn:aws:iam::000000000000:role/other-lambda-role\"}")
        .when().put("/2015-03-31/functions/" + FN + "/configuration").then().statusCode(200);
        given().contentType("application/json").body("{}")
        .when().post("/2015-03-31/functions/" + FN + "/versions").then().statusCode(201)
            .body("Version", equalTo("3"));

        given().contentType("application/json")
            .body("""
                {"Name": "bad-role", "FunctionVersion": "1",
                 "RoutingConfig": {"AdditionalVersionWeights": {"3": 0.5}}}
                """)
        .when().post(ALIASES).then().statusCode(400);
        given().when().get(ALIASES + "/bad-role").then().statusCode(404);

        given().contentType("application/json")
            .body("{\"RoutingConfig\": {\"AdditionalVersionWeights\": {\"3\": 0.5}}}")
        .when().put(ALIASES + "/live").then().statusCode(400);
        given().when().get(ALIASES + "/live").then().statusCode(200)
            .body("FunctionVersion", equalTo("1"))
            .body("RoutingConfig.AdditionalVersionWeights.2", equalTo(0.5f));
    }

    private static void assertClears(String clearBody) {
        update("{\"RoutingConfig\": {\"AdditionalVersionWeights\": {\"2\": 0.5}}}");
        given().when().get(ALIASES + "/live").then().statusCode(200)
            .body("RoutingConfig.AdditionalVersionWeights.2", equalTo(0.5f));

        update(clearBody);

        given().when().get(ALIASES + "/live").then().statusCode(200)
            .body("RoutingConfig", nullValue());
    }
}
