package io.floci.aws.services.configservice;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConfigurationRecorderIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "StarlingDoveService.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // --- Configuration Recorder ---

    @Test
    @Order(1)
    void putConfigurationRecorder() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ConfigurationRecorder": {
                        "name": "default",
                        "roleARN": "arn:aws:iam::123456789012:role/config-role",
                        "recordingGroup": {
                            "allSupported": true,
                            "includeGlobalResourceTypes": false
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(2)
    void describeConfigurationRecorders() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderNames": ["default"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders", hasSize(1))
            .body("ConfigurationRecorders[0].name", equalTo("default"))
            .body("ConfigurationRecorders[0].roleARN", equalTo("arn:aws:iam::123456789012:role/config-role"))
            .body("ConfigurationRecorders[0].recordingGroup.allSupported", equalTo(true));

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders", hasSize(1));
    }

    @Test
    @Order(3)
    void startWithoutDeliveryChannelFailsWithoutChangingStatus() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "StartConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("{\"ConfigurationRecorderName\": \"default\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("NoAvailableDeliveryChannelException"))
            .body("message", equalTo("Delivery channel is not available to start configuration recorder."));

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorderStatus")
            .contentType(CONTENT_TYPE)
            .body("{\"ConfigurationRecorderNames\": [\"default\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecordersStatus[0].recording", equalTo(false))
            .body("ConfigurationRecordersStatus[0].lastStartTime", nullValue());
    }

    @Test
    @Order(5)
    void startConfigurationRecorder() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "StartConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(6)
    void describeConfigurationRecorderStatusAfterStart() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorderStatus")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderNames": ["default"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecordersStatus", hasSize(1))
            .body("ConfigurationRecordersStatus[0].name", equalTo("default"))
            .body("ConfigurationRecordersStatus[0].recording", equalTo(true))
            .body("ConfigurationRecordersStatus[0].lastStatus", equalTo("SUCCESS"))
            .body("ConfigurationRecordersStatus[0].lastStartTime", notNullValue());
    }

    @Test
    @Order(7)
    void stopConfigurationRecorder() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "StopConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(8)
    void describeConfigurationRecorderStatusAfterStop() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorderStatus")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderNames": ["default"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecordersStatus[0].recording", equalTo(false))
            .body("ConfigurationRecordersStatus[0].lastStopTime", notNullValue());
    }

    @Test
    @Order(9)
    void startNonexistentConfigurationRecorder() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "StartConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "no-such-recorder"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("NoSuchConfigurationRecorderException"))
            .body("message", equalTo("The name of the configuration recorder you entered cannot be found. Verify the configuration recorder name, and try again."));
    }

    // --- Delivery Channel ---

    @Test
    @Order(4)
    void putDeliveryChannel() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutDeliveryChannel")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "DeliveryChannel": {
                        "name": "default",
                        "s3BucketName": "my-config-bucket",
                        "s3KeyPrefix": "config-snapshots",
                        "configSnapshotDeliveryProperties": {
                            "deliveryFrequency": "Twelve_Hours"
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(10)
    void describeDeliveryChannels() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeDeliveryChannels")
            .contentType(CONTENT_TYPE)
            .body("""
                {"DeliveryChannelNames": ["default"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeliveryChannels", hasSize(1))
            .body("DeliveryChannels[0].name", equalTo("default"))
            .body("DeliveryChannels[0].s3BucketName", equalTo("my-config-bucket"))
            .body("DeliveryChannels[0].s3KeyPrefix", equalTo("config-snapshots"))
            .body("DeliveryChannels[0].configSnapshotDeliveryProperties.deliveryFrequency", equalTo("Twelve_Hours"));

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeDeliveryChannels")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeliveryChannels", hasSize(1));
    }

    // --- Deletes ---

    @Test
    @Order(11)
    void deleteDeliveryChannelWhileRecorderRunning() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "StartConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryChannel")
            .contentType(CONTENT_TYPE)
            .body("""
                {"DeliveryChannelName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("LastDeliveryChannelDeleteFailedException"))
            .body("message", equalTo("Failed to delete last specified delivery channel with name 'default', "
                    + "because there is a running configuration recorder."));
    }

    @Test
    @Order(12)
    void deleteDeliveryChannelAfterRecorderStopped() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "StopConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryChannel")
            .contentType(CONTENT_TYPE)
            .body("""
                {"DeliveryChannelName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(13)
    void deleteDeliveryChannelAgain() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryChannel")
            .contentType(CONTENT_TYPE)
            .body("""
                {"DeliveryChannelName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("NoSuchDeliveryChannelException"))
            .body("message", equalTo("Cannot find delivery channel with specified name 'default'."));
    }

    @Test
    @Order(14)
    void deleteConfigurationRecorder() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(15)
    void describeConfigurationRecordersAfterDelete() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders", hasSize(0));
    }

    @Test
    @Order(16)
    void deleteConfigurationRecorderAgain() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("NoSuchConfigurationRecorderException"));
    }

    @Test
    @Order(17)
    void recordingStrategyRoundTrips() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorder": {"name": "default", "roleARN": "arn:aws:iam::123456789012:role/r",
                    "recordingGroup": {"allSupported": true, "includeGlobalResourceTypes": true,
                        "recordingStrategy": {"useOnly": "ALL_SUPPORTED_RESOURCE_TYPES"}}}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders[0].recordingGroup.recordingStrategy.useOnly",
                equalTo("ALL_SUPPORTED_RESOURCE_TYPES"))
            .body("ConfigurationRecorders[0].recordingGroup.allSupported", equalTo(true));
    }

    @Test
    @Order(18)
    void exclusionsAndRecordingModeRoundTrip() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorder": {"name": "default", "roleARN": "arn:aws:iam::123456789012:role/r",
                    "recordingGroup": {"allSupported": false, "includeGlobalResourceTypes": false,
                        "exclusionByResourceTypes": {"resourceTypes": ["AWS::EC2::Instance"]},
                        "recordingStrategy": {"useOnly": "EXCLUSION_BY_RESOURCE_TYPES"}},
                    "recordingMode": {"recordingFrequency": "DAILY",
                        "recordingModeOverrides": [{"description": "continuous buckets",
                            "resourceTypes": ["AWS::S3::Bucket"], "recordingFrequency": "CONTINUOUS"}]}}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders[0].recordingGroup.exclusionByResourceTypes.resourceTypes",
                contains("AWS::EC2::Instance"))
            .body("ConfigurationRecorders[0].recordingGroup.recordingStrategy.useOnly",
                equalTo("EXCLUSION_BY_RESOURCE_TYPES"))
            .body("ConfigurationRecorders[0].recordingMode.recordingFrequency", equalTo("DAILY"))
            .body("ConfigurationRecorders[0].recordingMode.recordingModeOverrides", hasSize(1))
            .body("ConfigurationRecorders[0].recordingMode.recordingModeOverrides[0].description",
                equalTo("continuous buckets"))
            .body("ConfigurationRecorders[0].recordingMode.recordingModeOverrides[0].resourceTypes",
                contains("AWS::S3::Bucket"))
            .body("ConfigurationRecorders[0].recordingMode.recordingModeOverrides[0].recordingFrequency",
                equalTo("CONTINUOUS"));
    }

    @Test
    @Order(19)
    void absentFieldsAreNotSynthesized() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorder": {"name": "default", "roleARN": "arn:aws:iam::123456789012:role/r",
                    "recordingGroup": {"allSupported": true, "includeGlobalResourceTypes": false}}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders[0].recordingGroup", not(hasKey("recordingStrategy")))
            .body("ConfigurationRecorders[0].recordingGroup", not(hasKey("exclusionByResourceTypes")))
            .body("ConfigurationRecorders[0]", not(hasKey("recordingMode")));
    }

    /** PutConfigurationRecorder's Tags is a TagsList, and the operation models ValidationException. */
    @Test
    @Order(20)
    void putConfigurationRecorderRejectsAnInvalidTagWithoutStoringIt() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorder": {"name": "default", "roleARN": "arn:aws:iam::123456789012:role/r"},
                 "Tags": [{"Key": "", "Value": "red"}]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders", hasSize(0));
    }

    @Test
    @Order(21)
    void recorderTagsAreListedUnderItsArnUntilItIsDeleted() {
        given()
            .header("X-Amz-Target", TARGET_PREFIX + "PutConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorder": {"name": "default", "roleARN": "arn:aws:iam::123456789012:role/r"},
                 "Tags": [{"Key": "team", "Value": "red"}]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        String arn = given()
            .header("X-Amz-Target", TARGET_PREFIX + "DescribeConfigurationRecorders")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConfigurationRecorders[0].arn",
                matchesPattern("arn:aws:config:us-east-1:\\d{12}:configuration-recorder/default/\\w+"))
            .extract().path("ConfigurationRecorders[0].arn");

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "ListTagsForResource")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceArn": "%s"}
                """.formatted(arn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Tags", hasSize(1))
            .body("Tags[0].Key", equalTo("team"))
            .body("Tags[0].Value", equalTo("red"));

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "DeleteConfigurationRecorder")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ConfigurationRecorderName": "default"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", TARGET_PREFIX + "ListTagsForResource")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceArn": "%s"}
                """.formatted(arn))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(22)
    void bothDescribeCallsReturnAndFilterByTheRecorderArn() {
        RestAssuredJsonUtils.awsAction("StarlingDoveService", "PutConfigurationRecorder", """
            {"ConfigurationRecorder": {"name": "default", "roleARN": "arn:aws:iam::123456789012:role/r"}}
            """)
            .then().statusCode(200);
        String arn = RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorders", "{}")
            .then().statusCode(200)
            .extract().path("ConfigurationRecorders[0].arn");

        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorderStatus", "{}")
            .then().statusCode(200)
            .body("ConfigurationRecordersStatus[0].arn", equalTo(arn));
        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorders", """
            {"Arn": "%s"}
            """.formatted(arn))
            .then().statusCode(200)
            .body("ConfigurationRecorders.arn", contains(arn));
        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorderStatus", """
            {"Arn": "%s", "ConfigurationRecorderNames": ["default"]}
            """.formatted(arn))
            .then().statusCode(200)
            .body("ConfigurationRecordersStatus.arn", contains(arn));
    }

    @Test
    @Order(23)
    void anArnOrNameThatMissesTheRecorderIsNoSuchConfigurationRecorder() {
        String arn = RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorders", "{}")
            .then().statusCode(200)
            .extract().path("ConfigurationRecorders[0].arn");
        String ghost = "arn:aws:config:us-east-1:000000000000:configuration-recorder/default/ghost";

        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorders", """
            {"Arn": "%s"}
            """.formatted(ghost))
            .then().statusCode(400)
            .body("__type", equalTo("NoSuchConfigurationRecorderException"));
        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorderStatus", """
            {"Arn": "%s"}
            """.formatted(ghost))
            .then().statusCode(400)
            .body("__type", equalTo("NoSuchConfigurationRecorderException"));
        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorders", """
            {"Arn": "%s", "ConfigurationRecorderNames": ["other"]}
            """.formatted(arn))
            .then().statusCode(400)
            .body("__type", equalTo("NoSuchConfigurationRecorderException"));
        RestAssuredJsonUtils.awsAction("StarlingDoveService", "DescribeConfigurationRecorderStatus", """
            {"Arn": "%s", "ConfigurationRecorderNames": ["other"]}
            """.formatted(arn))
            .then().statusCode(400)
            .body("__type", equalTo("NoSuchConfigurationRecorderException"));
    }

    /** Arn is an AmazonResourceName, 1-1000 characters, on both Describe calls. */
    @Test
    @Order(24)
    void anArnOutsideItsModeledLengthIsAValidationException() {
        for (String action : List.of("DescribeConfigurationRecorders", "DescribeConfigurationRecorderStatus")) {
            RestAssuredJsonUtils.awsAction("StarlingDoveService", action, "{\"Arn\": \"\"}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Invalid parameter at 'Arn' failed to satisfy constraint: "
                        + "'Member must have length greater than or equal to 1'"));
            RestAssuredJsonUtils.awsAction("StarlingDoveService", action, "{\"Arn\": \"" + "a".repeat(1001) + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Invalid parameter at 'Arn' failed to satisfy constraint: "
                        + "'Member must have length less than or equal to 1000'"));
        }
    }
}
