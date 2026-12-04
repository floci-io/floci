package io.floci.aws.services.kinesis;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the paging contract of DescribeStream on the AWS JSON endpoint: {@code Limit} defaults to and
 * is capped at 100 shards, {@code HasMoreShards} reports the remainder, and
 * {@code ExclusiveStartShardId} resumes with the shard that follows the one it names.
 */
@QuarkusTest
class KinesisDescribeStreamPagingIntegrationTest {

    private final List<String> streams = new ArrayList<>();

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteOwnedStreams() {
        for (String stream : streams) {
            kinesis("DeleteStream", Map.of("StreamName", stream)).then().statusCode(200);
        }
    }

    @Test
    void limitsEachPageToTheRequestedShardsAndReportsMoreShards() {
        String stream = createStream(3);

        Response page = describe(Map.of("StreamName", stream, "Limit", 2))
                .then().statusCode(200).extract().response();

        assertEquals(List.of(shardId(0), shardId(1)), shardIds(page));
        assertTrue(page.jsonPath().getBoolean("StreamDescription.HasMoreShards"));
    }

    @Test
    void returnsEveryShardAndStopsReportingMoreShardsWithinTheDefaultLimit() {
        String stream = createStream(3);

        Response page = describe(Map.of("StreamName", stream))
                .then().statusCode(200).extract().response();

        assertEquals(List.of(shardId(0), shardId(1), shardId(2)), shardIds(page));
        assertFalse(page.jsonPath().getBoolean("StreamDescription.HasMoreShards"));
    }

    @Test
    void capsTheRequestedLimitAtOneHundredShards() {
        String stream = createStream(101);

        Response page = describe(Map.of("StreamName", stream, "Limit", 1000))
                .then().statusCode(200).extract().response();

        List<String> ids = shardIds(page);
        assertEquals(100, ids.size());
        assertEquals(shardId(0), ids.getFirst());
        assertEquals(shardId(99), ids.getLast());
        assertTrue(page.jsonPath().getBoolean("StreamDescription.HasMoreShards"));
    }

    @Test
    void resumesAfterTheExclusiveStartShardIdUntilTheStreamIsExhausted() {
        String stream = createStream(5);

        Response first = describe(Map.of("StreamName", stream, "Limit", 2))
                .then().statusCode(200).extract().response();
        assertEquals(List.of(shardId(0), shardId(1)), shardIds(first));
        assertTrue(first.jsonPath().getBoolean("StreamDescription.HasMoreShards"));

        Response second = describe(Map.of("StreamName", stream, "Limit", 2,
                "ExclusiveStartShardId", shardIds(first).getLast()))
                .then().statusCode(200).extract().response();
        assertEquals(List.of(shardId(2), shardId(3)), shardIds(second));
        assertTrue(second.jsonPath().getBoolean("StreamDescription.HasMoreShards"));

        Response third = describe(Map.of("StreamName", stream, "Limit", 2,
                "ExclusiveStartShardId", shardIds(second).getLast()))
                .then().statusCode(200).extract().response();
        assertEquals(List.of(shardId(4)), shardIds(third));
        assertFalse(third.jsonPath().getBoolean("StreamDescription.HasMoreShards"));
    }

    @Test
    void returnsNoShardsWhenTheExclusiveStartIsTheLastShard() {
        String stream = createStream(3);

        Response page = describe(Map.of("StreamName", stream, "ExclusiveStartShardId", shardId(2)))
                .then().statusCode(200).extract().response();

        assertEquals(List.of(), shardIds(page));
        assertFalse(page.jsonPath().getBoolean("StreamDescription.HasMoreShards"));
    }

    private String createStream(int shardCount) {
        String stream = "describe-paging-" + UUID.randomUUID();
        kinesis("CreateStream", Map.of("StreamName", stream, "ShardCount", shardCount)).then().statusCode(200);
        streams.add(stream);
        return stream;
    }

    private Response describe(Map<String, ?> body) {
        return kinesis("DescribeStream", body);
    }

    private List<String> shardIds(Response response) {
        return response.jsonPath().getList("StreamDescription.Shards.ShardId", String.class);
    }

    private static String shardId(int index) {
        return String.format("shardId-%012d", index);
    }

    private Response kinesis(String action, Map<String, ?> body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261021/eu-central-2/kinesis/aws4_request")
                .header("X-Amz-Target", "Kinesis_20131202." + action).body(body).post("/");
    }
}
