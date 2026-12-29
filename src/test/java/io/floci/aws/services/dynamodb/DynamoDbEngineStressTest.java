package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.core.storage.InMemoryStorage;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Writers, readers and stream readers share a table that is deleted at the end of each round. Every writer has its own
 * items, so it knows what the table must hold. {@code -Dstress.seconds=3600
 * -Djunit.jupiter.execution.timeout.mode=disabled} makes a long run of it.
 */
@ParameterizedClass
@EnumSource(DynamoDbNativeEngine.class)
class DynamoDbEngineStressTest {

    private static final Logger LOG = Logger.getLogger(DynamoDbEngineStressTest.class);
    private static final JsonMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectReader READER = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String REGION = "us-east-1";
    private static final int WRITERS = 6;
    private static final int PARTITIONS = 5;
    private static final int ITEMS_PER_WRITER = 120;

    private final InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
    private final DynamoDbStreamService streams = new DynamoDbStreamService(JSON, tables);
    private final RegionResolver regions = new RegionResolver(REGION, "000000000000");
    private final DynamoDbService service;
    private final DynamoDbJsonHandler handler;
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong itemsRead = new AtomicLong();
    private final AtomicLong recordsRead = new AtomicLong();
    /** How many times an item was changed in this round. Each change is one stream record. */
    private final AtomicLong changes = new AtomicLong();

    private volatile boolean writing;

    DynamoDbEngineStressTest(DynamoDbNativeEngine engine) {
        service = new DynamoDbService(engine, tables, new InMemoryStorage<>(), regions, streams);
        handler = new DynamoDbJsonHandler(new NativeDynamoDbBackend(
                new NativeDynamoDbJsonHandler(service, streams, null, JSON), null, null, service, streams, null, JSON),
                regions, mock(CreatedServiceLinkedRoles.class), mock(DynamoDbCallerAccess.class));
    }

    @Test
    void readersAndStreamsSeeWhatTheWritersWrote() throws Exception {
        long seconds = Long.getLong("stress.seconds", 2);
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        long roundNanos = Math.min(20, Math.max(1, seconds / 2)) * 1_000_000_000L;
        long seed = Long.getLong("stress.seed", 1);
        try (ExecutorService threads = Executors.newCachedThreadPool()) {
            for (int round = 0; round == 0 || System.nanoTime() < end; round++) {
                round(threads, seed + round, roundNanos);
            }
        } finally {
            LOG.infov("{0} writes, {1} items and {2} stream records read", writes, itemsRead, recordsRead);
        }
        assertTrue(writes.get() > 0 && itemsRead.get() > 0 && recordsRead.get() > 0);
    }

    private void round(ExecutorService threads, long seed, long nanos) throws Exception {
        call("CreateTable", """
                {"TableName":"Items","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"p","KeyType":"HASH"},{"AttributeName":"s","KeyType":"RANGE"}],
                 "AttributeDefinitions":[{"AttributeName":"p","AttributeType":"S"},{"AttributeName":"s","AttributeType":"S"},
                                         {"AttributeName":"g","AttributeType":"N"}],
                 "GlobalSecondaryIndexes":[{"IndexName":"byG","KeySchema":[{"AttributeName":"g","KeyType":"HASH"}],
                                            "Projection":{"ProjectionType":"KEYS_ONLY"}}],
                 "StreamSpecification":{"StreamEnabled":true,"StreamViewType":"NEW_AND_OLD_IMAGES"}}""");
        String stream = service.describeTable("Items", REGION).getStreamArn();
        changes.set(0);
        writing = true;
        // Counted from here: the first requests of a JVM alone can take longer than a round.
        long end = System.nanoTime() + nanos;
        List<Future<Map<String, JsonNode>>> writers = new ArrayList<>();
        for (int i = 0; i < WRITERS; i++) {
            Writer writer = new Writer(i, new Random(seed * 31 + i), end);
            writers.add(threads.submit(writer));
        }
        List<Future<?>> readers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Random random = new Random(seed * 37 + i);
            readers.add(threads.submit(() -> readItems(random)));
            readers.add(threads.submit(() -> followStream(stream)));
        }

