package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.GetRecordsResponse;
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequestEntry;
import software.amazon.awssdk.services.kinesis.model.Record;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The page a {@code GetRecords} call serves is bounded by the {@code Limit} its caller asks for, and by the
 * documented default of 10,000 records when it asks for none, so a reader that asks for more than a thousand
 * records of a shard gets them in one call.
 */
@QuarkusTest
class KinesisGetRecordsLimitIntegrationTest {

    /** More records than one page, few enough that the 10 MiB response bound is not what a page stops at. */
    private static final int RECORDS = 1_500;

    private final List<String> streams = new ArrayList<>();
    private KinesisClient kinesis;

    @BeforeEach
    void createClient() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
    }

    @AfterEach
    void deleteOwnedStreams() {
        try {
            for (String stream : streams) {
                try {
                    kinesis.deleteStream(request -> request.streamName(stream));
                } catch (RuntimeException ignored) {
                    // A stream that will not delete must not strand the streams after it.
                }
            }
        } finally {
            streams.clear();
            kinesis.close();
        }
    }

    @Test
    void limitAboveOneThousandServesThatManyRecordsInOneCall() {
        String stream = streamWithRecords("limited-", RECORDS);

        assertEquals(RECORDS, page(stream, RECORDS).size());
    }

    /** AWS defaults the page to 10,000 records, which is the whole shard here. */
    @Test
    void callWithoutLimitServesTheWholeShard() {
        String stream = streamWithRecords("defaulted-", RECORDS);

        assertEquals(RECORDS, page(stream, null).size());
    }

    /** A smaller {@code Limit} bounds the page, and {@code NextShardIterator} carries the rest. */
    @Test
    void limitBelowTheShardBoundsThePageAndLeavesTheRestForTheNextCall() {
        String stream = streamWithRecords("bounded-", RECORDS);
        GetRecordsResponse first = kinesis.getRecords(request -> request.shardIterator(trimHorizonIterator(stream))
                .limit(500));

        assertEquals(500, first.records().size());
        assertEquals(RECORDS - 500, kinesis.getRecords(request -> request.shardIterator(first.nextShardIterator())
                .limit(1_000)).records().size());
    }

    /** The records of the shard, from its first. */
    private List<Record> page(String stream, Integer limit) {
        return kinesis.getRecords(request -> {
            request.shardIterator(trimHorizonIterator(stream));
            if (limit != null) {
                request.limit(limit);
            }
        }).records();
    }

    private String trimHorizonIterator(String stream) {
        String shard = kinesis.describeStream(request -> request.streamName(stream))
                .streamDescription().shards().getFirst().shardId();
        return kinesis.getShardIterator(request -> request.streamName(stream).shardId(shard)
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
    }

    /** A single-shard stream holding {@code count} records, deleted after the test. */
    private String streamWithRecords(String prefix, int count) {
        String stream = prefix + UUID.randomUUID();
        kinesis.createStream(request -> request.streamName(stream).shardCount(1));
        streams.add(stream);
        for (int from = 0; from < count; from += 500) {
            List<PutRecordsRequestEntry> entries = new ArrayList<>();
            for (int i = from; i < Math.min(from + 500, count); i++) {
                entries.add(PutRecordsRequestEntry.builder()
                        .data(SdkBytes.fromByteArray(("record-" + i).getBytes(StandardCharsets.UTF_8)))
                        .partitionKey("p" + i).build());
            }
            assertEquals(0, kinesis.putRecords(request -> request.streamName(stream).records(entries))
                    .failedRecordCount());
        }
        return stream;
    }
}
