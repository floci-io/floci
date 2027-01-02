package io.floci.aws.services.marketplace;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class MarketplaceDeploymentIntegrationTest {
    @BeforeAll static void configure() { RestAssuredJsonUtils.configureAwsContentTypes(); }

    @Test
    void putDeploymentParameterCreatesStableResourceAndTags() {
        String body = "{\"agreementId\":\"agr-local\",\"clientToken\":\"12345678901234567890123456789012\","
                + "\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"local-secret\"},"
                + "\"tags\":{\"env\":\"test\"}}";
        Response response = given().contentType("application/json").header("Authorization", auth()).body(body)
                .post("/catalogs/AWSMarketplace/products/prod-local/deployment-parameters")
                .then().statusCode(200).body("deploymentParameterId", notNullValue())
                .body("tags.env", equalTo("test")).extract().response();
        String arn = response.path("resourceArn");
        given().urlEncodingEnabled(false).header("Authorization", auth()).get("/tags/" + encode(arn)).then().statusCode(200)
                .body("tags.env", equalTo("test"));
    }

    @Test
    void putDeploymentParameterUpdatesByNameButKeepsCreateTags() {
        String first = "{\"agreementId\":\"agr-update\",\"deploymentParameter\":{\"name\":\"ExternalId\",\"secretString\":\"one\"},\"tags\":{\"owner\":\"first\"}}";
        String id = given().contentType("application/json").header("Authorization", auth()).body(first)
                .post("/catalogs/AWSMarketplace/products/prod-update/deployment-parameters")
                .then().statusCode(200).extract().path("deploymentParameterId");
        String second = "{\"agreementId\":\"agr-update\",\"deploymentParameter\":{\"name\":\"ExternalId\",\"secretString\":\"two\"},\"tags\":{\"owner\":\"ignored\"}}";
        given().contentType("application/json").header("Authorization", auth()).body(second)
                .post("/catalogs/AWSMarketplace/products/prod-update/deployment-parameters")
                .then().statusCode(200).body("deploymentParameterId", equalTo(id)).body("tags.owner", equalTo("first"));
    }

    @Test
    void putDeploymentParameterRejectsIdentifiersOutsideAwsPatterns() {
        String invalidAgreement = "{\"agreementId\":\"bad agreement\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"secret\"}}";
        given().contentType("application/json").header("Authorization", auth()).body(invalidAgreement)
                .post("/catalogs/AWSMarketplace/products/prod-local/deployment-parameters")
                .then().statusCode(400);

        String invalidToken = "{\"agreementId\":\"agr-local\",\"clientToken\":\"!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!\","
                + "\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"secret\"}}";
        given().contentType("application/json").header("Authorization", auth()).body(invalidToken)
                .post("/catalogs/AWSMarketplace/products/prod-local/deployment-parameters")
                .then().statusCode(400);
    }

    @Test
    void putDeploymentParameterRejectsUnsupportedRegion() {
        String body = "{\"agreementId\":\"agr-local\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"secret\"}}";
        given().contentType("application/json").header("Authorization", auth("us-west-2")).body(body)
                .post("/catalogs/AWSMarketplace/products/prod-local/deployment-parameters")
                .then().statusCode(400);
    }

    @Test
    void theLatestJobPublishesTheActiveConfiguration() {
        String path = configurationPath("prod-daas");
        given().header("Authorization", auth()).get(path).then().statusCode(404)
                .body("__type", containsString("ResourceNotFoundException"));
        given().header("Authorization", auth()).get(path + "/jobs").then().statusCode(200).body("jobs", hasSize(0));

        String token = "a1b2c3d4-5678-90ab-cdef-000000011111";
        String first = start("prod-daas", "https://example.com/one", ",\"clientToken\":\"" + token
                + "\",\"tags\":{\"Team\":\"Data\"}").statusCode(200)
                .body("status", equalTo("IN_PROGRESS"))
                .body("configuration.dataAsAService.fulfillmentUrl", equalTo("https://example.com/one"))
                .extract().path("jobId");
        start("prod-daas", "https://example.com/one", ",\"clientToken\":\"" + token
                + "\",\"tags\":{\"Team\":\"Data\"}").statusCode(200).body("jobId", equalTo(first));
        start("prod-daas", "https://example.com/two", ",\"clientToken\":\"" + token + "\"").statusCode(409)
                .body("__type", containsString("ConflictException"));
        String second = start("prod-daas", "https://example.com/two", "").statusCode(200).extract().path("jobId");

        String arn = given().header("Authorization", auth()).get(path + "/jobs/" + first).then().statusCode(200)
                .body("status", equalTo("SUCCEEDED")).body("endedAt", notNullValue())
                .extract().path("configurationArn");
        assertEquals("arn:aws:aws-marketplace:us-east-1:000000000000:DeploymentConfiguration:"
                + "catalogs/AWSMarketplace/products/prod-daas/delivery-options/data-as-a-service", arn);
        given().header("Authorization", auth()).get(path).then().statusCode(200)
                .body("configuration.dataAsAService.fulfillmentUrl", equalTo("https://example.com/two"));

        String next = given().header("Authorization", auth()).queryParam("maxResults", 1).get(path + "/jobs")
                .then().statusCode(200).body("jobs.jobId", contains(second)).extract().path("nextToken");
        given().header("Authorization", auth()).queryParam("maxResults", 1).queryParam("nextToken", next)
                .get(path + "/jobs").then().statusCode(200)
                .body("jobs.jobId", contains(first)).body("nextToken", nullValue());
        given().header("Authorization", auth()).get(configurationPath("prod-other") + "/jobs/" + first)
                .then().statusCode(404);

        start("prod-daas", "https://example.com/two", ",\"tags\":{\"Team\":\"Other\"}").statusCode(400)
                .body("__type", containsString("ValidationException"));
        given().urlEncodingEnabled(false).contentType("application/json").header("Authorization", auth())
                .body("{\"tags\":{\"Stage\":\"test\"}}").post("/tags/" + encode(arn)).then().statusCode(204);
        given().urlEncodingEnabled(false).header("Authorization", auth()).get("/tags/" + encode(arn)).then()
                .statusCode(200).body("tags.Team", equalTo("Data")).body("tags.Stage", equalTo("test"));
    }

    @Test
    void configurationJobsRejectWhatTheModelDoesNotAllow() {
        start("prod-invalid", "http://example.com/register", "").statusCode(400);
        start("prod-invalid", "https:nowhere", "").statusCode(400);
        given().contentType("application/json").header("Authorization", auth()).body("{\"configuration\":{}}")
                .post(configurationPath("prod-invalid") + "/jobs").then().statusCode(400);
        given().header("Authorization", auth()).queryParam("maxResults", 101)
                .get(configurationPath("prod-invalid") + "/jobs").then().statusCode(400);
        given().header("Authorization", auth()).queryParam("nextToken", "")
                .get(configurationPath("prod-invalid") + "/jobs").then().statusCode(400);
        given().header("Authorization", auth()).get("/catalogs/AWSMarketplace/products/prod-invalid/delivery-options/"
                + "saas/deployment-configuration").then().statusCode(400);
        given().header("Authorization", auth()).get(configurationPath("prod-invalid")).then().statusCode(404);
    }

    private static ValidatableResponse start(String productId, String url, String members) {
        return given().contentType("application/json").header("Authorization", auth())
                .body("{\"configuration\":{\"dataAsAService\":{\"fulfillmentUrl\":\"" + url + "\"}}" + members + "}")
                .post(configurationPath(productId) + "/jobs").then();
    }

    private static String configurationPath(String productId) {
        return "/catalogs/AWSMarketplace/products/" + productId
                + "/delivery-options/data-as-a-service/deployment-configuration";
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String auth() {
        return auth("us-east-1");
    }

    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=000000000000/20260908/" + region
                + "/aws-marketplace/aws4_request";
    }
}
