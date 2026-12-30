package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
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
        ValidatableResponse created = given()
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
                .then().statusCode(201);
        String apiId = created.extract().path("apiId");
        try {
            created.body("name", equalTo("envelope"));
            given().when().get("/v2/apis/" + apiId + "/routes").then().statusCode(200).body("items", empty());
        } finally {
            given().when().delete("/v2/apis/" + apiId).then().statusCode(204);
        }
    }
}
