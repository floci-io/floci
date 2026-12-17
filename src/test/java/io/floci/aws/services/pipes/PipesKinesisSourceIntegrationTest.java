package io.floci.aws.services.pipes;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static io.floci.aws.services.pipes.PipesTargetWaits.awaitTarget;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class PipesKinesisSourceIntegrationTest {

    private static final String STREAM = "pipe-two-shard-stream";
    private static final String QUEUE = "pipe-two-shard-target";
    private static final String PIPE = "two-shard-pipe";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterAll
    static void cleanUp() {
        given().contentType("application/json").delete("/v1/pipes/" + PIPE);
        kinesis("DeleteStream", "{\"StreamName\":\"" + STREAM + "\"}");
        sqs("DeleteQueue");
    }

    @Test
    void aPipeDeliversTheRecordsOfEveryShard() {
        kinesis("CreateStream", "{\"StreamName\":\"" + STREAM + "\",\"ShardCount\":2}").statusCode(200);
        sqs("CreateQueue").statusCode(200);
        given()
            .contentType("application/json")
            .body("""
                {
                    "Source": "arn:aws:kinesis:us-east-1:000000000000:stream/%s",
                    "Target": "arn:aws:sqs:us-east-1:000000000000:%s",
                    "RoleArn": "arn:aws:iam::000000000000:role/pipe-role",
                    "DesiredState": "RUNNING",
                    "SourceParameters": {"KinesisStreamParameters": {"StartingPosition": "TRIM_HORIZON"}}
                }
                """.formatted(STREAM, QUEUE))
        .when()
            .post("/v1/pipes/" + PIPE)
        .then()
            .statusCode(200);

        String firstEventId = putRecord("0", "shardId-000000000000");
        String secondEventId = putRecord("340282366920938463463374607431768211455", "shardId-000000000001");

        StringBuilder received = new StringBuilder();
        awaitTarget("records of both shards",
                () -> received.append(sqs("ReceiveMessage").statusCode(200).extract().asString()).toString(),
                messages -> messages.contains(firstEventId) && messages.contains(secondEventId));
    }

    private static String putRecord(String explicitHashKey, String expectedShardId) {
        String sequenceNumber = kinesis("PutRecord", """
                {"StreamName":"%s","Data":"aGVsbG8=","PartitionKey":"pk","ExplicitHashKey":"%s"}
                """.formatted(STREAM, explicitHashKey))
            .statusCode(200)
            .body("ShardId", equalTo(expectedShardId))
            .extract().path("SequenceNumber");
        return expectedShardId + ":" + sequenceNumber;
    }

    private static ValidatableResponse kinesis(String action, String body) {
        return given()
            .header("X-Amz-Target", "Kinesis_20131202." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body.getBytes(StandardCharsets.UTF_8))
        .when()
            .post("/")
        .then();
    }

    private static ValidatableResponse sqs(String action) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", action)
            .formParam("QueueName", QUEUE)
            .formParam("QueueUrl", "http://localhost:4566/000000000000/" + QUEUE)
        .when()
            .post("/")
        .then();
    }
}
