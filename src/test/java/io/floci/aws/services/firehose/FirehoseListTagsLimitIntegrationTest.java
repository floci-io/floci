package io.floci.aws.services.firehose;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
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
import java.util.UUID;

import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class FirehoseListTagsLimitIntegrationTest {

    private static final String TARGET = "Firehose_20150804";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void rejectsLimitsOutsideAwsModelRange() {
        String name = "tags-limit-" + UUID.randomUUID();
        awsAction(TARGET, "CreateDeliveryStream", "{\"DeliveryStreamName\":\"" + name + "\"}")
                .then().statusCode(200);
        try {
            awsAction(TARGET, "TagDeliveryStream", "{\"DeliveryStreamName\":\"" + name
                    + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"1\"}]}")
                    .then().statusCode(200);

            for (String limit : List.of("0", "-1")) {
                listTags(name, limit).then().statusCode(400)
                        .body("__type", equalTo("ValidationException"))
                        .body("message", equalTo("1 validation error detected: Value at 'limit' failed to "
                                + "satisfy constraint: Member must have value greater than or equal to 1"));
            }
            for (String limit : List.of("51", "4294967297")) {
                listTags(name, limit).then().statusCode(400)
                        .body("__type", equalTo("ValidationException"))
                        .body("message", equalTo("1 validation error detected: Value at 'limit' failed to "
                                + "satisfy constraint: Member must have value less than or equal to 50"));
            }
            for (String limit : List.of("1", "50")) {
                listTags(name, limit).then().statusCode(200).body("Tags", hasSize(1));
            }
        } finally {
            awsAction(TARGET, "DeleteDeliveryStream", "{\"DeliveryStreamName\":\"" + name + "\"}");
        }
    }

    private static Response listTags(String name, String limit) {
        return awsAction(TARGET, "ListTagsForDeliveryStream",
                "{\"DeliveryStreamName\":\"" + name + "\",\"Limit\":" + limit + "}");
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
                assertEquals("1 validation error detected: Value at 'limit' failed to satisfy constraint: "
                        + "Member must have value " + (limit < 1 ? "greater than or equal to 1" : "less than or equal to 50"),
                        e.awsErrorDetails().errorMessage());
            }
            assertEquals(1, firehose.listTagsForDeliveryStream(ListTagsForDeliveryStreamRequest.builder()
                    .deliveryStreamName(name).limit(50).build()).tags().size());
            firehose.deleteDeliveryStream(DeleteDeliveryStreamRequest.builder().deliveryStreamName(name).build());
        }
    }
}
