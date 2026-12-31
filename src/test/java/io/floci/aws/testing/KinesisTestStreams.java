package io.floci.aws.testing;

import software.amazon.awssdk.services.kinesis.KinesisClient;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Streams a test creates through an SDK client, each under a unique name and deleted on {@link #close()}, and the
 * shard IDs Kinesis gives a new stream's shards in order.
 */
public final class KinesisTestStreams implements AutoCloseable {

    private final KinesisClient kinesis;
    private final List<String> streams = new ArrayList<>();

    public KinesisTestStreams(KinesisClient kinesis) {
        this.kinesis = kinesis;
    }

    public String create(String prefix, int shardCount) {
        String stream = prefix + "-" + UUID.randomUUID();
        kinesis.createStream(request -> request.streamName(stream).shardCount(shardCount));
        streams.add(stream);
        return stream;
    }

    public static String shardId(int index) {
        return String.format("shardId-%012d", index);
    }

    @Override
    public void close() {
        for (String stream : streams) {
            kinesis.deleteStream(request -> request.streamName(stream));
        }
        streams.clear();
    }
}
