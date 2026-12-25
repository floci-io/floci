package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.StreamDescription;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbStreamServiceTest {

    private static final String TABLE_ARN =
            "arn:aws:dynamodb:us-east-1:000000000000:table/ViewTypeTable";
    private static final String SHARED_TABLE = "Shared";
    private static final String ACCOUNT_A = "111111111111";
    private static final String ACCOUNT_B = "222222222222";

    private DynamoDbStreamService service;
    private ObjectMapper mapper;
    private StorageBackend<String, TableDefinition> storage;

    @BeforeEach
    void setUp() {
        mapper = JacksonConfig.jsonMapper();
        storage =  new InMemoryStorage<>();
        TableDefinition table = createTestTableWithStream();
        storage.put("us-east-1::" + table.getTableName(), table);
        service = new DynamoDbStreamService(mapper, storage);
    }

    private static TableDefinition viewTypeTable() {
        return new TableDefinition("ViewTypeTable", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), "us-east-1", "000000000000");
    }

    private TableDefinition createTestTableWithStream() {
        TableDefinition tableDef = new TableDefinition("TestTable",
                        List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "000000000000");
        tableDef.setStreamEnabled(true);
        tableDef.setStreamViewType("NEW_IMAGE");
        tableDef.setStreamArn("arn:aws:dynamodb:us-west-2:000000000000:table/TestTable/stream/2026-04-08T15:24:10.801");
        return tableDef;
    }

    @Test
    void aStreamEnabledAgainInTheSameMillisecondTakesTheNextLabel() {
        Clock frozen = Clock.fixed(Instant.parse("2026-12-17T01:01:36.953Z"), ZoneOffset.UTC);
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, storage,
                DynamoDbStreamService.Settings.DEFAULTS, frozen);

        StreamDescription first = streams.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");
        streams.disableStream(TABLE_ARN);
        StreamDescription second = streams.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");

        assertEquals("2026-12-17T01:01:36.953", first.getStreamLabel());
        assertEquals("2026-12-17T01:01:36.954", second.getStreamLabel());
        assertEquals(TABLE_ARN + "/stream/2026-12-17T01:01:36.954", second.getStreamArn());
    }

    @Test
    void aStreamStartedAfterTheClockStepsBackIsStillTheNewest() {
        ManualClock clock = new ManualClock(Instant.parse("2026-12-17T01:01:36.953Z"));
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, storage,
                DynamoDbStreamService.Settings.DEFAULTS, clock);
        StreamDescription first = streams.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");
        StreamDescription second = streams.enableStream(viewTypeTable(), "NEW_IMAGE", "us-east-1");
        streams.restoreStream(TABLE_ARN, first.getStreamArn());
        clock.advance(Duration.ofSeconds(-5));

        StreamDescription third = streams.enableStream(viewTypeTable(), "OLD_IMAGE", "us-east-1");

        assertEquals(List.of(third, second, first),
                streams.listStreams("ViewTypeTable", "000000000000", "us-east-1"));
    }

    /** Each time the service reads its clock while the table's stream changes, another item is written. */
    @Test
    void aWriteDuringAStreamChangeReachesAStream() {
        AtomicReference<Runnable> whenRead = new AtomicReference<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, storage,
                DynamoDbStreamService.Settings.DEFAULTS, clockThatRuns(whenRead));
        StreamDescription first = streams.enableStream(viewTypeTable(), "NEW_AND_OLD_IMAGES", "us-east-1");
        List<String> written = new ArrayList<>();

        whenRead.set(() -> {
            written.add("write-" + written.size());
            insert(streams, written.getLast());
        });
        StreamDescription second = streams.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");
        int duringTheChange = written.size();
        streams.restoreStream(TABLE_ARN, first.getStreamArn());
        whenRead.set(null);

        assertTrue(duringTheChange > 0 && written.size() > duringTheChange, "both changes were written into");
        assertEquals(written, Stream.of(first, second).flatMap(stream -> recordedUsers(streams, stream).stream())
                .sorted().toList(), "each write is in one of the streams, once");
    }

    @Test
    void aWriteWhoseStreamIsReplacedMeanwhileReachesTheNewStream() {
        AtomicReference<Runnable> whenRead = new AtomicReference<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, storage,
                DynamoDbStreamService.Settings.DEFAULTS, clockThatRuns(whenRead));
        StreamDescription first = streams.enableStream(viewTypeTable(), "NEW_AND_OLD_IMAGES", "us-east-1");
        AtomicReference<StreamDescription> second = new AtomicReference<>();

        whenRead.set(() -> {
            if (second.get() == null) {
                second.set(streams.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1"));
            }
        });
        insert(streams, "u1");

        assertEquals(List.of(), recordedUsers(streams, first));
        assertEquals(List.of("u1"), recordedUsers(streams, second.get()));
    }

    /** CloudFormation can request this on an UpdateStack. */
    @Test
    void reEnablingALiveStreamWithAnotherViewTypeStartsANewStream() {
        StreamDescription first = service.enableStream(viewTypeTable(), "NEW_AND_OLD_IMAGES", "us-east-1");

        StreamDescription sd =
                service.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");

        assertEquals("KEYS_ONLY", sd.getStreamViewType());
        assertEquals("ENABLED", sd.getStreamStatus());
        assertNotEquals(first.getStreamArn(), sd.getStreamArn());
        assertEquals("NEW_AND_OLD_IMAGES", first.getStreamViewType());
        assertEquals("DISABLED", first.getStreamStatus());
    }

    /** The view type must reach the records themselves, not just the reported configuration. */
    @Test
    void recordsOfTheNewStreamUseTheNewViewType() throws Exception {
        TableDefinition table = new TableDefinition("ViewTypeTable",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "000000000000");
        table.setStreamEnabled(true);

        service.enableStream(viewTypeTable(), "NEW_AND_OLD_IMAGES", "us-east-1");
        StreamDescription sd =
                service.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");

        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"},\"name\":{\"S\":\"a\"}}");
        service.captureEvent("INSERT", null, item, table, "us-east-1");

        String shardId = service.describeShards(sd.getStreamArn(), null, null).shards().getFirst().shardId();
        String iterator = service.getShardIterator(
                sd.getStreamArn(), shardId, "TRIM_HORIZON", null);
        List<DynamoDbStreamRecord> records = service.getRecords(iterator, 10).records();

        assertEquals(1, records.size());
        assertEquals("KEYS_ONLY", records.get(0).getStreamViewType());
        // KEYS_ONLY carries keys only — a stale NEW_AND_OLD_IMAGES view would attach the image.
        assertNull(records.get(0).getNewImage());
    }

    @Test
    void reEnablingALiveStreamWithItsOwnViewTypeKeepsIt() {
        StreamDescription first = service.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1");

        assertSame(first, service.enableStream(viewTypeTable(), "KEYS_ONLY", "us-east-1"));
        assertEquals("ENABLED", first.getStreamStatus());
    }

    @Test
    void loadsStreamOnStartup() {
        List<StreamDescription> streams = service.listStreams(null, "000000000000", "us-west-2");
        assertEquals(1, streams.size());
        StreamDescription stream = streams.get(0);
        assertEquals("TestTable", stream.getTableName());
        assertEquals("ENABLED", stream.getStreamStatus());
    }

    @Test
    void loadsPersistedStreamsOfEveryAccountOnStartup() {
        AccountAwareStorageBackend<TableDefinition> tables = AccountAwareStorageBackend.inMemory(ACCOUNT_A);
        TableDefinition tableA = sharedNameTable(ACCOUNT_A);
        TableDefinition tableB = sharedNameTable(ACCOUNT_B);
        tableA.setStreamArn(tableA.getTableArn() + "/stream/2026-01-01T00:00:00.000");
        tableB.setStreamArn(tableB.getTableArn() + "/stream/2026-01-02T00:00:00.000");
        tables.putForAccount(ACCOUNT_A, "us-east-1::" + SHARED_TABLE, tableA);
        tables.putForAccount(ACCOUNT_B, "us-east-1::" + SHARED_TABLE, tableB);

        DynamoDbStreamService restarted = new DynamoDbStreamService(mapper, tables);

        assertEquals(List.of(tableA.getStreamArn()),
                streamArns(restarted.listStreams(null, ACCOUNT_A, "us-east-1")));
        assertEquals(List.of(tableB.getStreamArn()),
                streamArns(restarted.listStreams(null, ACCOUNT_B, "us-east-1")));
    }

    @Test
    void rejectsAnIteratorWhenItsSequenceNumberHasBeenTrimmed() throws Exception {
        TableDefinition table = createTestTableWithStream();
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");

        service.captureEvent("INSERT", null, item, table, "us-east-1");
        String iterator = service.getShardIterator(
                table.getStreamArn(), DynamoDbStreamService.SHARD_ID, "AT_SEQUENCE_NUMBER", "000000000000000000001");

        for (int i = 0; i < DynamoDbStreamService.MAX_RECORDS; i++) {
            service.captureEvent("INSERT", null, item, table, "us-east-1");
        }

        AwsException exception = assertThrows(AwsException.class,
                () -> service.getRecords(iterator, 100));

        assertEquals("TrimmedDataAccessException", exception.getErrorCode());
    }

    @Test
    void rejectsAnEmptyStreamIteratorWhenRecordsAreTrimmedBeforeFirstPoll() throws Exception {
        TableDefinition table = new TableDefinition("EmptyTable",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "000000000000");
        table.setStreamEnabled(true);
        StreamDescription stream = service.enableStream(table, "NEW_IMAGE", "us-east-1");
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");
        String iterator = service.getShardIterator(
                stream.getStreamArn(), DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);

        for (int i = 0; i <= DynamoDbStreamService.MAX_RECORDS; i++) {
            service.captureEvent("INSERT", null, item, table, "us-east-1");
        }

        AwsException exception = assertThrows(AwsException.class,
                () -> service.getRecords(iterator, 100));

        assertEquals("TrimmedDataAccessException", exception.getErrorCode());
    }

    @Test
    void rejectsAnEmptyLatestIteratorWhenRecordsAreTrimmedBeforeFirstPoll() throws Exception {
        TableDefinition table = new TableDefinition("EmptyLatestTable",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "000000000000");
        table.setStreamEnabled(true);
        StreamDescription stream = service.enableStream(table, "NEW_IMAGE", "us-east-1");
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");
        String iterator = service.getShardIterator(
                stream.getStreamArn(), DynamoDbStreamService.SHARD_ID, "LATEST", null);

        for (int i = 0; i <= DynamoDbStreamService.MAX_RECORDS; i++) {
            service.captureEvent("INSERT", null, item, table, "us-east-1");
        }

        AwsException exception = assertThrows(AwsException.class,
                () -> service.getRecords(iterator, 100));

        assertEquals("TrimmedDataAccessException", exception.getErrorCode());
    }

    @Test
    void allowsAnEmptyStreamIteratorWhenRetentionHasNotBeenExceeded() throws Exception {
        TableDefinition table = new TableDefinition("EmptyTable",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "000000000000");
        table.setStreamEnabled(true);
        StreamDescription stream = service.enableStream(table, "NEW_IMAGE", "us-east-1");
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");
        String iterator = service.getShardIterator(
                stream.getStreamArn(), DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);

        for (int i = 0; i < DynamoDbStreamService.MAX_RECORDS; i++) {
            service.captureEvent("INSERT", null, item, table, "us-east-1");
        }

        DynamoDbStreamService.GetRecordsResult result = service.getRecords(iterator, 1);

        assertEquals(1, result.records().size());
        assertEquals("000000000000000000001", result.records().get(0).getSequenceNumber());
    }

    @Test
    void aRecordIsPastRetentionOnlyOnceItIsMoreThan24HoursOld() {
        Instant now = Instant.ofEpochSecond(1_796_000_000L);
        long dayAgo = now.getEpochSecond() - Duration.ofHours(24).toSeconds();

        assertFalse(DynamoDbStreamService.pastRetention(dayAgo, now), "exactly 24 hours old, the record is kept");
        assertTrue(DynamoDbStreamService.pastRetention(dayAgo - 1, now), "24 hours and a second old, it is past");
    }

    @Test
    void appliesInclusiveAndExclusiveSequencePositions() throws Exception {
        TableDefinition table = createTestTableWithStream();
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");

        service.captureEvent("INSERT", null, item, table, "us-east-1");
        service.captureEvent("MODIFY", item, item, table, "us-east-1");

        String at = service.getShardIterator(
                table.getStreamArn(), DynamoDbStreamService.SHARD_ID,
                "AT_SEQUENCE_NUMBER", "000000000000000000001");
        String after = service.getShardIterator(
                table.getStreamArn(), DynamoDbStreamService.SHARD_ID,
                "AFTER_SEQUENCE_NUMBER", "000000000000000000001");

        List<DynamoDbStreamRecord> atRecords = service.getRecords(at, 1).records();
        List<DynamoDbStreamRecord> afterRecords = service.getRecords(after, 1).records();

        assertEquals("000000000000000000001", atRecords.get(0).getSequenceNumber());
        assertEquals("000000000000000000002", afterRecords.get(0).getSequenceNumber());
        assertEquals("MODIFY", afterRecords.get(0).getEventName());
    }

    @Test
    void resumesAtTheRetainedSequenceAfterTheHeadIsTrimmed() throws Exception {
        TableDefinition table = createTestTableWithStream();
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");

        service.captureEvent("EVENT_1", null, item, table, "us-east-1");
        service.captureEvent("EVENT_2", null, item, table, "us-east-1");
        String iterator = service.getShardIterator(
                table.getStreamArn(), DynamoDbStreamService.SHARD_ID,
                "AT_SEQUENCE_NUMBER", "000000000000000000002");

        for (int i = 3; i <= DynamoDbStreamService.MAX_RECORDS + 1; i++) {
            service.captureEvent("EVENT_" + i, null, item, table, "us-east-1");
        }

        List<DynamoDbStreamRecord> records = service.getRecords(iterator, 1).records();

        assertEquals(1, records.size());
        assertEquals("EVENT_2", records.get(0).getEventName());
    }

    @Test
    void advancesToTheNextSequenceWithoutDuplicatingRecords() throws Exception {
        TableDefinition table = createTestTableWithStream();
        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");

        service.captureEvent("EVENT_1", null, item, table, "us-east-1");
        service.captureEvent("EVENT_2", null, item, table, "us-east-1");
        String iterator = service.getShardIterator(
                table.getStreamArn(), DynamoDbStreamService.SHARD_ID,
                "TRIM_HORIZON", null);

        DynamoDbStreamService.GetRecordsResult firstPage = service.getRecords(iterator, 1);
        DynamoDbStreamService.GetRecordsResult secondPage = service.getRecords(firstPage.nextShardIterator(), 1);

        assertEquals("000000000000000000001", firstPage.records().get(0).getSequenceNumber());
        assertEquals("000000000000000000002", secondPage.records().get(0).getSequenceNumber());
    }

    @Test
    void concurrentCapturesKeepSequenceNumbersInPageOrder() throws Exception {
        TableDefinition table = createTestTableWithStream();
        CountDownLatch firstBuildingKeys = new CountDownLatch(1);
        CountDownLatch resumeFirstCapture = new CountDownLatch(1);
        ObjectNode firstItem = new ObjectNode(mapper.getNodeFactory()) {
            @Override
            public JsonNode get(String fieldName) {
                if ("userId".equals(fieldName)) {
                    firstBuildingKeys.countDown();
                    try {
                        if (!resumeFirstCapture.await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("Timed out waiting to resume the first capture");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("First capture interrupted", e);
                    }
                }
                return super.get(fieldName);
            }
        };
        firstItem.set("userId", mapper.createObjectNode().put("S", "first"));
        JsonNode secondItem = mapper.readTree("{\"userId\":{\"S\":\"second\"}}");

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> firstCapture = executor.submit(
                    () -> service.captureEvent("INSERT", null, firstItem, table, "us-east-1"));
            try {
                assertTrue(firstBuildingKeys.await(10, TimeUnit.SECONDS));
                service.captureEvent("INSERT", null, secondItem, table, "us-east-1");
            } finally {
                resumeFirstCapture.countDown();
            }
            firstCapture.get(10, TimeUnit.SECONDS);
        }

        String iterator = service.getShardIterator(
                table.getStreamArn(), DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
        List<String> sequenceNumbers = new ArrayList<>();
        for (int page = 0; page < 2; page++) {
            DynamoDbStreamService.GetRecordsResult result = service.getRecords(iterator, 1);
            sequenceNumbers.addAll(result.records().stream().map(DynamoDbStreamRecord::getSequenceNumber).toList());
            assertNotEquals(iterator, result.nextShardIterator());
            iterator = result.nextShardIterator();
        }

        assertEquals(List.of("000000000000000000001", "000000000000000000002"), sequenceNumbers);
        assertTrue(service.getRecords(iterator, 1).records().isEmpty());
    }

    private TableDefinition sharedNameTable(String accountId) {
        TableDefinition table = new TableDefinition(SHARED_TABLE,
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", accountId);
        table.setStreamEnabled(true);
        return table;
    }

    private List<String> userIdsIn(String streamArn) {
        String iterator = service.getShardIterator(streamArn, DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
        return service.getRecords(iterator, 100).records().stream()
                .map(record -> record.getKeys().path("userId").path("S").asString())
                .toList();
    }

    private List<DynamoDbStreamRecord> recordsOf(String streamArn) {
        String iterator = service.getShardIterator(streamArn, DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
        return service.getRecords(iterator, 10).records();
    }

    private static List<String> streamArns(List<StreamDescription> streams) {
        return streams.stream().map(StreamDescription::getStreamArn).toList();
    }

    @Test
    void sameNamedTablesInTwoAccountsKeepSeparateStreams() throws Exception {
        TableDefinition tableA = sharedNameTable(ACCOUNT_A);
        TableDefinition tableB = sharedNameTable(ACCOUNT_B);
        StreamDescription streamA = service.enableStream(tableA, "NEW_IMAGE", "us-east-1");
        StreamDescription streamB = service.enableStream(tableB, "NEW_IMAGE", "us-east-1");

        service.captureEvent("INSERT", null, mapper.readTree("{\"userId\":{\"S\":\"a\"}}"),
                tableA, "us-east-1");
        service.captureEvent("INSERT", null, mapper.readTree("{\"userId\":{\"S\":\"b\"}}"),
                tableB, "us-east-1");

        assertNotEquals(streamA.getStreamArn(), streamB.getStreamArn());
        assertEquals(List.of(streamA.getStreamArn()),
                streamArns(service.listStreams(SHARED_TABLE, ACCOUNT_A, "us-east-1")));
        assertEquals(List.of(streamB.getStreamArn()),
                streamArns(service.listStreams(null, ACCOUNT_B, "us-east-1")));
        assertEquals(List.of("a"), userIdsIn(streamA.getStreamArn()));
        assertEquals(List.of("b"), userIdsIn(streamB.getStreamArn()));
    }

    @Test
    void disablingOneAccountsStreamLeavesTheOtherEnabled() {
        TableDefinition tableA = sharedNameTable(ACCOUNT_A);
        TableDefinition tableB = sharedNameTable(ACCOUNT_B);
        StreamDescription streamA = service.enableStream(tableA, "NEW_IMAGE", "us-east-1");
        StreamDescription streamB = service.enableStream(tableB, "NEW_IMAGE", "us-east-1");

        service.disableStream(tableA.getTableArn());

        assertEquals("DISABLED", service.describeStream(streamA.getStreamArn()).getStreamStatus());
        assertEquals("ENABLED", service.describeStream(streamB.getStreamArn()).getStreamStatus());
    }

    @Test
    void requiresASequenceNumberForSequenceBasedIterators() {
        assertIteratorRequestRefused("One or more parameter values were invalid: SequenceNumber cannot be null",
                "AT_SEQUENCE_NUMBER", null, null);
        assertIteratorRequestRefused("One or more parameter values were invalid: SequenceNumber cannot be null",
                "AFTER_SEQUENCE_NUMBER", null, null);
    }

    @Test
    void requireIteratorRequestAnswersEachTimestampCombination() {
        String invalid = "One or more parameter values were invalid: ";
        Instant now = Instant.parse("2026-12-18T00:00:00Z");
        String sequence = "000000000000000000001";
        assertIteratorRequestRefused(invalid + "Timestamp should not be passed for this iterator type",
                "AT_SEQUENCE_NUMBER", sequence, now);
        assertIteratorRequestRefused(invalid + "Timestamp should not be passed for this iterator type",
                "TRIM_HORIZON", null, now);
        assertIteratorRequestRefused(invalid + "Timestamp should not be passed for this iterator type",
                "LATEST", null, now);
        assertIteratorRequestRefused(invalid + "Valid timestamp must be provided when the iterator type is "
                + "AT_TIMESTAMP", "AT_TIMESTAMP", null, null);
        assertIteratorRequestRefused(invalid + "Valid timestamp must be provided when the iterator type is "
                + "AT_TIMESTAMP", "AT_TIMESTAMP", null, Instant.ofEpochMilli(0));
        assertIteratorRequestRefused(invalid + "SequenceNumber should not be passed for this iterator type",
                "AT_TIMESTAMP", sequence, now);
        assertIteratorRequestRefused(invalid + "SequenceNumber should not be passed for this iterator type",
                "AT_TIMESTAMP", sequence, now.plusSeconds(3600));
    }

    private void assertIteratorRequestRefused(String message, String type, String sequence, Instant timestamp) {
        AwsException refused = assertThrows(AwsException.class, () -> service.requireIteratorRequest(
                type, sequence, timestamp));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    /**
     * Two accounts with a same-named table in one region must not share a stream. Before this,
     * the stream map was keyed by region and table name only, so the second account's
     * enableStream returned the first account's stream and every record landed on it.
     */
    @Test
    void sameNamedTablesInTwoAccountsStayIsolated() throws Exception {
        TableDefinition firstAccountTable = new TableDefinition("ViewTypeTable",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "000000000000");
        firstAccountTable.setStreamEnabled(true);
        TableDefinition otherAccountTable = new TableDefinition("ViewTypeTable",
                List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")),
                "us-east-1", "111111111111");
        otherAccountTable.setStreamEnabled(true);

        StreamDescription first = service.enableStream(viewTypeTable(), "NEW_IMAGE", "us-east-1");
        StreamDescription second = service.enableStream(otherAccountTable, "NEW_IMAGE", "us-east-1");

        assertNotEquals(first.getStreamArn(), second.getStreamArn());
        assertEquals(1, service.listStreams("ViewTypeTable", "000000000000", "us-east-1").size());
        assertEquals(1, service.listStreams("ViewTypeTable", "111111111111", "us-east-1").size());

        JsonNode item = mapper.readTree("{\"userId\":{\"S\":\"u1\"}}");
        service.captureEvent("INSERT", null, item, otherAccountTable, "us-east-1");

        List<DynamoDbStreamRecord> secondRecords = recordsOf(second.getStreamArn());
        assertEquals(1, secondRecords.size());
        assertEquals("000000000000000000001", secondRecords.get(0).getSequenceNumber());

        assertEquals(0, recordsOf(first.getStreamArn()).size());

        service.captureEvent("INSERT", null, item, firstAccountTable, "us-east-1");

        List<DynamoDbStreamRecord> firstRecords = recordsOf(first.getStreamArn());
        assertEquals(1, firstRecords.size());
        // A shared/global counter would number this record 000000000000000000002.
        assertEquals("000000000000000000001", firstRecords.get(0).getSequenceNumber());
    }

    @Test
    void captureEvent_ttlRemoval_isMarkedAsATtlDeletion() throws Exception {
        TableDefinition table = sharedNameTable(ACCOUNT_A);
        StreamDescription stream = service.enableStream(table, "OLD_IMAGE", "us-east-1");

        service.captureEvent("REMOVE", mapper.readTree("{\"userId\":{\"S\":\"a\"}}"), null, table, "us-east-1", true);

        DynamoDbStreamRecord record = onlyRecordIn(stream.getStreamArn());
        assertEquals("REMOVE", record.getEventName());
        assertTrue(record.isTtlDeletion());
    }

    @Test
    void captureEvent_deleteItemRemoval_isNotATtlDeletion() throws Exception {
        TableDefinition table = sharedNameTable(ACCOUNT_A);
        StreamDescription stream = service.enableStream(table, "OLD_IMAGE", "us-east-1");

        service.captureEvent("REMOVE", mapper.readTree("{\"userId\":{\"S\":\"a\"}}"), null, table, "us-east-1");

        DynamoDbStreamRecord record = onlyRecordIn(stream.getStreamArn());
        assertEquals("REMOVE", record.getEventName());
        assertFalse(record.isTtlDeletion());
    }

    private DynamoDbStreamRecord onlyRecordIn(String streamArn) {
        String iterator = service.getShardIterator(streamArn, DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null);
        List<DynamoDbStreamRecord> records = service.getRecords(iterator, 10).records();
        assertEquals(1, records.size());
        return records.get(0);
    }


    /** A clock that runs {@code whenRead} each time it is read, but not again for the reads that causes. */
    private static Clock clockThatRuns(AtomicReference<Runnable> whenRead) {
        return new Clock() {
            @Override
            public Instant instant() {
                Runnable action = whenRead.getAndSet(null);
                if (action != null) {
                    action.run();
                    whenRead.set(action);
                }
                return Instant.parse("2026-12-26T00:00:00Z");
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
    }

    private void insert(DynamoDbStreamService streams, String userId) {
        ObjectNode item = mapper.createObjectNode();
        item.putObject("userId").put("S", userId);
        streams.captureEvent("INSERT", null, item, viewTypeTable(), "us-east-1");
    }

    private static List<String> recordedUsers(DynamoDbStreamService streams, StreamDescription stream) {
        return streams.describeShards(stream.getStreamArn(), null, null).shards().stream()
                .flatMap(shard -> streams.getRecords(streams.getShardIterator(stream.getStreamArn(), shard.shardId(),
                        "TRIM_HORIZON", null), 1000).records().stream())
                .map(record -> record.getKeys().path("userId").path("S").asString())
                .toList();
    }
}
