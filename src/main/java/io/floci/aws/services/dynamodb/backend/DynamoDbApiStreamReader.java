package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * A {@link DynamoDbStreamReader} that speaks the DynamoDB Streams wire API through
 * {@link DynamoDbOperations}, so it reads whichever engine is selected. It parses AWS JSON only.
 */
public final class DynamoDbApiStreamReader implements DynamoDbStreamReader {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final DynamoDbOperations operations;
    private final CheckpointLifetime checkpointLifetime;

    public DynamoDbApiStreamReader(DynamoDbOperations operations, CheckpointLifetime checkpointLifetime) {
        this.operations = operations;
        this.checkpointLifetime = checkpointLifetime;
    }

    @Override
    public ShardsPage describeStream(Stream stream, String exclusiveStartShardId, Integer limit) {
        ObjectNode body = JSON.objectNode().put("StreamArn", stream.arn());
        if (exclusiveStartShardId != null) {
            body.put("ExclusiveStartShardId", exclusiveStartShardId);
        }
        if (limit != null) {
            body.put("Limit", limit);
        }
        JsonNode description = call(stream, "DescribeStream", body).path("StreamDescription");
        List<Shard> shards = new ArrayList<>();
        for (JsonNode shard : description.path("Shards")) {
            JsonNode range = shard.path("SequenceNumberRange");
            shards.add(new Shard(text(shard, "ShardId"), text(shard, "ParentShardId"),
                    text(range, "StartingSequenceNumber"), text(range, "EndingSequenceNumber")));
        }
        return new ShardsPage(stream, List.copyOf(shards), text(description, "LastEvaluatedShardId"));
    }

    @Override
    public Cursor getShardIterator(Stream stream, String shardId, Position position, String sequenceNumber) {
        ObjectNode body = JSON.objectNode()
                .put("StreamArn", stream.arn())
                .put("ShardId", shardId)
                .put("ShardIteratorType", position.name());
        if (sequenceNumber != null) {
            body.put("SequenceNumber", sequenceNumber);
        }
        return new Cursor(stream, shardId, text(call(stream, "GetShardIterator", body), "ShardIterator"));
    }

    @Override
    public RecordsPage getRecords(Cursor cursor, int limit) {
        ObjectNode body = JSON.objectNode().put("ShardIterator", cursor.token())
                .put("Limit", Math.min(limit, MAX_RECORDS_PER_READ));
        JsonNode reply = call(cursor.stream(), "GetRecords", body);
        List<Record> records = new ArrayList<>();
        for (JsonNode awsRecord : reply.path("Records")) {
            records.add(new Record(text(awsRecord.path("dynamodb"), "SequenceNumber"), awsRecord));
        }
        String next = text(reply, "NextShardIterator");
        return new RecordsPage(List.copyOf(records),
                next == null ? null : new Cursor(cursor.stream(), cursor.shardId(), next));
    }

    @Override
    public CheckpointLifetime checkpointLifetime() {
        return checkpointLifetime;
    }

    private JsonNode call(Stream stream, String action, ObjectNode body) {
        try {
            return operations.execute(new Call(stream.scope(), Api.DYNAMODB_STREAMS, action, body)).successBody();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
