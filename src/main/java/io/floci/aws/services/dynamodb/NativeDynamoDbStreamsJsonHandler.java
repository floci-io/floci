package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.StreamDescription;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * DynamoDB Streams JSON protocol handler of the native engine, reached through the native backend.
 * Handles requests with X-Amz-Target prefix {@code DynamoDBStreams_20120810.}.
 */
@ApplicationScoped
public class NativeDynamoDbStreamsJsonHandler {

    private static final Logger LOG = Logger.getLogger(NativeDynamoDbStreamsJsonHandler.class);

    private final DynamoDbStreamService streamService;
    private final DynamoDbService dynamoDbService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public NativeDynamoDbStreamsJsonHandler(DynamoDbStreamService streamService, DynamoDbService dynamoDbService,
                                            RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.streamService = streamService;
        this.dynamoDbService = dynamoDbService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "ListStreams" -> handleListStreams(request, region);
            case "DescribeStream" -> handleDescribeStream(request, region);
            case "GetShardIterator" -> handleGetShardIterator(request, region);
            case "GetRecords" -> handleGetRecords(request, region);
            default -> {
                yield Response.status(400)
                        .entity(new AwsErrorResponse("UnknownOperationException", "Operation " + action + " is not supported."))
                        .build();
            }
        };
    }

    private Response handleListStreams(JsonNode request, String region) {
        String tableNameFilter = request.hasNonNull("TableName") ? JsonNodes.asText(request.get("TableName")) : null;
        if (tableNameFilter != null && !DynamoDbTableNames.isValidName(tableNameFilter)) {
            throw new AwsException("ValidationException",
                    DynamoDbTableNames.NAME_LENGTH_REFUSAL, 400);
        }

        List<StreamDescription> streams =
                streamService.listStreams(tableNameFilter, regionResolver.getAccountId(), region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode streamList = objectMapper.createArrayNode();
        for (StreamDescription sd : streams) {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("StreamArn", sd.getStreamArn());
            entry.put("StreamLabel", sd.getStreamLabel());
            entry.put("TableName", sd.getTableName());
            streamList.add(entry);
        }
        response.set("Streams", streamList);
        return Response.ok(response).build();
    }

    private Response handleDescribeStream(JsonNode request, String region) {
        String streamArn = JsonNodes.asText(request.path("StreamArn"));
        StreamDescription sd = streamService.describeStream(
                requireInScope(streamArn, region, () -> DynamoDbStreamService.streamNotFound(streamArn)));

        boolean tableCreating = false;
        try {
            TableDefinition table = dynamoDbService.describeTable(sd.getTableName(), region);
            tableCreating = DynamoDbService.streamEnabling(table, streamArn);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Table {0} of stream {1} not found, describing the stream as it was left",
                    sd.getTableName(), streamArn);
        }

        String exclusiveStartShardId = request.hasNonNull("ExclusiveStartShardId")
                ? JsonNodes.asText(request.get("ExclusiveStartShardId")) : null;
        Integer limit = request.hasNonNull("Limit") ? JsonNodes.asInt(request.get("Limit"), 0) : null;
        DynamoDbStreamService.ShardsPage shards = streamService.describeShards(streamArn, exclusiveStartShardId, limit);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode description = describeStreamToNode(sd, sd.getKeySchema(), shards);
        if (tableCreating) {
            description.put("StreamStatus", "ENABLING");
            description.putArray("Shards");
            description.putNull("LastEvaluatedShardId");
        }
        response.set("StreamDescription", description);
        return Response.ok(response).build();
    }

    private ObjectNode describeStreamToNode(StreamDescription sd, List<KeySchemaElement> keySchema,
                                            DynamoDbStreamService.ShardsPage page) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("StreamArn", sd.getStreamArn());
        node.put("StreamLabel", sd.getStreamLabel());
        node.put("StreamStatus", sd.getStreamStatus());
        node.put("StreamViewType", sd.getStreamViewType());
        node.put("TableName", sd.getTableName());
        node.put("CreationRequestDateTime", sd.getCreationDateTime().getEpochSecond());

        ArrayNode keySchemaArray = objectMapper.createArrayNode();
        for (KeySchemaElement ks : keySchema) {
            ObjectNode ksNode = objectMapper.createObjectNode();
            ksNode.put("AttributeName", ks.getAttributeName());
            ksNode.put("KeyType", ks.getKeyType());
            keySchemaArray.add(ksNode);
        }
        node.set("KeySchema", keySchemaArray);

        ArrayNode shards = objectMapper.createArrayNode();
        for (DynamoDbStreamService.ShardDescription description : page.shards()) {
            ObjectNode shard = objectMapper.createObjectNode();
            shard.put("ShardId", description.shardId());
            if (description.parentShardId() != null) {
                shard.put("ParentShardId", description.parentShardId());
            }
            ObjectNode seqRange = objectMapper.createObjectNode();
            seqRange.put("StartingSequenceNumber", description.startingSequenceNumber());
            if (description.endingSequenceNumber() != null) {
                seqRange.put("EndingSequenceNumber", description.endingSequenceNumber());
            }
            shard.set("SequenceNumberRange", seqRange);
            shards.add(shard);
        }
        node.set("Shards", shards);

        if (page.lastEvaluatedShardId() != null) {
            node.put("LastEvaluatedShardId", page.lastEvaluatedShardId());
        } else {
            node.putNull("LastEvaluatedShardId");
        }
        return node;
    }

    private Response handleGetShardIterator(JsonNode request, String region) {
        String streamArn = JsonNodes.asText(request.path("StreamArn"));
        String shardId = JsonNodes.asText(request.path("ShardId"), null);
        String iteratorType = JsonNodes.asText(request.path("ShardIteratorType"), null);
        String sequenceNumber = JsonNodes.asText(request.path("SequenceNumber"), null);
        Instant timestamp = request.hasNonNull("Timestamp")
                ? Instant.ofEpochMilli(Math.round(JsonNodes.doubleValue(request.get("Timestamp")) * 1000)) : null;

        DynamoDbRequestShapes.checkShardIteratorConstraints(request);
        streamService.requireIteratorRequest(iteratorType, sequenceNumber, timestamp);
        String scopedArn = requireInScope(streamArn, region, DynamoDbStreamService::streamDoesNotExist);
        String iterator = "AT_TIMESTAMP".equals(iteratorType)
                ? streamService.getShardIteratorAt(scopedArn, shardId, timestamp)
                : streamService.getShardIterator(scopedArn, shardId, iteratorType, sequenceNumber);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ShardIterator", iterator);
        return Response.ok(response).build();
    }

    private Response handleGetRecords(JsonNode request, String region) {
        String shardIterator = JsonNodes.asText(request.path("ShardIterator"));
        Integer limit = request.has("Limit") ? JsonNodes.asInt(request.get("Limit"), 0) : null;

        String streamArn = streamService.streamArnOf(shardIterator);
        requireInScope(streamArn, region,
                () -> new AwsException("ResourceNotFoundException", "Stream not found: " + streamArn, 400));
        DynamoDbStreamService.GetRecordsResult result = streamService.getRecords(shardIterator, limit);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode recordsArray = objectMapper.createArrayNode();
        for (DynamoDbStreamRecord record : result.records()) {
            recordsArray.add(recordToNode(record));
        }
        response.set("Records", recordsArray);
        // A closed shard read to its end has none, which tells the reader it is done.
        if (result.nextShardIterator() != null) {
            response.put("NextShardIterator", result.nextShardIterator());
        }

        return Response.ok(response).build();
    }

    /** A stream of another account or region is not found, as ListStreams leaves it out. */
    private String requireInScope(String streamArn, String region, Supplier<AwsException> notFound) {
        if (!streamArn.startsWith(
                regionResolver.buildArn("dynamodb", region, regionResolver.getAccountId(), "table/"))) {
            throw notFound.get();
        }
        return streamArn;
    }

    private ObjectNode recordToNode(DynamoDbStreamRecord record) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("eventID", record.getEventId());
        node.put("eventName", record.getEventName());
        node.put("eventVersion", record.getEventVersion());
        node.put("eventSource", record.getEventSource());
        node.put("awsRegion", record.getAwsRegion());
        if (record.isTtlDeletion()) {
            DynamoDbTtlIdentity.putOn(node, DynamoDbTtlIdentity.Shape.STREAMS_API);
        }

        ObjectNode dynamodb = objectMapper.createObjectNode();
        dynamodb.put("ApproximateCreationDateTime", record.getApproximateCreationDateTime());
        if (record.getKeys() != null) {
            dynamodb.set("Keys", record.getKeys());
        }
        if (record.getNewImage() != null) {
            dynamodb.set("NewImage", record.getNewImage());
        }
        if (record.getOldImage() != null) {
            dynamodb.set("OldImage", record.getOldImage());
        }
        dynamodb.put("SequenceNumber", record.getSequenceNumber());
        dynamodb.put("SizeBytes", DynamoDbItemSize.calculateItemSize(record.getKeys())
                + DynamoDbItemSize.calculateItemSize(record.getNewImage())
                + DynamoDbItemSize.calculateItemSize(record.getOldImage()));
        dynamodb.put("StreamViewType", record.getStreamViewType());
        node.set("dynamodb", dynamodb);

        return node;
    }
}
