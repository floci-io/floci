package io.floci.aws.services.imagebuilder;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ImageBuilderIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261227/us-east-1/imagebuilder/aws4_request, "
                    + "SignedHeaders=host, Signature=deadbeef";

    private static String createdArn;

    private static RequestSpecification signed() {
        return given().header("Authorization", AUTH);
    }

    @Test
    @Order(1)
    void createInfrastructureConfiguration() {
        createdArn = signed()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"TestInfra\",\"instanceProfileName\":\"TestProfile\","
                        + "\"clientToken\":\"it-tok-1\",\"description\":\"first\","
                        + "\"tags\":{\"team\":\"core\"}}")
                .when().put("/CreateInfrastructureConfiguration")
                .then()
                .statusCode(200)
                .body("requestId", notNullValue())
                .body("clientToken", equalTo("it-tok-1"))
                .body("infrastructureConfigurationArn", containsString("infrastructure-configuration/testinfra"))
                .extract().path("infrastructureConfigurationArn");
    }

    @Test
    @Order(2)
    void createRetryReturnsOriginalArnAndMismatchFails() {
        signed()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"TestInfra\",\"instanceProfileName\":\"TestProfile\","
                        + "\"clientToken\":\"it-tok-1\",\"description\":\"first\","
                        + "\"tags\":{\"team\":\"core\"}}")
                .when().put("/CreateInfrastructureConfiguration")
                .then()
                .statusCode(200)
                .body("infrastructureConfigurationArn", equalTo(createdArn));

        signed()
                .contentType(ContentType.JSON)
                .body("{\"name\":\"TestInfra\",\"instanceProfileName\":\"OtherProfile\","
                        + "\"clientToken\":\"it-tok-1\"}")
                .when().put("/CreateInfrastructureConfiguration")
                .then()
                .statusCode(400)
                .header("X-Amzn-Errortype", equalTo("IdempotentParameterMismatchException"));
    }

    @Test
    @Order(3)
    void getListUpdateAndTags() {
        signed()
                .queryParam("infrastructureConfigurationArn", createdArn)
                .when().get("/GetInfrastructureConfiguration")
                .then()
                .statusCode(200)
                .body("infrastructureConfiguration.name", equalTo("TestInfra"))
                .body("infrastructureConfiguration.tags.team", equalTo("core"));

        signed()
                .contentType(ContentType.JSON)
                .body("{\"filters\":[{\"name\":\"name\",\"values\":[\"TestInfra\"]}]}")
                .when().post("/ListInfrastructureConfigurations")
                .then()
                .statusCode(200)
                .body("infrastructureConfigurationSummaryList.size()", equalTo(1))
                .body("infrastructureConfigurationSummaryList[0].arn", equalTo(createdArn));

        signed()
                .contentType(ContentType.JSON)
                .body("{\"infrastructureConfigurationArn\":\"" + createdArn + "\","
                        + "\"instanceProfileName\":\"UpdatedProfile\","
                        + "\"clientToken\":\"it-tok-upd-1\"}")
                .when().put("/UpdateInfrastructureConfiguration")
                .then()
                .statusCode(200)
                .body("infrastructureConfigurationArn", equalTo(createdArn));

        String encodedArn = URLEncoder.encode(createdArn, StandardCharsets.UTF_8);
        signed()
                .urlEncodingEnabled(false)
                .contentType(ContentType.JSON)
                .body("{\"tags\":{\"env\":\"test\"}}")
                .when().post("/tags/" + encodedArn)
                .then()
                .statusCode(200);

        signed()
                .urlEncodingEnabled(false)
                .when().get("/tags/" + encodedArn)
                .then()
                .statusCode(200)
                .body("tags.team", equalTo("core"))
                .body("tags.env", equalTo("test"));

        signed()
                .urlEncodingEnabled(false)
                .queryParam("tagKeys", "team")
                .when().delete("/tags/" + encodedArn)
                .then()
                .statusCode(200);

        signed()
                .urlEncodingEnabled(false)
                .when().get("/tags/" + encodedArn)
                .then()
                .statusCode(200)
                .body("tags.size()", equalTo(1))
                .body("tags.env", equalTo("test"));
    }

    @Test
    @Order(4)
    void deleteAndGetUnknownReturnsResourceNotFound() {
        signed()
                .queryParam("infrastructureConfigurationArn", createdArn)
                .when().delete("/DeleteInfrastructureConfiguration")
                .then()
                .statusCode(200)
                .body("infrastructureConfigurationArn", equalTo(createdArn));

        signed()
                .queryParam("infrastructureConfigurationArn", createdArn)
                .when().get("/GetInfrastructureConfiguration")
                .then()
                .statusCode(404)
                .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(5)
    void buildOperationsFailWithUnsupportedOperation() {
        signed()
                .contentType(ContentType.JSON)
                .body("{}")
                .when().put("/CreateImage")
                .then()
                .statusCode(400)
                .header("X-Amzn-Errortype", equalTo("UnsupportedOperation"));

        signed()
                .contentType(ContentType.JSON)
                .body("{}")
                .when().put("/StartImagePipelineExecution")
                .then()
                .statusCode(400)
                .header("X-Amzn-Errortype", equalTo("UnsupportedOperation"));
    }
}
