package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.KinesisTestStreams;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.ListShardsResponse;
import software.amazon.awssdk.services.kinesis.model.Shard;
import software.amazon.awssdk.services.kinesis.model.ShardFilterType;

import java.util.List;

import static io.floci.aws.testing.KinesisTestStreams.shardId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Pins where ListShards starts, as an SDK client sees it. The reference says {@code ExclusiveStartShardId} lists
 * "the shards starting with the shard whose ID immediately follows" it, and that a {@code ShardFilter} of type
 * {@code AFTER_SHARD_ID} takes a {@code ShardId} that works the same way.
 */
@QuarkusTest
class KinesisListShardsStartIntegrationTest {

    private KinesisClient kinesis;
    private KinesisTestStreams streams;

    @BeforeEach
    void createClient() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
        streams = new KinesisTestStreams(kinesis);
    }

    @AfterEach
    void deleteOwnedStreams() {
        try {
            streams.close();
        } finally {
            kinesis.close();
        }
    }

    @Test
    void exclusiveStartShardIdListsTheShardsThatFollowIt() {
        String stream = streams.create("list-shards-start", 4);

        ListShardsResponse page = kinesis.listShards(request -> request.streamName(stream)
                .exclusiveStartShardId(shardId(1)));

        assertEquals(List.of(shardId(2), shardId(3)), shardIds(page));
        assertNull(page.nextToken());
    }

    @Test
    void afterShardIdFilterListsTheShardsThatFollowItsShardId() {
        String stream = streams.create("list-shards-after", 4);

        ListShardsResponse page = kinesis.listShards(request -> request.streamName(stream)
                .shardFilter(filter -> filter.type(ShardFilterType.AFTER_SHARD_ID).shardId(shardId(1))));

        assertEquals(List.of(shardId(2), shardId(3)), shardIds(page));
        assertNull(page.nextToken());
    }

    @Test
    void exclusiveStartAtTheLastShardListsNothing() {
        String stream = streams.create("list-shards-last", 3);

        ListShardsResponse page = kinesis.listShards(request -> request.streamName(stream)
                .exclusiveStartShardId(shardId(2)));

        assertEquals(List.of(), shardIds(page));
        assertNull(page.nextToken());
    }

    @Test
    void aTokenPageResumesAfterAPageThatStartedAfterAShard() {
        String stream = streams.create("list-shards-token", 5);

        ListShardsResponse first = kinesis.listShards(request -> request.streamName(stream)
                .exclusiveStartShardId(shardId(0)).maxResults(2));
        assertEquals(List.of(shardId(1), shardId(2)), shardIds(first));
        assertNotNull(first.nextToken());

        ListShardsResponse second = kinesis.listShards(request -> request.nextToken(first.nextToken()));
        assertEquals(List.of(shardId(3), shardId(4)), shardIds(second));
        assertNull(second.nextToken());
    }

    private static List<String> shardIds(ListShardsResponse response) {
        return response.shards().stream().map(Shard::shardId).toList();
    }
}
