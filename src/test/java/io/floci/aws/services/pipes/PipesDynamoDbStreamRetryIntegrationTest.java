package io.floci.aws.services.pipes;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pipe from a DynamoDB stream to a target that does not exist, under the source's
 * {@code MaximumRetryAttempts}: the record is delivered, retried twice after its backoffs, and only
 * then named in a dead-letter message, after which the next record of the shard is read. The test
 * drives the polls and the poller's clock itself, so the times in the messages are exact.
 */
@QuarkusTest
class PipesDynamoDbStreamRetryIntegrationTest {

    private static final String SQS_CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final String QUEUE_URL_PREFIX = "http://localhost:4566/000000000000/";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Inject
    PipesPoller poller;

    @Inject
    PipesService pipes;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aFailedRecordIsRetriedThenSentToTheDeadLetterQueueAndTheNextRecordFollows() throws Exception {
        String table = "pipe-retry-orders";
        String dlq = "pipe-retry-dlq";
        AtomicLong clock = new AtomicLong(System.currentTimeMillis());
        poller.setClockForTest(clock::get);
        // The pipe's timer would race the polls this test makes; it does not fire within the test.
        poller.setPollIntervalForTest(Duration.ofDays(1).toMillis());
        try {
            String streamArn = ddb("CreateTable", """
                    {
                        "TableName": "%s",
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "BillingMode": "PAY_PER_REQUEST",
                        "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"}
                    }
                    """.formatted(table)).statusCode(200).extract().path("TableDescription.LatestStreamArn");
            sqs("CreateQueue", "QueueName", dlq);

            given()
                .contentType("application/json")
                .body("""
                    {
                        "Source": "%s",
                        "Target": "arn:aws:sqs:us-east-1:000000000000:pipe-retry-missing-target",
                        "RoleArn": "arn:aws:iam::000000000000:role/pipe-role",
                        "DesiredState": "RUNNING",
                        "SourceParameters": {
                            "DynamoDBStreamParameters": {
                                "StartingPosition": "TRIM_HORIZON",
                                "BatchSize": 1,
                                "MaximumRetryAttempts": 2,
                                "MaximumRecordAgeInSeconds": 21600,
                                "DeadLetterConfig": {"Arn": "arn:aws:sqs:us-east-1:000000000000:%s"}
                            }
                        }
                    }
                    """.formatted(streamArn, dlq))
            .when()
                .post("/v1/pipes/pipe-retry")
            .then()
                .statusCode(200);

            try {
                Pipe pipe = pipes.describePipe("pipe-retry", REGION);
                ddb("PutItem", "{\"TableName\":\"" + table + "\",\"Item\":{\"pk\":{\"S\":\"order-1\"}}}").statusCode(200);
                ddb("PutItem", "{\"TableName\":\"" + table + "\",\"Item\":{\"pk\":{\"S\":\"order-2\"}}}").statusCode(200);

                // Each record: a first attempt, a retry 300 ms later and another 600 ms after that, which
                // sends it to the dead-letter queue; then the next record, from where the first one ended.
                long start = clock.get();
                failThreeTimes(pipe, clock);
                List<String> dead = new ArrayList<>(receiveDeadLetters(dlq));
                assertEquals(1, dead.size(), "only the first record is done with: " + dead);
                failThreeTimes(pipe, clock);
                dead.addAll(receiveDeadLetters(dlq));
                assertEquals(2, dead.size(), dead.toString());
                List<Long> deadLettered = List.of(start + 900, start + 1_800);
                List<BigInteger> sequences = new ArrayList<>();
                for (int i = 0; i < dead.size(); i++) {
                    String body = dead.get(i);
                    JsonNode message = MAPPER.readTree(body);
                    assertEquals("RetryAttemptsExhausted", message.path("context").path("condition").asString(), body);
                    assertTrue(message.path("context").path("partnerResourceArn").asString().endsWith(":pipe/pipe-retry"), body);
                    JsonNode batch = message.path("DDBStreamBatchInfo");
                    assertEquals(1, batch.path("batchSize").asInt(), body);
                    assertEquals(streamArn, batch.path("streamArn").asString(), body);
                    assertEquals(Instant.ofEpochMilli(deadLettered.get(i)), Instant.parse(message.path("timestamp").asString()),
                            "a retry before its backoff ended, or one late, moves the dead-letter time: " + body);
                    sequences.add(new BigInteger(batch.path("startSequenceNumber").asString()));
                }
                assertTrue(sequences.get(0).compareTo(sequences.get(1)) < 0,
                        "the shard's records reach the dead-letter queue in order: " + dead);
            } finally {
                given().delete("/v1/pipes/pipe-retry").then().statusCode(200);
            }
        } finally {
            poller.setClockForTest(System::currentTimeMillis);
            poller.setPollIntervalForTest(PipesPoller.POLL_INTERVAL_MS);
        }
    }

    /**
     * Delivers the head record and retries it twice, each poll right when its backoff ends; a poll a
     * millisecond before finds the retry not due yet.
     */
    private void failThreeTimes(Pipe pipe, AtomicLong clock) {
        poller.pollDynamoDbStreams(pipe, REGION);
        for (long backoff : List.of(300L, 600L)) {
            clock.addAndGet(backoff - 1);
            poller.pollDynamoDbStreams(pipe, REGION);
            clock.incrementAndGet();
            poller.pollDynamoDbStreams(pipe, REGION);
        }
    }

    private List<String> receiveDeadLetters(String dlq) {
        return given()
                .contentType(SQS_CONTENT_TYPE)
                .formParam("Action", "ReceiveMessage")
                .formParam("QueueUrl", QUEUE_URL_PREFIX + dlq)
                .formParam("MaxNumberOfMessages", "10")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList("ReceiveMessageResponse.ReceiveMessageResult.Message.Body");
    }

    private static void sqs(String action, String name, String value) {
        given()
            .contentType(SQS_CONTENT_TYPE)
            .formParam("Action", action)
            .formParam(name, value)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
