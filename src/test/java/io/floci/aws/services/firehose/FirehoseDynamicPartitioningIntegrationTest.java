package io.floci.aws.services.firehose;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class FirehoseDynamicPartitioningIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "Firehose_20150804.";
    private static final String DESTINATION = "DeliveryStreamDescription.Destinations[0].ExtendedS3DestinationDescription.";
    private static final String DESTINATION_SHAPE = """
            "RoleARN": "arn:aws:iam::000000000000:role/firehose-delivery-role",
            "BucketARN": "arn:aws:s3:::partitioning-archive",
            "DynamicPartitioningConfiguration": %s""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anUpdateReplacesTheConfigurationWholeAndAnUpdateOmittingItKeepsIt() {
        String stream = "partitioning-update-stream";
        call("CreateDeliveryStream", """
                {"DeliveryStreamName": "%s", "ExtendedS3DestinationConfiguration": {%s}}
                """.formatted(stream, DESTINATION_SHAPE.formatted(
                        "{\"Enabled\": true, \"RetryOptions\": {\"DurationInSeconds\": 300}}")))
            .statusCode(200);
        describe(stream)
            .body(DESTINATION + "DynamicPartitioningConfiguration.Enabled", equalTo(true))
            .body(DESTINATION + "DynamicPartitioningConfiguration.RetryOptions.DurationInSeconds", equalTo(300));

        update(stream, "1", "\"DynamicPartitioningConfiguration\": {\"Enabled\": true}").statusCode(200);
        describe(stream)
            .body(DESTINATION + "DynamicPartitioningConfiguration.Enabled", equalTo(true))
            .body(DESTINATION + "DynamicPartitioningConfiguration.RetryOptions", nullValue());

        update(stream, "2", "\"Prefix\": \"other/\"").statusCode(200);
        describe(stream)
            .body(DESTINATION + "Prefix", equalTo("other/"))
            .body(DESTINATION + "DynamicPartitioningConfiguration.Enabled", equalTo(true));
    }

    @Test
    void theLegacyShapeDropsTheConfiguration() {
        String stream = "partitioning-legacy-stream";
        call("CreateDeliveryStream", """
                {"DeliveryStreamName": "%s", "S3DestinationConfiguration": {%s}}
                """.formatted(stream, DESTINATION_SHAPE.formatted("{\"Enabled\": true}")))
            .statusCode(200);

        describe(stream).body(DESTINATION + "DynamicPartitioningConfiguration", nullValue());
    }

    @Test
    void aRetryDurationOutOfRangeIsRejectedOnCreateAndUpdate() {
        String stream = "partitioning-range-stream";
        call("CreateDeliveryStream", """
                {"DeliveryStreamName": "%s", "ExtendedS3DestinationConfiguration": {%s}}
                """.formatted(stream, DESTINATION_SHAPE.formatted(
                        "{\"Enabled\": true, \"RetryOptions\": {\"DurationInSeconds\": 7201}}")))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", containsString("dynamicPartitioningConfiguration.retryOptions.durationInSeconds"));

        call("CreateDeliveryStream", """
                {"DeliveryStreamName": "%s", "ExtendedS3DestinationConfiguration": {%s}}
                """.formatted(stream, DESTINATION_SHAPE.formatted("{\"Enabled\": true}")))
            .statusCode(200);
        update(stream, "1", "\"DynamicPartitioningConfiguration\": {\"RetryOptions\": {\"DurationInSeconds\": -1}}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    private static ValidatableResponse update(String stream, String versionId, String members) {
        return call("UpdateDestination", """
                {"DeliveryStreamName": "%s", "CurrentDeliveryStreamVersionId": "%s",
                 "DestinationId": "destinationId-000000000001", "ExtendedS3DestinationUpdate": {%s}}
                """.formatted(stream, versionId, members));
    }

    private static ValidatableResponse describe(String stream) {
        return call("DescribeDeliveryStream", "{\"DeliveryStreamName\": \"" + stream + "\"}").statusCode(200);
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", TARGET_PREFIX + action)
            .body(body)
        .when()
            .post("/")
        .then();
    }
}