        Map<String, JsonNode> expected = new TreeMap<>();
        try {
            for (Future<Map<String, JsonNode>> writer : writers) {
                expected.putAll(resultOf(writer));
            }
            assertEquals(expected, everyItem());
            assertEquals(expected.values().stream().filter(item -> item.has("g")).count(), itemsInTheIndex());
            call("DeleteTable", "{\"TableName\":\"Items\"}");
        } finally {
            writing = false;
        }
        for (Future<?> reader : readers) {
            resultOf(reader);
        }
        checkClosedStream(stream, expected);
    }

    private static <T> T resultOf(Future<T> task) throws Exception {
        try {
            return task.get();
        } catch (ExecutionException e) {
            throw new AssertionError("A thread of the test failed", e.getCause());
        }
    }

    private final class Writer implements Callable<Map<String, JsonNode>> {

        private final int number;
        private final Random random;
        private final long end;
        private final Map<String, JsonNode> items = new HashMap<>();
        private long version;

        private Writer(int number, Random random, long end) {
            this.number = number;
            this.random = random;
            this.end = end;
        }

        @Override
        public Map<String, JsonNode> call() throws Exception {
            while (System.nanoTime() < end) {
                switch (random.nextInt(10)) {
                    case 0, 1, 2 -> put();
                    case 3, 4 -> update();
                    case 5 -> delete();
                    case 6, 7 -> batch();
                    default -> transaction();
                }
                writes.incrementAndGet();
                String key = anyKey();
                JsonNode read = DynamoDbEngineStressTest.this.call("GetItem",
                        "{\"TableName\":\"Items\",\"ConsistentRead\":true,\"Key\":" + key + "}").get("Item");
                assertEquals(items.get(key), read);
            }
            return items;
        }

        /** Remembers what the table holds now, null for nothing, and returns what it held before. */
        private JsonNode remember(String key, JsonNode item) {
            JsonNode old = item == null ? items.remove(key) : items.put(key, item);
            if (item != null || old != null) {
                changes.incrementAndGet();
            }
            return old;
        }

        private String anyKey() {
            int item = random.nextInt(ITEMS_PER_WRITER);
            return "{\"p\":{\"S\":\"p" + item % PARTITIONS + "\"},\"s\":{\"S\":\"" + number + "#" + item + "\"}}";
        }

        private String newItem(String key) {
            // Most items are small, some fill a block of their own.
            int length = random.nextInt(50) == 0 ? 50_000 + random.nextInt(250_000) : random.nextInt(1_500);
            String text = (char) ('a' + random.nextInt(26)) + "ž".repeat(random.nextInt(3)) + "x".repeat(length);
            return key.substring(0, key.length() - 1)
                    + (random.nextInt(3) == 0 ? "" : ",\"g\":{\"N\":\"" + random.nextInt(7) + ".0\"}")
                    + ",\"check\":{\"N\":\"" + check(++version, text) + "\"},\"v\":{\"N\":\"" + version
                    + "\"},\"text\":{\"S\":\"" + text + "\"}}";
        }

        private JsonNode stored(String item) {
            return DynamoDbNumberUtils.normalizeNumbersInItem(DynamoDbMapOrder.sortedItem(JSON.readTree(item)));
        }

        private void put() throws Exception {
            String key = anyKey();
            String item = newItem(key);
            JsonNode old = DynamoDbEngineStressTest.this.call("PutItem",
                    "{\"TableName\":\"Items\",\"ReturnValues\":\"ALL_OLD\",\"Item\":" + item + "}").get("Attributes");
            assertEquals(remember(key, stored(item)), old);
        }

        private void update() throws Exception {
            String key = anyKey();
            JsonNode item = JSON.readTree(newItem(key));
            JsonNode updated = DynamoDbEngineStressTest.this.call("UpdateItem", "{\"TableName\":\"Items\",\"Key\":" + key
                    + ",\"UpdateExpression\":\"SET v = :v, #t = :t, #c = :c REMOVE g\",\"ReturnValues\":\"ALL_NEW\""
                    + ",\"ExpressionAttributeNames\":{\"#t\":\"text\",\"#c\":\"check\"}"
                    + ",\"ExpressionAttributeValues\":{\":v\":" + item.get("v") + ",\":t\":" + item.get("text")
                    + ",\":c\":" + item.get("check") + "}}").get("Attributes");
            JsonNode expected = JSON.readTree(key.substring(0, key.length() - 1) + ",\"v\":" + item.get("v")
                    + ",\"text\":" + item.get("text") + ",\"check\":" + item.get("check") + "}");
            assertEquals(expected, updated);
            remember(key, expected);
        }

        private void delete() throws Exception {
            String key = anyKey();
            JsonNode old = DynamoDbEngineStressTest.this.call("DeleteItem",
                    "{\"TableName\":\"Items\",\"ReturnValues\":\"ALL_OLD\",\"Key\":" + key + "}").get("Attributes");
            assertEquals(remember(key, null), old);
        }

        private void batch() throws Exception {
            several("BatchWriteItem", 25, "{\"RequestItems\":{\"Items\":[", "{\"PutRequest\":{\"Item\":%s}}",
                    "{\"DeleteRequest\":{\"Key\":%s}}", "]}}");
        }

        private void transaction() throws Exception {
            several("TransactWriteItems", 12, "{\"TransactItems\":[", "{\"Put\":{\"TableName\":\"Items\",\"Item\":%s}}",
                    "{\"Delete\":{\"TableName\":\"Items\",\"Key\":%s}}", "]}");
        }

        private void several(String action, int most, String start, String put, String delete, String end)
                throws Exception {
            Map<String, JsonNode> written = new HashMap<>();
            List<String> parts = new ArrayList<>();
            for (int i = random.nextInt(most); i >= 0; i--) {
                String key = anyKey();
                if (written.containsKey(key)) {
                    continue;
                }
                if (random.nextInt(4) == 0) {
                    written.put(key, null);
                    parts.add(delete.formatted(key));
                } else {
                    String item = newItem(key);
                    written.put(key, stored(item));
                    parts.add(put.formatted(item));
                }
            }
            DynamoDbEngineStressTest.this.call(action, start + String.join(",", parts) + end);
            written.forEach(this::remember);
        }
    }

    private static long check(long version, String text) {
        return version * 31 + text.hashCode();
    }

    private static void requireWhole(JsonNode item) {
        assertEquals(check(item.get("v").get("N").asLong(), item.get("text").get("S").asString()),
                item.get("check").get("N").asLong());
    }

    private Void readItems(Random random) throws Exception {
        while (writing) {
            JsonNode page;
            try {
                page = call("Query", "{\"TableName\":\"Items\",\"KeyConditionExpression\":\"p = :p\",\"Limit\":60,"
                        + "\"ScanIndexForward\":" + random.nextBoolean()
                        + ",\"ExpressionAttributeValues\":{\":p\":{\"S\":\"p" + random.nextInt(PARTITIONS) + "\"}}}");
            } catch (AwsException e) {
                // The table is deleted while the readers still run.
                assertEquals("ResourceNotFoundException", e.getErrorCode());
                return null;
            }
            for (JsonNode item : page.get("Items")) {
                requireWhole(item);
                itemsRead.incrementAndGet();
            }
        }
        return null;
    }

    private Void followStream(String stream) {
        String iterator = null;
        String last = "";
        while (writing) {
            if (iterator == null) {
                last = "";
                iterator = startOf(stream);
            }
            try {
                DynamoDbStreamService.GetRecordsResult page = streams.getRecords(iterator, 100);
                last = checkRecords(page.records(), last, new HashMap<>());
                iterator = page.nextShardIterator();
            } catch (AwsException e) {
                // The writers were faster and the records of this iterator are gone.
                assertEquals("TrimmedDataAccessException", e.getErrorCode());
                iterator = null;
            }
        }
        return null;
    }

    private String startOf(String stream) {
        String shard = streams.describeShards(stream, null, null).shards().getFirst().shardId();
        return streams.getShardIterator(stream, shard, "TRIM_HORIZON", null);
    }

    /** Checks each record on its own and against the one before, and returns the last sequence number. */
    private String checkRecords(List<DynamoDbStreamRecord> records, String before, Map<JsonNode, JsonNode> images) {
        String last = before;
        for (DynamoDbStreamRecord record : records) {
            assertTrue(last.isEmpty() || new BigInteger(last)
                    .compareTo(new BigInteger(record.getSequenceNumber())) < 0);
            last = record.getSequenceNumber();
            JsonNode oldImage = record.getOldImage();
            JsonNode newImage = record.getNewImage();
            JsonNode keys = record.getKeys();
            if (oldImage != null) {
                requireWhole(oldImage);
            }
            if (newImage != null) {
                requireWhole(newImage);
            }
            if (images.containsKey(keys)) {
                assertEquals(images.get(keys), oldImage);
            }
            images.put(keys, newImage);
            recordsRead.incrementAndGet();
        }
        return last;
    }

    private void checkClosedStream(String stream, Map<String, JsonNode> expected) {
        Map<JsonNode, JsonNode> images = new HashMap<>();
        String last = "";
        String iterator = startOf(stream);
        int count = 0;
        while (iterator != null) {
            DynamoDbStreamService.GetRecordsResult page = streams.getRecords(iterator, 100);
            last = checkRecords(page.records(), last, images);
            count += page.records().size();
            iterator = page.nextShardIterator();
        }
        assertEquals(Math.min(DynamoDbStreamService.MAX_RECORDS, changes.get()), count);
        images.forEach((keys, image) -> {
            JsonNode item = expected.get("{\"p\":" + keys.get("p") + ",\"s\":" + keys.get("s") + "}");
            if (image == null) {
                assertNull(item);
            } else {
                assertEquals(item, image);
            }
        });
    }

    private Map<String, JsonNode> everyItem() throws Exception {
        Map<String, JsonNode> items = new TreeMap<>();
        String start = "";
        while (start != null) {
            JsonNode page = call("Scan", "{\"TableName\":\"Items\"" + start + "}");
            for (JsonNode item : page.get("Items")) {
                items.put("{\"p\":" + item.get("p") + ",\"s\":" + item.get("s") + "}", item);
            }
            start = page.has("LastEvaluatedKey") ? ",\"ExclusiveStartKey\":" + page.get("LastEvaluatedKey") : null;
        }
        return items;
    }

    private long itemsInTheIndex() throws Exception {
        long count = 0;
        for (int g = 0; g < 7; g++) {
            count += call("Query", "{\"TableName\":\"Items\",\"IndexName\":\"byG\",\"KeyConditionExpression\":\"g = :g\","
                    + "\"ExpressionAttributeValues\":{\":g\":{\"N\":\"" + g + "\"}}}").get("Count").asLong();
        }
        return count;
    }

    private JsonNode call(String action, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return JSON.readTree(JSON.writeValueAsBytes(handler.handle(action, READER.readTree(bytes), REGION).getEntity()));
    }
}
