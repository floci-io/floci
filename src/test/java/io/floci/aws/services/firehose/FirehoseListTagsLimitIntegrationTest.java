package io.floci.aws.services.firehose;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.CreateDeliveryStreamRequest;
import software.amazon.awssdk.services.firehose.model.DeleteDeliveryStreamRequest;
import software.amazon.awssdk.services.firehose.model.FirehoseException;
import software.amazon.awssdk.services.firehose.model.ListTagsForDeliveryStreamRequest;
import software.amazon.awssdk.services.firehose.model.Tag;
import software.amazon.awssdk.services.firehose.model.TagDeliveryStreamRequest;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class FirehoseListTagsLimitIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "Firehose_20150804.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void rejectsLimitsOutsideAwsModelRange() {
        String name = "tags-limit-" + UUID.randomUUID();
        given()
                .header("X-Amz-Target", TARGET_PREFIX + "CreateDeliveryStream")
                .contentType(CONTENT_TYPE)
                .body(Map.of("DeliveryStreamName", name))
                .post("/")
                .then().statusCode(200);
        given()
                .header("X-Amz-Target", TARGET_PREFIX + "TagDeliveryStream")
                .contentType(CONTENT_TYPE)
                .body(Map.of("DeliveryStreamName", name, "Tags", List.of(Map.of("Key", "a", "Value", "1"))))
                .post("/")
                .then().statusCode(200);

        for (long limit : List.of(0L, -1L, 51L, 4294967297L)) {
            given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListTagsForDeliveryStream")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamName", name, "Limit", limit))
                    .post("/")
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));
        }
        for (int limit : List.of(1, 50)) {
            given()
                    .header("X-Amz-Target", TARGET_PREFIX + "ListTagsForDeliveryStream")
                    .contentType(CONTENT_TYPE)
                    .body(Map.of("DeliveryStreamName", name, "Limit", limit))
                    .post("/")
                    .then().statusCode(200).body("Tags", hasSize(1));
        }
        given()
                .header("X-Amz-Target", TARGET_PREFIX + "DeleteDeliveryStream")
                .contentType(CONTENT_TYPE)
                .body(Map.of("DeliveryStreamName", name))
                .post("/")
                .then().statusCode(200);
    }

    @Test
    void sdkClientSeesValidationExceptionForLimitOutsideRange() {
        String name = "tags-limit-sdk-" + UUID.randomUUID();
        try (FirehoseClient firehose = AwsTestClients.create(
                FirehoseClient.builder(), "000000000000", Region.US_EAST_1)) {
            firehose.createDeliveryStream(CreateDeliveryStreamRequest.builder().deliveryStreamName(name).build());
            firehose.tagDeliveryStream(TagDeliveryStreamRequest.builder().deliveryStreamName(name)
                    .tags(Tag.builder().key("a").value("1").build()).build());

            for (int limit : List.of(0, 51)) {
                FirehoseException e = assertThrows(FirehoseException.class, () -> firehose.listTagsForDeliveryStream(
                        ListTagsForDeliveryStreamRequest.builder().deliveryStreamName(name).limit(limit).build()));
                assertEquals(400, e.statusCode());
                assertEquals("ValidationException", e.awsErrorDetails().errorCode());
            }
            assertEquals(1, firehose.listTagsForDeliveryStream(ListTagsForDeliveryStreamRequest.builder()
                    .deliveryStreamName(name).limit(50).build()).tags().size());
            firehose.deleteDeliveryStream(DeleteDeliveryStreamRequest.builder().deliveryStreamName(name).build());
        }
    }
}
