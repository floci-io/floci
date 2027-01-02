package io.floci.aws.services.kinesis;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static io.floci.aws.testing.KinesisRequests.kinesis;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * The actions the Kinesis Data Streams guide lists among those a resource-based policy can share act on the stream or
 * the consumer another account's ARN names, in that account: "To perform a cross-account action, you must specify the
 * stream ARN for data stream access, the queue ARN for queue access, and the consumer ARN for registered consumer
 * access." Access is not enforced here, so each is allowed. Each action the generated request resources read in their
 * account is called below by ARN, and GetRecords also by the iterator alone.
 */
@QuarkusTest
class KinesisCrossAccountStreamIntegrationTest {

    private static final String OWNER = "111111111111";
    private static final String OWNER_AUTH = "AWS4-HMAC-SHA256 Credential=" + OWNER
            + "/20260215/us-east-1/kinesis/aws4_request, SignedHeaders=host, Signature=abc";
    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String SHARD = "shardId-000000000000";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void recordCallsWriteAndReadTheStreamOfTheAccountItsArnNames() {
        String name = streamName("records");
        String arn = createOwnersStream(name);

        kinesis("DescribeStreamSummary", "{\"StreamARN\": \"" + arn + "\"}")
            .statusCode(200)
            .body("StreamDescriptionSummary.StreamARN", equalTo(arn));
        kinesis("ListShards", "{\"StreamARN\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Shards", hasSize(1));
        kinesis("PutRecord", "{\"StreamARN\": \"" + arn + "\", \"Data\": \"" + data("a")
                + "\", \"PartitionKey\": \"k\"}")
            .statusCode(200);
        kinesis("PutRecords", "{\"StreamARN\": \"" + arn + "\", \"Records\": [{\"Data\": \"" + data("b")
                + "\", \"PartitionKey\": \"k\"}]}")
            .statusCode(200)
            .body("FailedRecordCount", equalTo(0));
        String iterator = kinesis("GetShardIterator", "{\"StreamARN\": \"" + arn + "\", \"ShardId\": \"" + SHARD
                + "\", \"ShardIteratorType\": \"TRIM_HORIZON\"}")
            .statusCode(200)
            .extract().path("ShardIterator");
        String next = kinesis("GetRecords", "{\"StreamARN\": \"" + arn + "\", \"ShardIterator\": \"" + iterator + "\"}")
            .statusCode(200)
            .body("Records", hasSize(2))
            .extract().path("NextShardIterator");
        // The iterator reads the stream it was taken on, the owner's, named by it alone as by its continuation.
        kinesis("GetRecords", "{\"ShardIterator\": \"" + iterator + "\"}")
            .statusCode(200)
            .body("Records", hasSize(2));
        kinesis("PutRecord", "{\"StreamARN\": \"" + arn + "\", \"Data\": \"" + data("c")
                + "\", \"PartitionKey\": \"k\"}")
            .statusCode(200);
        kinesis("GetRecords", "{\"ShardIterator\": \"" + next + "\"}")
            .statusCode(200)
            .body("Records", hasSize(1));

        // The owner reads the records written, and the caller has no stream of that name of its own.
        asOwner("GetRecords", "{\"ShardIterator\": \"" + ownersIterator(name) + "\"}")
            .statusCode(200)
            .body("Records", hasSize(3));
        kinesis("DescribeStreamSummary", "{\"StreamName\": \"" + name + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void theCallersOwnStreamOfTheSameNameIsNotTheOneAnArnOfAnotherAccountNames() {
        String name = streamName("same-name");
        String arn = createOwnersStream(name);
        kinesis("CreateStream", "{\"StreamName\": \"" + name + "\", \"ShardCount\": 1}")
            .statusCode(200);

        kinesis("PutRecord", "{\"StreamARN\": \"" + arn + "\", \"Data\": \"" + data("a")
                + "\", \"PartitionKey\": \"k\"}")
            .statusCode(200);

        asOwner("GetRecords", "{\"ShardIterator\": \"" + ownersIterator(name) + "\"}")
            .statusCode(200)
            .body("Records", hasSize(1));
        String own = kinesis("GetShardIterator", "{\"StreamName\": \"" + name + "\", \"ShardId\": \"" + SHARD
                + "\", \"ShardIteratorType\": \"TRIM_HORIZON\"}")
            .statusCode(200)
            .extract().path("ShardIterator");
        kinesis("GetRecords", "{\"ShardIterator\": \"" + own + "\"}")
            .statusCode(200)
            .body("Records", hasSize(0));
    }

    @Test
    void consumerCallsDescribeTheConsumerOfTheAccountItsArnNames() {
        String name = streamName("consumer");
        String arn = createOwnersStream(name);
        String consumerArn = asOwner("RegisterStreamConsumer", "{\"StreamARN\": \"" + arn
                + "\", \"ConsumerName\": \"reader\"}")
            .statusCode(200)
            .extract().path("Consumer.ConsumerARN");

        kinesis("DescribeStreamConsumer", "{\"ConsumerARN\": \"" + consumerArn + "\"}")
            .statusCode(200)
            .body("ConsumerDescription.ConsumerARN", equalTo(consumerArn))
            .body("ConsumerDescription.StreamARN", equalTo(arn));
    }

    private static String createOwnersStream(String name) {
        asOwner("CreateStream", "{\"StreamName\": \"" + name + "\", \"ShardCount\": 1}")
            .statusCode(200);
        return asOwner("DescribeStreamSummary", "{\"StreamName\": \"" + name + "\"}")
            .statusCode(200)
            .extract().path("StreamDescriptionSummary.StreamARN");
    }

    private static String ownersIterator(String name) {
        return asOwner("GetShardIterator", "{\"StreamName\": \"" + name + "\", \"ShardId\": \"" + SHARD
                + "\", \"ShardIteratorType\": \"TRIM_HORIZON\"}")
            .statusCode(200)
            .extract().path("ShardIterator");
    }

    private static ValidatableResponse asOwner(String action, String body) {
        return given()
            .header("X-Amz-Target", "Kinesis_20131202." + action)
            .header("Authorization", OWNER_AUTH)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static String data(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String streamName(String prefix) {
        return "xacct-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
