package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.DescribeStreamRequest;
import software.amazon.awssdk.services.kinesis.model.DescribeStreamResponse;
import software.amazon.awssdk.services.kinesis.model.Shard;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the paging contract of DescribeStream as an SDK client sees it: {@code Limit} defaults to and is capped at
 * 100 shards, {@code HasMoreShards} reports the remainder, and {@code ExclusiveStartShardId} resumes with the shard
 * that follows the one it names. {@code StreamDescription} has no cursor member, so a client has to carry the last
 * {@code ShardId} of a page into the next request itself.
 */
@QuarkusTest
class KinesisDescribeStreamPagingIntegrationTest {

    private KinesisClient kinesis;
    private final List<String> streams = new ArrayList<>();

    @BeforeEach
    void createClient() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
    }

    @AfterEach
    void deleteOwnedStreams() {
        for (String stream : streams) {
            kinesis.deleteStream(request -> request.streamName(stream));
        }
        streams.clear();
        kinesis.close();
    }

    @Test
    void limitsEachPageToTheRequestedShardsAndReportsMoreShards() {
        String stream = createStream(3);

        DescribeStreamResponse page = kinesis.describeStream(request -> request.streamName(stream).limit(2));

        assertEquals(List.of(shardId(0), shardId(1)), shardIds(page));
        assertTrue(page.streamDescription().hasMoreShards());
    }

    @Test
    void returnsEveryShardAndStopsReportingMoreShardsWithinTheDefaultLimit() {
        String stream = createStream(3);

        DescribeStreamResponse page = kinesis.describeStream(request -> request.streamName(stream));

        assertEquals(List.of(shardId(0), shardId(1), shardId(2)), shardIds(page));
        assertFalse(page.streamDescription().hasMoreShards());
    }

    @Test
    void capsTheRequestedLimitAtOneHundredShards() {
        String stream = createStream(101);

        DescribeStreamResponse page = kinesis.describeStream(request -> request.streamName(stream).limit(1000));

        List<String> ids = shardIds(page);
        assertEquals(100, ids.size());
        assertEquals(shardId(0), ids.getFirst());
        assertEquals(shardId(99), ids.getLast());
        assertTrue(page.streamDescription().hasMoreShards());
    }

    @Test
    void resumesAfterTheExclusiveStartShardIdUntilTheStreamIsExhausted() {
        String stream = createStream(5);

        DescribeStreamResponse first = kinesis.describeStream(request -> request.streamName(stream).limit(2));
        assertEquals(List.of(shardId(0), shardId(1)), shardIds(first));
        assertTrue(first.streamDescription().hasMoreShards());

        DescribeStreamResponse second = kinesis.describeStream(request -> request.streamName(stream)
                .limit(2).exclusiveStartShardId(shardIds(first).getLast()));
        assertEquals(List.of(shardId(2), shardId(3)), shardIds(second));
        assertTrue(second.streamDescription().hasMoreShards());

        DescribeStreamResponse third = kinesis.describeStream(request -> request.streamName(stream)
                .limit(2).exclusiveStartShardId(shardIds(second).getLast()));
        assertEquals(List.of(shardId(4)), shardIds(third));
        assertFalse(third.streamDescription().hasMoreShards());
    }

    @Test
    void returnsNoShardsWhenTheExclusiveStartIsTheLastShard() {
        String stream = createStream(3);

        DescribeStreamResponse page = kinesis.describeStream(request -> request.streamName(stream)
                .exclusiveStartShardId(shardId(2)));

        assertEquals(List.of(), shardIds(page));
        assertFalse(page.streamDescription().hasMoreShards());
    }

    /**
     * The walk the botocore {@code DescribeStream} paginator describes: {@code Limit} bounds a page,
     * {@code HasMoreShards} says whether another one exists and the last {@code ShardId} seen is the next
     * {@code ExclusiveStartShardId}. Following it has to visit every shard of the stream exactly once.
     */
    @Test
    void thePaginatorWalkReachesEveryShardByCarryingTheLastShardIdForward() {
        String stream = createStream(7);

        List<String> walked = new ArrayList<>();
        String cursor = null;
        boolean exhausted = false;
        for (int pages = 0; !exhausted && pages < 10; pages++) {
            DescribeStreamRequest.Builder builder = DescribeStreamRequest.builder().streamName(stream).limit(3);
            if (cursor != null) {
                builder.exclusiveStartShardId(cursor);
            }
            DescribeStreamResponse response = kinesis.describeStream(builder.build());
            List<String> ids = shardIds(response);
            walked.addAll(ids);
            exhausted = !response.streamDescription().hasMoreShards();
            cursor = ids.getLast();
        }

        assertTrue(exhausted, "DescribeStream kept reporting more shards on a 7 shard stream");
        assertEquals(List.of(shardId(0), shardId(1), shardId(2), shardId(3), shardId(4), shardId(5), shardId(6)),
                walked);
    }

    private String createStream(int shardCount) {
        String stream = "describe-paging-" + UUID.randomUUID();
        kinesis.createStream(request -> request.streamName(stream).shardCount(shardCount));
        streams.add(stream);
        return stream;
    }

    private List<String> shardIds(DescribeStreamResponse response) {
        return response.streamDescription().shards().stream().map(Shard::shardId).toList();
    }

    private static String shardId(int index) {
        return String.format("shardId-%012d", index);
    }
}
