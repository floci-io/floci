package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbStreamHistoryTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler tables;
    private NativeDynamoDbStreamsJsonHandler streams;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, TableDefinition> tableStore = new InMemoryStorage<>();
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        DynamoDbStreamService streamService = new DynamoDbStreamService(mapper, tableStore,
                DynamoDbStreamService.Settings.DEFAULTS, Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"),
                ZoneOffset.UTC));
        service = new DynamoDbService(tableStore, null, regionResolver, streamService, null);
        tables = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        streams = new NativeDynamoDbStreamsJsonHandler(streamService, service, regionResolver, mapper);
    }

    @Test
    void aDisabledStreamLeavesStreamSpecificationOutAndStaysTheLatestStream() throws Exception {
        String first = createTableWithStream("Orders", "NEW_AND_OLD_IMAGES");
        service.disableStream("Orders", REGION);

        JsonNode table = call(tables.handle("DescribeTable", request("TableName", "Orders"), REGION)).get("Table");

        assertFalse(table.has("StreamSpecification"));
        assertEquals(first, table.get("LatestStreamArn").asString());
        assertTrue(first.endsWith("/stream/" + table.get("LatestStreamLabel").asString()));
    }

    @Test
    void anEarlierStreamStaysDescribableAndReadableAfterANewOne() throws Exception {
        String first = createTableWithStream("Orders", "NEW_AND_OLD_IMAGES");
        put("Orders", "a");
        service.disableStream("Orders", REGION);
        String second = service.enableStream("Orders", "KEYS_ONLY", REGION).getStreamArn();
        put("Orders", "b");

        JsonNode described = describeStream(first);
        assertEquals("DISABLED", described.get("StreamStatus").asString());
        assertEquals("NEW_AND_OLD_IMAGES", described.get("StreamViewType").asString());
        assertEquals("pk", described.get("KeySchema").get(0).get("AttributeName").asString());
        for (JsonNode shard : described.get("Shards")) {
            assertTrue(shard.get("SequenceNumberRange").has("EndingSequenceNumber"));
        }
        assertEquals(List.of("a", "end"), read(first));
        assertEquals(List.of("b"), read(second));
        List<String> firstShards = shardIds(first);
        assertTrue(shardIds(second).stream().noneMatch(firstShards::contains));
    }

    @Test
    void aRestoredStreamContinuesWhereItStopped() throws Exception {
        String first = createTableWithStream("Orders", "NEW_AND_OLD_IMAGES");
        put("Orders", "a");
        String closedShard = shardIds(first).getFirst();
        String second = service.enableStream("Orders", "KEYS_ONLY", REGION).getStreamArn();
        put("Orders", "b");

        TableDefinition table = service.restoreStream("Orders", first, "NEW_AND_OLD_IMAGES", REGION);
        put("Orders", "c");

        assertEquals(first, table.getStreamArn());
        assertEquals("NEW_AND_OLD_IMAGES", table.getStreamViewType());
        JsonNode restored = describeStream(first);
        assertEquals("ENABLED", restored.get("StreamStatus").asString());
        assertEquals("DISABLED", describeStream(second).get("StreamStatus").asString());
        assertTrue(restored.get("Shards").valueStream()
                .anyMatch(shard -> closedShard.equals(shard.path("ParentShardId").asString())));
        assertEquals(List.of("a", "end", "c"), read(first));
        assertEquals(List.of("b", "end"), read(second));
    }

    @Test
    void aStreamStartedAfterARestoreInTheSameMillisecondLeavesTheOthersAlone() throws Exception {
        String first = createTableWithStream("Orders", "NEW_AND_OLD_IMAGES");
        String second = service.enableStream("Orders", "KEYS_ONLY", REGION).getStreamArn();
        put("Orders", "b");
        service.restoreStream("Orders", first, "NEW_AND_OLD_IMAGES", REGION);

        String third = service.enableStream("Orders", "NEW_IMAGE", REGION).getStreamArn();

        assertEquals(List.of(third, second, first), listStreams("Orders"));
        assertEquals(List.of("b", "end"), read(second));
    }

    @Test
    void restoringAStreamThatIsGoneStartsANewOne() throws Exception {
        String current = createTableWithStream("Orders", "KEYS_ONLY");
        String gone = unknownStreamOfTheTableOf(current);

        TableDefinition table = service.restoreStream("Orders", gone, "NEW_IMAGE", REGION);

        assertEquals("NEW_IMAGE", table.getStreamViewType());
        assertEquals("ENABLED", describeStream(table.getStreamArn()).get("StreamStatus").asString());
        assertEquals("DISABLED", describeStream(current).get("StreamStatus").asString());
    }

    @Test
    void listStreamsListsEveryStreamOfATableNewestFirst() throws Exception {
        String first = createTableWithStream("Orders", "KEYS_ONLY");
        service.disableStream("Orders", REGION);
        String second = service.enableStream("Orders", "KEYS_ONLY", REGION).getStreamArn();

        assertEquals(List.of(second, first), listStreams("Orders"));
    }

    @Test
    void listStreamsOrdersTheStreamsOfEveryTableByArnFromTheEnd() throws Exception {
        String zeta = createTableWithStream("Zeta", "KEYS_ONLY");
        String yota = createTableWithStream("Yota", "KEYS_ONLY");

        assertEquals(List.of(zeta, yota), listStreams(null));
    }

    @Test
    void aDeletedTablesStreamsStayReadableAndATableOfTheSameNameAddsOne() throws Exception {
        String first = createTableWithStream("Orders", "NEW_IMAGE");
        put("Orders", "a");
        service.deleteTable("Orders", REGION);

        JsonNode described = describeStream(first);
        assertEquals("DISABLED", described.get("StreamStatus").asString());
        assertEquals("Orders", described.get("TableName").asString());
        assertEquals("pk", described.get("KeySchema").get(0).get("AttributeName").asString());
        assertEquals(List.of("a", "end"), read(first));
        assertEquals(List.of(first), listStreams("Orders"));

        String again = createTableWithStream("Orders", "KEYS_ONLY");
        assertEquals(List.of(again, first), listStreams("Orders"));
    }

    @Test
    void anUnknownStreamOrAShardOfAnotherStreamIsNotFound() throws Exception {
        String first = createTableWithStream("Orders", "KEYS_ONLY");
        service.disableStream("Orders", REGION);
        String second = service.enableStream("Orders", "KEYS_ONLY", REGION).getStreamArn();
        String unknown = unknownStreamOfTheTableOf(first);

        assertNotFound("Requested resource not found: Stream: " + unknown + " not found",
                () -> streams.handle("DescribeStream", request("StreamArn", unknown), REGION));
        assertNotFound("Requested resource not found: Stream does not exist",
                () -> streams.handle("GetShardIterator", iteratorRequest(unknown, shardIds(second).getFirst()),
                        REGION));
        assertNotFound("Requested resource not found: Shard does not exist",
                () -> streams.handle("GetShardIterator", iteratorRequest(second, shardIds(first).getFirst()), REGION));
    }

    @Test
    void aBadIteratorRequestOnAnUnknownStreamAnswersTheRequestError() {
        String unknown = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Missing/stream/2026-01-01T00:00:00.000";
        ObjectNode bad = iteratorRequest(unknown, "shardId-00000000000000000000-00000000").put("Timestamp", 1.0);

        AwsException refused = assertThrows(AwsException.class, () -> streams.handle("GetShardIterator", bad, REGION));
        assertEquals("One or more parameter values were invalid: Timestamp should not be passed for this iterator "
                + "type", refused.getMessage());

        ObjectNode good = iteratorRequest(unknown, "shardId-00000000000000000000-00000000");
        assertNotFound("Requested resource not found: Stream does not exist",
                () -> streams.handle("GetShardIterator", good, REGION));
    }

    @Test
    void aSequenceNumberWithTrimHorizonIsRefusedOnlyOnceTheStreamIsFound() {
        String stream = createTableWithStream("Orders", "KEYS_ONLY");
        String shard = shardIds(stream).getFirst();
        String unknown = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Missing/stream/2026-01-01T00:00:00.000";

        assertNotFound("Requested resource not found: Stream does not exist", () -> streams.handle(
                "GetShardIterator", iteratorRequest(unknown, shard).put("SequenceNumber", "000000000000000000001"),
                REGION));
        AwsException refused = assertThrows(AwsException.class, () -> streams.handle("GetShardIterator",
                iteratorRequest(stream, shard).put("SequenceNumber", "000000000000000000001"), REGION));
        assertEquals("One or more parameter values were invalid: SequenceNumber should not be passed for this "
                + "iterator type", refused.getMessage());
    }

    @Test
    void aTimestampIsRoundedToTheMillisecondAndMayBePastTheRangeOfADouble() {
        String stream = createTableWithStream("Orders", "KEYS_ONLY");
        String shard = shardIds(stream).getFirst();

        assertTimestampRefused(stream, shard, "0.0004",
                "Valid timestamp must be provided when the iterator type is AT_TIMESTAMP");
        for (String far : List.of("1e400", "9".repeat(400))) {
            assertTimestampRefused(stream, shard, far,
                    "Timestamp parameter cannot be greater than the current timestamp");
            assertTimestampRefused(stream, shard, "-" + far,
                    "Valid timestamp must be provided when the iterator type is AT_TIMESTAMP");
        }
        JsonNode taken = call(streams.handle("GetShardIterator", atTimestamp(stream, shard, "0.0005"), REGION));
        assertTrue(taken.has("ShardIterator"));
    }

    private static String unknownStreamOfTheTableOf(String streamArn) {
        return streamArn.substring(0, streamArn.lastIndexOf('/') + 1) + "2000-01-01T00:00:00.000";
    }

    private ObjectNode atTimestamp(String streamArn, String shardId, String timestamp) {
        ObjectNode request = iteratorRequest(streamArn, shardId).put("ShardIteratorType", "AT_TIMESTAMP");
        request.set("Timestamp", mapper.readTree(timestamp));
        return request;
    }

    private void assertTimestampRefused(String streamArn, String shardId, String timestamp, String detail) {
        AwsException refused = assertThrows(AwsException.class,
                () -> streams.handle("GetShardIterator", atTimestamp(streamArn, shardId, timestamp), REGION));
        assertEquals("One or more parameter values were invalid: " + detail, refused.getMessage());
    }

    private String createTableWithStream(String name, String viewType) {
        service.createTable(name, List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        return service.enableStream(name, viewType, REGION).getStreamArn();
    }

    private void put(String table, String key) {
        ObjectNode item = mapper.createObjectNode();
        item.putObject("pk").put("S", key);
        service.putItem(table, item, REGION);
    }

    private ObjectNode request(String field, String value) {
        return mapper.createObjectNode().put(field, value);
    }

    private ObjectNode iteratorRequest(String streamArn, String shardId) {
        return request("StreamArn", streamArn).put("ShardId", shardId).put("ShardIteratorType", "TRIM_HORIZON");
    }

    private JsonNode call(Response response) {
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }

    private JsonNode describeStream(String streamArn) {
        return call(streams.handle("DescribeStream", request("StreamArn", streamArn), REGION))
                .get("StreamDescription");
    }

    private List<String> shardIds(String streamArn) {
        List<String> ids = new ArrayList<>();
        describeStream(streamArn).get("Shards").forEach(shard -> ids.add(shard.get("ShardId").asString()));
        return ids;
    }

    private List<String> listStreams(String tableName) {
        ObjectNode request = mapper.createObjectNode();
        if (tableName != null) {
            request.put("TableName", tableName);
        }
        List<String> arns = new ArrayList<>();
        call(streams.handle("ListStreams", request, REGION)).get("Streams")
                .forEach(stream -> arns.add(stream.get("StreamArn").asString()));
        return arns;
    }

    /** The partition key of every record in the stream's shards, and "end" for each shard read to its end. */
    private List<String> read(String streamArn) {
        List<String> read = new ArrayList<>();
        for (String shardId : shardIds(streamArn)) {
            String iterator = call(streams.handle("GetShardIterator", iteratorRequest(streamArn, shardId), REGION))
                    .get("ShardIterator").asString();
            for (int page = 0; iterator != null && page < 5; page++) {
                JsonNode records = call(streams.handle("GetRecords", request("ShardIterator", iterator), REGION));
                records.get("Records").forEach(record ->
                        read.add(record.get("dynamodb").get("Keys").get("pk").get("S").asString()));
                iterator = records.has("NextShardIterator") ? records.get("NextShardIterator").asString() : null;
                if (records.get("Records").isEmpty() && iterator != null) {
                    break;
                }
            }
            if (iterator == null) {
                read.add("end");
            }
        }
        return read;
    }

    private static void assertNotFound(String message, Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }
}
