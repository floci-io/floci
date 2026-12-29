package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/** ImportApi takes the definition in its envelope, whatever string limit the request mapper is given. */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
class ApiGatewayV2ImportStringLimitIntegrationTest {

    @Test
    void theEnvelopesDefinitionIsImportedWhateverStandsBesideIt() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "body": "{\\"openapi\\":\\"3.0.1\\",\\"info\\":{\\"title\\":\\"envelope\\"},\\"paths\\":{}}",
                          "openapi": "3.0.1",
                          "info": {"title": "beside", "description": "%s"},
                          "paths": {"/items": {"get": {"x-amazon-apigateway-integration": {
                            "type": "http_proxy", "httpMethod": "GET", "uri": "https://example.com",
                            "payloadFormatVersion": "1.0"}}}}
                        }
                        """.formatted("a".repeat(IndependentServiceSettingsProfile.MAX_STRING_LENGTH + 1)))
                .when().put("/v2/apis")
                .then().statusCode(201)
                .body("name", equalTo("envelope"))
                .extract().path("apiId");

        given().when().get("/v2/apis/" + apiId + "/routes").then().statusCode(200).body("items", empty());
        given().when().delete("/v2/apis/" + apiId).then().statusCode(204);
    }
}
