package io.floci.aws.services.pipes;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pipe from a DynamoDB stream to a target that does not exist, under the source's
 * {@code MaximumRetryAttempts}: the record is delivered, retried twice, and only then named
 * in a dead-letter message, after which the next record of the shard is read.
 */
@QuarkusTest
class PipesDynamoDbStreamRetryIntegrationTest {

    private static final String SQS_CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final String QUEUE_URL_PREFIX = "http://localhost:4566/000000000000/";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aFailedRecordIsRetriedThenSentToTheDeadLetterQueueAndTheNextRecordFollows() throws Exception {
        String table = "pipe-retry-orders";
        String dlq = "pipe-retry-dlq";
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
            long written = System.currentTimeMillis();
            ddb("PutItem", "{\"TableName\":\"" + table + "\",\"Item\":{\"pk\":{\"S\":\"order-1\"}}}").statusCode(200);
            ddb("PutItem", "{\"TableName\":\"" + table + "\",\"Item\":{\"pk\":{\"S\":\"order-2\"}}}").statusCode(200);

            List<String> dead = new ArrayList<>();
            await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(250)).until(() -> {
                dead.addAll(given()
                        .contentType(SQS_CONTENT_TYPE)
                        .formParam("Action", "ReceiveMessage")
                        .formParam("QueueUrl", QUEUE_URL_PREFIX + dlq)
                        .formParam("MaxNumberOfMessages", "10")
                    .when()
                        .post("/")
                    .then()
                        .statusCode(200)
                        .extract().xmlPath().getList("ReceiveMessageResponse.ReceiveMessageResult.Message.Body"));
                return dead.size() >= 2;
            });

            assertEquals(2, dead.size());
            List<BigInteger> sequences = new ArrayList<>();
            for (String body : dead) {
                JsonNode message = MAPPER.readTree(body);
                assertEquals("RetryAttemptsExhausted", message.path("context").path("condition").asString(), body);
                assertTrue(message.path("context").path("partnerResourceArn").asString().endsWith(":pipe/pipe-retry"), body);
                JsonNode batch = message.path("DDBStreamBatchInfo");
                assertEquals(1, batch.path("batchSize").asInt(), body);
                assertEquals(streamArn, batch.path("streamArn").asString(), body);
                sequences.add(new BigInteger(batch.path("startSequenceNumber").asString()));
                long deadLettered = Instant.parse(message.path("timestamp").asString()).toEpochMilli();
                assertTrue(deadLettered - written >= 1_900L, "a first attempt and two retries, one poll apart at least, "
                        + "come before the dead-letter message: " + body);
            }
            assertTrue(sequences.get(0).compareTo(sequences.get(1)) < 0,
                    "the shard's records reach the dead-letter queue in order: " + dead);
        } finally {
            given().delete("/v1/pipes/pipe-retry").then().statusCode(200);
        }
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
