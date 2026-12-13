package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.ApiGatewayRequests.createRestApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * DeleteStage and DeleteRestApi refuse what a custom domain's base path or API mapping still names, as AWS
 * does (measured, us-east-1): the message names one domain, the first by name, and nothing is deleted.
 */
@QuarkusTest
class ApiGatewayDeleteMappedStageIntegrationTest {

    @Test
    void aStageOrApiAMappingNamesCannotBeDeletedUntilTheMappingsGo() {
        String apiId = createRestApi("delete-mapped", "prod", "v2only", "spare");
        // zz is created first, so a domain named by creation order would be zz; AWS names aa.
        String zz = "zz-delete-mapped.example.test";
        String aa = "aa-delete-mapped.example.test";
        for (String domain : new String[] {zz, aa}) {
            given().contentType("application/json")
                    .body("{\"domainName\":\"" + domain + "\",\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]}}")
                    .when().post("/domainnames").then().statusCode(201);
        }
        mapV1(zz, "m", apiId, "prod");
        mapV1(aa, "n", apiId, "prod");
        // A stage only an API mapping (the v2 interface) names.
        String v2MappingId = given().contentType("application/json")
                .body("{\"apiId\":\"" + apiId + "\",\"stage\":\"v2only\",\"apiMappingKey\":\"c\"}")
                .when().post("/v2/domainnames/" + aa + "/apimappings")
                .then().statusCode(201).extract().path("apiMappingId");

        deleteStage(apiId, "prod").statusCode(400).body("message", equalTo("Deleting stage prod failed. Please "
                + "remove all base path mappings related to the stage in your domains: " + aa));
        deleteStage(apiId, "v2only").statusCode(400).body("message", equalTo("Deleting stage v2only failed. "
                + "Please remove all base path mappings related to the stage in your domains: " + aa));
        given().when().delete("/restapis/" + apiId).then().statusCode(400)
                .body("message", equalTo("Deleting RestApi " + apiId + " failed. Please remove all base path "
                        + "mappings related to the RestApi in your domains: " + aa));
        // An unmapped stage still goes, and the refusals left the API and its mapped stages in place.
        deleteStage(apiId, "spare").statusCode(202);
        given().when().get("/restapis/" + apiId + "/stages/prod").then().statusCode(200);

        given().when().delete("/domainnames/" + aa + "/basepathmappings/n").then().statusCode(202);
        deleteStage(apiId, "prod").statusCode(400).body("message", equalTo("Deleting stage prod failed. Please "
                + "remove all base path mappings related to the stage in your domains: " + zz));
        given().when().delete("/domainnames/" + zz + "/basepathmappings/m").then().statusCode(202);
        deleteStage(apiId, "prod").statusCode(202);

        given().when().delete("/v2/domainnames/" + aa + "/apimappings/" + v2MappingId).then().statusCode(204);
        given().when().delete("/restapis/" + apiId).then().statusCode(202);
    }

    private static void mapV1(String domain, String basePath, String apiId, String stage) {
        given().contentType("application/json")
                .body("{\"basePath\":\"" + basePath + "\",\"restApiId\":\"" + apiId + "\",\"stage\":\"" + stage + "\"}")
                .when().post("/domainnames/" + domain + "/basepathmappings").then().statusCode(201);
    }

    private static ValidatableResponse deleteStage(String apiId, String stage) {
        return given().when().delete("/restapis/" + apiId + "/stages/" + stage).then();
    }
}
