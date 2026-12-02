package io.floci.aws.services.configservice;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConformancePackIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "StarlingDoveService.";

    private static String packArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void putConformancePack() {
        packArn = given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConformancePack")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ConformancePackName": "pack-crud-test",
                    "TemplateS3Uri": "s3://my-bucket/template.yaml"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConformancePackArn", notNullValue())
            .extract().path("ConformancePackArn");

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "TagResource")
            .contentType(CONTENT_TYPE)
            .body("{\"ResourceArn\": \"" + packArn + "\", \"Tags\": [{\"Key\": \"env\", \"Value\": \"prod\"}]}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(2)
    void describeConformancePacks() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConformancePacks")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConformancePackNames": ["pack-crud-test"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConformancePackDetails", hasSize(1))
            .body("ConformancePackDetails[0].ConformancePackName", equalTo("pack-crud-test"))
            .body("ConformancePackDetails[0].ConformancePackArn", notNullValue())
            .body("ConformancePackDetails[0].ConformancePackId", notNullValue())
            .body("ConformancePackDetails[0]", not(hasKey("DeliveryS3Bucket")))
            .body("ConformancePackDetails[0]", not(hasKey("DeliveryS3KeyPrefix")))
            .body("ConformancePackDetails[0]", not(hasKey("ConformancePackInputParameters")));
    }

    @Test
    @Order(3)
    void describeConformancePackStatus() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConformancePackStatus")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConformancePackNames": ["pack-crud-test"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConformancePackStatusDetails", hasSize(1))
            .body("ConformancePackStatusDetails[0].ConformancePackName", equalTo("pack-crud-test"))
            .body("ConformancePackStatusDetails[0].ConformancePackState", equalTo("CREATE_SUCCESSFUL"))
            .body("ConformancePackStatusDetails[0].LastUpdateRequestedTime", notNullValue());
    }

    @Test
    @Order(4)
    void deleteConformancePack() {
        packTagCall("ListTagsForResource", "").statusCode(200).body("Tags", hasSize(1));

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteConformancePack")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConformancePackName": "pack-crud-test"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // The deleted pack's ARN is not found by any of the tagging operations, and the
        // rejected TagResource does not bring its tags back.
        packTagCall("TagResource", ", \"Tags\": [{\"Key\": \"env\", \"Value\": \"prod\"}]")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
        packTagCall("UntagResource", ", \"TagKeys\": [\"env\"]")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
        packTagCall("ListTagsForResource", "")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    private ValidatableResponse packTagCall(String action, String extraMembers) {
        return given()
            .header("X-Amz-Target", TARGET_PREFIX + action)
            .contentType(CONTENT_TYPE)
            .body("{\"ResourceArn\": \"" + packArn + "\"" + extraMembers + "}")
        .when()
            .post("/")
        .then();
    }

    @Test
    @Order(5)
    void deleteNonexistentConformancePack() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteConformancePack")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConformancePackName": "no-such-pack"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("NoSuchConformancePackException"));
    }

    @Test
    @Order(6)
    void describeConformancePacksNonexistent() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConformancePacks")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConformancePackNames": ["no-such-pack"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("NoSuchConformancePackException"));
    }

    /** DescribeConformancePacks returns the DeliveryS3Bucket, DeliveryS3KeyPrefix and
     *  ConformancePackInputParameters PutConformancePack took, which an update replaces, and the
     *  Tags apply at creation only (config/2014-11-12). */
    @Test
    @Order(7)
    void putConformancePackKeepsItsDeliveryBucketInputParametersAndCreationTags() {
        String put = """
            {
                "ConformancePackName": "pack-fields-test",
                "TemplateS3Uri": "s3://my-bucket/template.yaml",
                %s
            }
            """;
        String describe = "{\"ConformancePackNames\": [\"pack-fields-test\"]}";
        String arn = post("PutConformancePack", put.formatted("""
                "DeliveryS3Bucket": "delivery-bucket",
                "DeliveryS3KeyPrefix": "packs/",
                "ConformancePackInputParameters": [
                    {"ParameterName": "MaxAgeDays", "ParameterValue": "90"},
                    {"ParameterName": "Env", "ParameterValue": "prod"}
                ],
                "Tags": [{"Key": "env", "Value": "prod"}]
                """))
            .then().statusCode(200).extract().path("ConformancePackArn");
        String listTags = "{\"ResourceArn\": \"" + arn + "\"}";

        post("DescribeConformancePacks", describe)
            .then().statusCode(200)
            .body("ConformancePackDetails[0].DeliveryS3Bucket", equalTo("delivery-bucket"))
            .body("ConformancePackDetails[0].DeliveryS3KeyPrefix", equalTo("packs/"))
            .body("ConformancePackDetails[0].ConformancePackInputParameters.ParameterName",
                contains("MaxAgeDays", "Env"))
            .body("ConformancePackDetails[0].ConformancePackInputParameters.ParameterValue", contains("90", "prod"));
        post("ListTagsForResource", listTags)
            .then().statusCode(200)
            .body("Tags", hasSize(1))
            .body("Tags[0].Key", equalTo("env"))
            .body("Tags[0].Value", equalTo("prod"));

        post("PutConformancePack", put.formatted("""
                "DeliveryS3Bucket": "other-bucket",
                "ConformancePackInputParameters": [{"ParameterName": "MaxAgeDays", "ParameterValue": "30"}],
                "Tags": [{"Key": "env", "Value": "dev"}, {"Key": "team", "Value": "sec"}]
                """))
            .then().statusCode(200).body("ConformancePackArn", equalTo(arn));

        post("DescribeConformancePacks", describe)
            .then().statusCode(200)
            .body("ConformancePackDetails[0].DeliveryS3Bucket", equalTo("other-bucket"))
            .body("ConformancePackDetails[0]", not(hasKey("DeliveryS3KeyPrefix")))
            .body("ConformancePackDetails[0].ConformancePackInputParameters.ParameterName", contains("MaxAgeDays"))
            .body("ConformancePackDetails[0].ConformancePackInputParameters.ParameterValue", contains("30"));
        post("ListTagsForResource", listTags)
            .then().statusCode(200)
            .body("Tags", hasSize(1))
            .body("Tags[0].Value", equalTo("prod"));

        post("DeleteConformancePack", "{\"ConformancePackName\": \"pack-fields-test\"}").then().statusCode(200);
    }

    /** The model leaves a tag's Key optional, so a tag without one keeps the operation's modelled
     *  InvalidParameterValueException, as on PutConfigRule, and no pack is stored. */
    @Test
    @Order(8)
    void putConformancePackRejectsATagWithoutAKeyWithoutCreatingThePack() {
        post("PutConformancePack", """
            {"ConformancePackName": "pack-bad-tags", "TemplateS3Uri": "s3://my-bucket/template.yaml",
             "Tags": [{"Value": "v"}]}
            """)
            .then().statusCode(400)
            .body("__type", equalTo("InvalidParameterValueException"));
        post("DescribeConformancePacks", "{\"ConformancePackNames\": [\"pack-bad-tags\"]}")
            .then().statusCode(400)
            .body("__type", equalTo("NoSuchConformancePackException"));
    }

    private static Response post(String action, String body) {
        return given()
            .header("X-Amz-Target", TARGET_PREFIX + action)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/");
    }
}
