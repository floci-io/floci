package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.ConditionalCheckFailedException;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.testing.StartGate;
import io.floci.aws.testing.TestTime;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.countedUnits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Which requests the limits of a partition key refuse, and that a refused one changes nothing. The clock stands still. */
@ParameterizedClass
@ArgumentsSource(DynamoDbEveryEngine.class)
class DynamoDbPartitionLimitServiceTest {

    @Parameter
    private DynamoDbItemEngine engine;

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Orders";
    private static final String TABLE_REASON = "TableWriteKeyRangeThroughputExceeded";
    private static final String INDEX_REASON = "IndexWriteKeyRangeThroughputExceeded";
    private static final String READ_REASON = "TableReadKeyRangeThroughputExceeded";
    private static final int LIMIT = 10;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final TestTime time = TestTime.create();
    private final DynamoDbStreamService streams = mock(DynamoDbStreamService.class);
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        service = new DynamoDbService(engine, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams);
        createTable();
        service.usePartitionLimits(new DynamoDbPartitionLimit(LIMIT, time::nanoTime),
                new DynamoDbPartitionLimit(LIMIT, time::nanoTime));
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
    }

    private void createTable() {
        service.createTable(TABLE,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                new ArrayList<>(List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("g", "S"))), 5L, 5L,
                List.of(index("ByGroup", "g"), index("BySort", "sk")), REGION);
    }

    private static GlobalSecondaryIndex index(String name, String key) {
        return new GlobalSecondaryIndex(name, List.of(new KeySchemaElement(key, "HASH")), null, "KEYS_ONLY", List.of());
    }

    @Test
    void aHotTableKeyRefusesPutUpdateAndDeleteAndChangesNothing() {
        put("hot", "a", null, 1);
        exhaust("hot");
        clearInvocations(streams);

        assertRefused(TABLE_REASON, () -> put("hot", "new", null, 1));
        assertRefused(TABLE_REASON, () -> update("hot", "a", "SET n = :n", null));
        assertRefused(TABLE_REASON, () -> service.deleteItem(TABLE, key("hot", "a"), REGION));

        assertNull(service.getItem(TABLE, key("hot", "new"), REGION));
        assertNotNull(service.getItem(TABLE, key("hot", "a"), REGION));
        assertNull(service.getItem(TABLE, key("hot", "a"), REGION).get("n"));
        verify(streams, never()).captureEvent(any(), any(), any(), any(), any());

        put("cold", "a", null, 1);
        time.advance(Duration.ofSeconds(1));
        put("hot", "new", null, 1);
    }

    @Test
    void eachWriteTakesTheUnitsOfItsItem() {
        put("p", "big", null, 7);
        update("p", "big", "SET n = :n", null);
        // 14 of 10 units are gone: one second pays the debt down to 6 units.
        assertRefused(TABLE_REASON, () -> put("p", "x", null, 1));
        time.advance(Duration.ofSeconds(1));
        service.deleteItem(TABLE, key("p", "big"), REGION);
        assertRefused(TABLE_REASON, () -> put("p", "x", null, 1));
    }

    @Test
    void aDeleteOfAMissingItemTakesOneUnit() {
        for (int i = 0; i < LIMIT; i++) {
            service.deleteItem(TABLE, key("p", "missing" + i), REGION);
        }
        assertRefused(TABLE_REASON, () -> service.deleteItem(TABLE, key("p", "missing"), REGION));
    }

    @Test
    void aFailedConditionTakesUnitsAndOnAHotKeyIsThrottled() {
        put("p", "a", null, 5);
        assertThrows(ConditionalCheckFailedException.class,
                () -> update("p", "a", "SET n = :n", "attribute_not_exists(pk)"));
        assertRefused(TABLE_REASON, () -> update("p", "a", "SET n = :n", "attribute_not_exists(pk)"));
        assertRefused(TABLE_REASON, () -> service.deleteItem(TABLE, key("p", "a"), "attribute_not_exists(pk)", null,
                null, REGION, "NONE"));
        assertRefused(TABLE_REASON, () -> service.putItem(TABLE, item("p", "a", null, 1), "attribute_not_exists(pk)",
                null, null, REGION, "NONE"));
    }

    @Test
    void aHotIndexKeyRefusesEveryWriteToTheTable() {
        for (int i = 0; i < LIMIT; i++) {
            put("p" + i, "s" + i, "hot", 1);
        }
        assertRefused(INDEX_REASON, () -> put("q", "q", "hot", 1));
        assertRefused(INDEX_REASON, () -> put("q", "q", "cold", 1));
        assertRefused(INDEX_REASON, () -> put("q", "q", null, 1));
        time.advance(Duration.ofSeconds(1));
        put("q", "q", "hot", 1);
    }

    @Test
    void anUpdateThatLeavesTheIndexEntryAloneTakesNothingFromTheIndex() {
        for (int i = 0; i < LIMIT - 1; i++) {
            put("p" + i, "s" + i, "g", 1);
        }
        for (int i = 0; i < LIMIT - 1; i++) {
            update("p" + i, "s" + i, "SET n = :n", null);
        }
        put("q", "q", null, 1);
    }

    // Catches: an update that stores nothing charged as if it had stored its key, which an index on a key
    // attribute would hold.
    @Test
    void anUpdateThatStoresNothingTakesNothingFromAnIndexOnAKeyAttribute() {
        for (int i = 0; i < LIMIT + 1; i++) {
            service.updateItem(TABLE, key("p" + i, "same"), null, "REMOVE n", null, null, "NONE", REGION);
        }
        put("q", "same", null, 1);
    }

    @Test
    void aBulkPutIsNotLimited() {
        exhaust("hot");
        service.bulkPutItem(TABLE, item("hot", "bulk", null, 1), null, null, null, REGION, "NONE");
        assertNotNull(stored("hot", "bulk"));
    }

    @Test
    void aBatchWritesWhatItCanAndReturnsTheRestAsItWasSent() {
        put("old", "a", null, 1);
        exhaust("hot");
        clearInvocations(streams);
        JsonNode refusedPut = mapper.readTree("""
                {"PutRequest":{"Item":{"sk":{"S":"new"},"m":{"M":{"b":{"S":"1"},"a":{"S":"2"}}},"pk":{"S":"hot"}}}}""");
        JsonNode refusedDelete = mapper.readTree("{\"DeleteRequest\":{\"Key\":" + key("hot", "exhausting") + "}}");
        JsonNode delete = mapper.readTree("{\"DeleteRequest\":{\"Key\":" + key("old", "a") + "}}");
        JsonNode put = mapper.readTree("{\"PutRequest\":{\"Item\":" + item("cold", "a", null, 1) + "}}");

        DynamoDbService.BatchWriteResult result = service.batchWriteItem(
                Map.of(TABLE, List.of(refusedPut, delete, refusedDelete, put)), REGION);

        assertEquals(Map.of(TABLE, List.of(refusedPut, refusedDelete)), result.unprocessedItems());
        assertEquals(List.of("b", "a"), List.copyOf(result.unprocessedItems().get(TABLE).getFirst()
                .at("/PutRequest/Item/m/M").propertyNames()));
        assertEquals(List.of(new DynamoDbService.BatchWrite(TABLE, delete, item("old", "a", null, 1)),
                new DynamoDbService.BatchWrite(TABLE, put, null)), result.written());
        assertNull(stored("hot", "new"));
        assertNotNull(stored("hot", "exhausting"));
        assertNull(stored("old", "a"));
        verify(streams, times(2)).captureEvent(any(), any(), any(), any(), any());
    }

    @Test
    void aBatchThatWritesNothingFails() {
        exhaust("hot");
        assertRefused(TABLE_REASON, () -> service.batchWriteItem(Map.of(TABLE, List.of(
                mapper.readTree("{\"PutRequest\":{\"Item\":" + item("hot", "a", null, 1) + "}}"),
                mapper.readTree("{\"PutRequest\":{\"Item\":" + item("hot", "b", null, 1) + "}}"))), REGION));
    }

    // Catches: only the reason of one table. AWS named both on 2026-12-30, and answered for the on-demand one.
    @ParameterizedTest
    @ValueSource(strings = {"BatchWriteItem", "BatchGetItem"})
    void aBatchThatIsRefusedCompletelyNamesEveryHotTable(String action) throws Exception {
        service.createTable("Archive", List.of(new KeySchemaElement("pk", "HASH")),
                new ArrayList<>(List.of(new AttributeDefinition("pk", "S"))), null, null, List.of(), REGION);
        service.describeTable("Archive", REGION).setBillingMode("PAY_PER_REQUEST");
        exhaust("hot");
        exhaustReads("hot");
        String key = "{\"pk\":{\"S\":\"hot\"}}";
        service.putItem("Archive", mapper.readTree("{\"pk\":{\"S\":\"hot\"},\"big\":{\"S\":\"" + "x".repeat(40_000) + "\"}}"),
                REGION);
        call("GetItem", "{\"TableName\":\"Archive\",\"ConsistentRead\":true,\"Key\":" + key + "}");
        boolean write = action.equals("BatchWriteItem");
        String request = write
                ? "{\"RequestItems\":{\"Orders\":[{\"DeleteRequest\":{\"Key\":" + key("hot", "a")
                        + "}}],\"Archive\":[{\"DeleteRequest\":{\"Key\":" + key + "}}]}}"
                : "{\"RequestItems\":{\"Orders\":{\"Keys\":[" + key("hot", "a") + "]},\"Archive\":{\"Keys\":[" + key
                        + "]}}}";

        AwsException refused = assertThrows(DynamoDbThrottledException.class, () -> call(action, request));

        assertEquals("ThrottlingException", refused.getErrorCode());
        List<?> reasons = (List<?>) refused.getExtendedData().get("throttlingReasons");
        assertEquals(List.of("Archive", "Orders"), reasons.stream()
                .map(one -> ((Map<?, ?>) one).get("resource").toString().replaceFirst(".*/", "")).toList());
    }

    // Catches: a refused member of a batch counted in the capacity or missing in the response.
    @Test
    void theAnswerToABatchCountsOnlyWhatItWrote() throws Exception {
        exhaust("hot");
        JsonNode answer = call("BatchWriteItem", """
                {"RequestItems":{"Orders":[{"PutRequest":{"Item":{"pk":{"S":"hot"},"sk":{"S":"a"}}}},
                {"PutRequest":{"Item":{"pk":{"S":"cold"},"sk":{"S":"a"},"g":{"S":"g"}}}}]},"ReturnConsumedCapacity":"INDEXES"}""");
        assertEquals(1, answer.at("/UnprocessedItems/Orders").size());
        assertEquals("hot", answer.at("/UnprocessedItems/Orders/0/PutRequest/Item/pk/S").asString());
        assertEquals(1, answer.at("/ConsumedCapacity/0/Table/CapacityUnits").asDouble());
        assertEquals(1, answer.at("/ConsumedCapacity/0/GlobalSecondaryIndexes/ByGroup/CapacityUnits").asDouble());
    }

    @Test
    void aTransactionTakesTwiceTheUnitsFromTheKeyOfEachMember() {
        // 2 x 4 of 10 units on p, and 2 on q.
        service.transactWriteItems(List.of(txPut("p", "a", 4), txPut("q", "a", 1)), REGION);
        put("p", "b", null, 1);
        put("p", "c", null, 1);
        assertRefused(TABLE_REASON, () -> put("p", "d", null, 1));
        put("q", "b", null, 8);
        assertRefused(TABLE_REASON, () -> put("q", "c", null, 1));
    }

    // Catches: one list of charges for both. A large item loads only its own partition, but Contributor Insights shows
    // each member with the same share, as measured on AWS on 2026-12-27.
    @Test
    void aTransactionLimitsEachMemberByItsOwnUnitsButCountsAnEvenShare() throws Exception {
        call("UpdateContributorInsights", "{\"TableName\":\"Orders\",\"ContributorInsightsAction\":\"ENABLE\"}");
        call("TransactWriteItems", "{\"TransactItems\":[" + txPut("large", "a", 4) + "," + txPut("small", "a", 1) + "]}");

        // 8 + 2 write units, so 5 for each member, and a write unit counts three times.
        assertEquals(Map.of(List.of("large"), 15.0, List.of("small"), 15.0),
                countedUnits(service, service.describeTable(TABLE, REGION).getTableArn()));
        put("large", "b", null, 1);
        put("large", "c", null, 1);
        assertRefused(TABLE_REASON, () -> put("large", "d", null, 1));
        put("small", "b", null, 7);
        put("small", "c", null, 1);
        assertRefused(TABLE_REASON, () -> put("small", "d", null, 1));
    }

    @Test
    void aTransactionWithOneHotKeyChangesNothingAndTakesNothing() {
        exhaust("hot");
        clearInvocations(streams);
        for (int i = 0; i < LIMIT; i++) {
            assertRefused(TABLE_REASON, () -> service.transactWriteItems(
                    List.of(txPut("cold", "a", 1), txPut("hot", "a", 1)), REGION));
        }
        assertNull(stored("cold", "a"));
        assertNull(stored("hot", "a"));
        verify(streams, never()).captureEvent(any(), any(), any(), any(), any());
        put("cold", "b", null, LIMIT);
    }

    @Test
    void aConditionCheckOnAHotKeyRefusesTheTransaction() {
        exhaust("hot");
        assertRefused(TABLE_REASON, () -> service.transactWriteItems(List.of(txPut("cold", "a", 1),
                mapper.readTree("{\"ConditionCheck\":{\"TableName\":\"Orders\",\"Key\":" + key("hot", "exhausting")
                        + ",\"ConditionExpression\":\"attribute_exists(pk)\"}}")), REGION));
        assertNull(stored("cold", "a"));
    }

    @Test
    void aTransactionReportsAHotTableKeyAndAHotIndexTogether() {
        for (int i = 0; i < LIMIT - 1; i++) {
            put("p" + i, "s" + i, "hot", 1);
        }
        put("hot", "s", "hot", LIMIT);
        DynamoDbThrottledException refused = assertThrows(DynamoDbThrottledException.class,
                () -> service.transactWriteItems(List.of(txPut("cold", "a", 1), txPut("hot", "a", 1)), REGION));
        assertEquals(List.of(TABLE_REASON, INDEX_REASON), reasons(refused));
    }

    @Test
    void aTransactionWithAFailedConditionTakesUnitsAndOnAHotKeyIsThrottled() {
        put("p", "a", null, 5);
        JsonNode failing = deleteIfMissing("p");
        assertThrows(TransactionCanceledException.class, () -> service.transactWriteItems(List.of(failing), REGION));
        assertRefused(TABLE_REASON, () -> service.transactWriteItems(List.of(failing), REGION));
    }

    // Catches: the plain exception for a transaction that another member cancels, so a caller's handling of the reasons
    // never runs. AWS answered this way on 2026-12-30.
    @ParameterizedTest
    @CsvSource({"true,ConditionalCheckFailed", "false,ValidationError"})
    void aTransactionCancelledByOneMemberNamesTheThrottlingOfAnother(boolean byCondition, String code) {
        put("calm", "a", null, 1);
        exhaust("hot");
        JsonNode failing = byCondition ? deleteIfMissing("calm") : invalidUpdate("calm");

        TransactionCanceledException cancelled = assertThrows(TransactionCanceledException.class,
                () -> service.transactWriteItems(List.of(failing, txPut("hot", "b", 1), txPut("cold", "b", 1)), REGION));

        assertEquals(List.of(code, "ProvisionedThroughputExceeded", ""), codes(cancelled));
        assertTrue(cancelled.getCancellationReasons().get(1).message()
                .startsWith("The level of configured provisioned throughput for the table"));
        // It took nothing: the calm key has 9 units left, and its last one takes a write of any size.
        put("calm", "b", null, LIMIT - 2);
        put("calm", "c", null, 1);
        assertRefused(TABLE_REASON, () -> put("calm", "d", null, 1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMemberThatFailsOnTheHotKeyItselfLeavesOnlyTheThrottling(boolean byCondition) {
        put("hot", "a", null, 1);
        exhaust("hot");
        JsonNode failing = byCondition ? deleteIfMissing("hot") : invalidUpdate("hot");
        assertRefused(TABLE_REASON, () -> service.transactWriteItems(List.of(failing, txPut("cold", "b", 1)), REGION));
    }

    // Catches: a hot index, which throttles every member on its table, hidden behind the reason of one of them.
    @Test
    void aHotIndexThrottlesAMemberThatFailsToo() {
        put("calm", "a", null, 1);
        for (int i = 0; i < LIMIT; i++) {
            put("p" + i, "s" + i, "hot", 1);
        }
        assertRefused(INDEX_REASON, () -> service.transactWriteItems(
                List.of(deleteIfMissing("calm"), txPut("cold", "b", 1)), REGION));
    }

    @Test
    void anUpdateThatIsInvalidForItsItemIsThrottledOnAHotKey() {
        String expression = "SET n = sk + :n";
        put("p", "a", null, 1);
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> update("p", "a", expression, null)).getErrorCode());
        exhaust("p");
        assertRefused(TABLE_REASON, () -> update("p", "a", expression, null));
    }

    // Catches: only the reason of the first member that is throttled, here the index. AWS names both on 2026-12-30.
    @Test
    void aFailedTransactionNamesTheHotTableKeyAndTheHotIndex() {
        put("hot", "a", null, 1);
        exhaust("hot");
        for (int i = 0; i < LIMIT; i++) {
            put("p" + i, "s" + i, "hot", 1);
        }
        DynamoDbThrottledException refused = assertThrows(DynamoDbThrottledException.class,
                () -> service.transactWriteItems(List.of(txPut("cold", "b", 1), deleteIfMissing("hot")), REGION));
        assertEquals(List.of(TABLE_REASON, INDEX_REASON), reasons(refused));
    }

    // Catches: a hot key that gets its units back between the checks, so the transaction names only the condition.
    @Test
    void aKeyRefilledDuringTheChecksStillThrottlesTheTransaction() {
        AtomicLong secondsPerLook = new AtomicLong();
        AtomicLong passed = new AtomicLong();
        service.usePartitionLimits(new DynamoDbPartitionLimit(LIMIT, () -> time.nanoTime()
                + TimeUnit.SECONDS.toNanos(passed.getAndAdd(secondsPerLook.get()))), DynamoDbPartitionLimit.OFF);
        put("hot", "a", null, 1);
        exhaust("hot");
        secondsPerLook.set(1);
        assertRefused(TABLE_REASON,
                () -> service.transactWriteItems(List.of(txPut("cold", "b", 1), deleteIfMissing("hot")), REGION));
    }

    // Catches: a throttled transaction that makes requests for its other items conflict.
    @Test
    void aThrottledTransactionHoldsNoItem() {
        AtomicReference<Executable> duringTheCheck = new AtomicReference<>();
        List<Throwable> failures = new ArrayList<>();
        // The limit reads the clock while it checks the transaction, which is the moment to send another request.
        service.usePartitionLimits(new DynamoDbPartitionLimit(LIMIT, () -> {
            Executable request = duringTheCheck.getAndSet(null);
            if (request != null) {
                try {
                    request.execute();
                } catch (Throwable e) {
                    failures.add(e);
                }
            }
            return time.nanoTime();
        }), DynamoDbPartitionLimit.OFF);
        service.useTransactionConflicts(new DynamoDbTransactionConflicts(true, Duration.ofMillis(10), time::nanoTime,
                (deadline, nanoTime) -> { }));
        exhaust("hot");
        duringTheCheck.set(() -> call("TransactGetItems", "{\"TransactItems\":[" + txGet("cold") + "]}"));

        assertRefused(TABLE_REASON,
                () -> service.transactWriteItems(List.of(txPut("cold", "a", 1), txPut("hot", "a", 1)), REGION));

        assertNull(duringTheCheck.get(), "the other request was not sent");
        assertEquals(List.of(), failures);
    }

    @Test
    void aTransactionThatConflictsNamesTheThrottlingOfAnotherMember() {
        exhaust("hot");
        AtomicReference<TransactionCanceledException> cancelled = new AtomicReference<>();
        // The first transaction runs the second one while it still holds its item.
        service.useTransactionConflicts(new DynamoDbTransactionConflicts(true, Duration.ofMillis(10), time::nanoTime,
                (deadline, nanoTime) -> cancelled.set(assertThrows(TransactionCanceledException.class,
                        () -> service.transactWriteItems(List.of(txPut("busy", "a", 1), txPut("hot", "a", 1)), REGION)))));

        service.transactWriteItems(List.of(txPut("busy", "a", 1)), REGION);

        assertEquals(List.of("TransactionConflict", "ProvisionedThroughputExceeded"), codes(cancelled.get()));
    }

    // Catches: a replay, which AWS bills as reads, passing on a key without read units.
    @Test
    void aReplayOfATransactionTakesReadUnits() throws Exception {
        String request = "{\"ClientRequestToken\":\"token\",\"TransactItems\":[" + txPut("p", "a", 1) + "]}";
        call("TransactWriteItems", request);
        for (int i = 0; i < LIMIT / 2; i++) {
            call("TransactWriteItems", request);
        }
        assertRefused(READ_REASON, () -> call("TransactWriteItems", request));
    }

    @Test
    void aRefusedTransactionRunsWhenItIsSentAgainWithItsToken() throws Exception {
        exhaust("hot");
        String request = "{\"ClientRequestToken\":\"token\",\"TransactItems\":[" + txPut("hot", "a", 1) + "]}";
        assertRefused(TABLE_REASON, () -> call("TransactWriteItems", request));
        time.advance(Duration.ofSeconds(1));
        call("TransactWriteItems", request);
        assertNotNull(stored("hot", "a"));
    }

    @Test
    void executeTransactionIsLimitedForWritesAndReads() throws Exception {
        exhaust("hot");
        assertRefused(TABLE_REASON, () -> call("ExecuteTransaction", """
                {"TransactStatements":[{"Statement":"INSERT INTO \\"Orders\\" VALUE {'pk':'hot','sk':'q'}"}]}"""));
        exhaustReads("hot");
        assertRefused(READ_REASON, () -> call("ExecuteTransaction", """
                {"TransactStatements":[{"Statement":"SELECT * FROM \\"Orders\\" WHERE pk='hot' AND sk='a'"}]}"""));
    }

    // Catches: a transaction that is refused as invalid taking the units of its reads.
    @Test
    void anInvalidExecuteTransactionTakesNoUnits() throws Exception {
        String select = "{\"Statement\":\"SELECT * FROM \\\"Orders\\\" WHERE pk='p' AND sk='a'\"}";
        for (int i = 0; i < LIMIT; i++) {
            assertEquals("ValidationException", assertThrows(AwsException.class, () -> call("ExecuteTransaction",
                    "{\"TransactStatements\":[" + select + "," + select + "]}")).getErrorCode());
        }
        call("GetItem", getItem("p", "a", true));
    }

    // Catches: the first reads of a statement using up the units of its last one, so that it fails on an idle key too
    // and no retry helps.
    @Test
    void aStatementThatReadsSeveralItemsOfAKeyIsCheckedOnce() throws Exception {
        for (String sk : List.of("a", "b", "c")) {
            put("p", sk, null, 5 * LIMIT);
            time.advance(Duration.ofSeconds(5));
        }
        String statement = "{\"ConsistentRead\":true,"
                + "\"Statement\":\"SELECT * FROM \\\"Orders\\\" WHERE pk='p' AND sk IN ['a','b','c']\"}";
        assertEquals(3, call("ExecuteStatement", statement).path("Items").size());
        // It took 3 x 13 units, which the third second pays.
        time.advance(Duration.ofSeconds(2));
        assertRefused(READ_REASON, () -> call("ExecuteStatement", statement));
        time.advance(Duration.ofSeconds(1));
        assertEquals(3, call("ExecuteStatement", statement).path("Items").size());
    }

    @Test
    void aBatchOfStatementsReportsTheHotKeyOfOneRead() throws Exception {
        put("cold", "a", null, 1);
        exhaustReads("hot");
        JsonNode answer = call("BatchExecuteStatement", """
                {"Statements":[{"Statement":"SELECT * FROM \\"Orders\\" WHERE pk='hot' AND sk='a'"},
                {"Statement":"SELECT * FROM \\"Orders\\" WHERE pk='cold' AND sk='a'"}]}""");
        assertEquals("ProvisionedThroughputExceeded", answer.at("/Responses/0/Error/Code").asString());
        assertEquals("cold", answer.at("/Responses/1/Item/pk/S").asString());
    }

    @Test
    void readsAndWritesDoNotTakeFromEachOther() throws Exception {
        exhaust("hot");
        call("GetItem", getItem("hot", "exhausting", false));
        exhaustReads("cold");
        put("cold", "a", null, 1);
    }

    @Test
    void aHotKeyRefusesEachReadOfItAndNoOther() throws Exception {
        put("hot", "a", "g", 1);
        put("cold", "a", "g", 1);
        exhaustReads("hot");

        assertRefused(READ_REASON, () -> call("GetItem", getItem("hot", "a", false)));
        assertRefused(READ_REASON, () -> call("Query", query("pk", "hot", null)));
        assertRefused(READ_REASON, () -> call("TransactGetItems", "{\"TransactItems\":[" + txGet("cold") + ","
                + txGet("hot") + "]}"));
        assertRefused(READ_REASON, () -> call("BatchGetItem", batchGet("hot")));
        assertRefused(READ_REASON, () -> call("ExecuteStatement",
                "{\"Statement\":\"SELECT * FROM \\\"Orders\\\" WHERE pk='hot'\"}"));

        assertEquals(1, call("Query", query("pk", "cold", null)).path("Count").asInt());
        assertEquals(2, call("Query", query("g", "g", "ByGroup")).path("Count").asInt());
        assertEquals(2, call("TransactGetItems",
                "{\"TransactItems\":[" + txGet("cold") + "," + txGet("cold2") + "]}").path("Responses").size());
    }

    @Test
    void aReadTakesTheUnitsOfItsItem() throws Exception {
        put("p", "a", null, 9);
        // 9 KB are 3 units consistent, 1.5 eventually consistent, 6 in a transaction.
        call("GetItem", getItem("p", "a", true));
        call("GetItem", getItem("p", "a", false));
        call("TransactGetItems", "{\"TransactItems\":[" + txGet("p") + "]}");
        assertRefused(READ_REASON, () -> call("GetItem", getItem("p", "a", false)));
    }

    @Test
    void aHotIndexKeyRefusesOnlyItsOwnQueries() throws Exception {
        put("p", "a", "hot", 1);
        for (int i = 0; i < 2 * LIMIT; i++) {
            call("Query", query("g", "hot", "ByGroup"));
        }
        assertRefused("IndexReadKeyRangeThroughputExceeded", () -> call("Query", query("g", "hot", "ByGroup")));
        call("Query", query("g", "cold", "ByGroup"));
        call("GetItem", getItem("p", "a", true));
    }

    @Test
    void aBatchReadReturnsTheRefusedKeysWithTheirSettings() throws Exception {
        put("cold", "a", null, 1);
        exhaustReads("hot");

        JsonNode answer = call("BatchGetItem", """
                {"RequestItems":{"Orders":{"Keys":[{"pk":{"S":"hot"},"sk":{"S":"a"}},{"pk":{"S":"cold"},"sk":{"S":"a"}},
                {"pk":{"S":"cold"},"sk":{"S":"missing"}}],"ConsistentRead":true,"ProjectionExpression":"#p",
                "ExpressionAttributeNames":{"#p":"pk"}}},"ReturnConsumedCapacity":"TOTAL"}""");

        assertEquals(mapper.readTree("[{\"pk\":{\"S\":\"cold\"}}]"), answer.at("/Responses/Orders"));
        assertEquals(mapper.readTree("""
                {"Orders":{"Keys":[{"pk":{"S":"hot"},"sk":{"S":"a"}}],"ConsistentRead":true,"ProjectionExpression":"#p",
                "ExpressionAttributeNames":{"#p":"pk"}}}"""), answer.path("UnprocessedKeys"));
        assertEquals(2, answer.at("/ConsumedCapacity/0/CapacityUnits").asDouble());
    }

    // Catches: a table that is looked up again after the batch, so the caller gets an error for writes that are done.
    @Test
    void aBatchWriteAnswersAlsoWhenItsTableIsDeletedMeanwhile() throws Exception {
        DynamoDbService deleting = spy(service);
        doAnswer(batch -> {
            Object result = batch.callRealMethod();
            deleting.deleteTable(TABLE, REGION);
            return result;
        }).when(deleting).batchWriteItem(any(), any());
        handler = new NativeDynamoDbJsonHandler(deleting, null, null, mapper);
        JsonNode answer = call("BatchWriteItem", """
                {"ReturnItemCollectionMetrics": "SIZE", "RequestItems": {"Orders": [
                    {"PutRequest": {"Item": {"pk": {"S": "a"}, "sk": {"S": "a"}}}}]}}""");
        assertTrue(answer.path("UnprocessedItems").isEmpty());
    }

    // Catches: the units of a batch read taken from the table that has replaced the one it read.
    @Test
    void aBatchReadTakesNoUnitsFromATableCreatedMeanwhile() throws Exception {
        put("hot", "a", null, LIMIT);
        service.usePartitionLimits(DynamoDbPartitionLimit.OFF, new DynamoDbPartitionLimit(1, time::nanoTime));
        DynamoDbService replacing = spy(service);
        doAnswer(read -> {
            Object item = read.callRealMethod();
            replacing.deleteTable(TABLE, REGION);
            createTable();
            return item;
        }).doCallRealMethod().when(replacing).getItem(any(), any(), any());
        handler = new NativeDynamoDbJsonHandler(replacing, null, null, mapper);
        assertEquals(1, call("BatchGetItem", batchGet("hot")).path("Responses").path(TABLE).size());
        call("GetItem", getItem("hot", "a", true));
    }

    @Test
    void aResetAClosedAccountAndADeletedTableLeaveNoUsedUnits() throws Exception {
        DynamoDbPartitionLimit writes = new DynamoDbPartitionLimit(LIMIT, time::nanoTime);
        DynamoDbPartitionLimit reads = new DynamoDbPartitionLimit(LIMIT, time::nanoTime);
        service.usePartitionLimits(writes, reads);
        for (Runnable end : List.<Runnable>of(service::clearProcessState, () -> service.purgeAccount("000000000000"),
                () -> service.deleteTable(TABLE, REGION))) {
            put("a", "a", "g", 1);
            call("GetItem", getItem("a", "a", true));
            assertTrue(writes.trackedKeys() > 0 && reads.trackedKeys() > 0);
            end.run();
            assertEquals(0, writes.trackedKeys() + reads.trackedKeys());
        }
    }

    @Test
    void aDeletedIndexLeavesNoUsedUnits() throws Exception {
        DynamoDbPartitionLimit writes = new DynamoDbPartitionLimit(LIMIT, time::nanoTime);
        DynamoDbPartitionLimit reads = new DynamoDbPartitionLimit(LIMIT, time::nanoTime);
        service.usePartitionLimits(writes, reads);
        put("a", "a", "g", 1);
        call("Query", query("g", "g", "ByGroup"));
        assertEquals(List.of(3, 1), List.of(writes.trackedKeys(), reads.trackedKeys()));

        call("UpdateTable", """
                {"TableName":"Orders","GlobalSecondaryIndexUpdates":[{"Delete":{"IndexName":"ByGroup"}}]}""");

        assertEquals(List.of(2, 0), List.of(writes.trackedKeys(), reads.trackedKeys()));
    }

    @Test
    void aResetAndATableCreatedAgainStartAnew() {
        exhaust("hot");
        service.clearProcessState();
        put("hot", "a", null, 1);

        exhaust("hot");
        service.deleteTable(TABLE, REGION);
        createTable();
        put("hot", "a", null, 1);
    }

    @Test
    void parallelWritesCannotPassOnTheSameUnits() throws Exception {
        assertEquals(LIMIT, admittedInParallel(i -> () -> put("hot", "s" + i, null, 1)));
        time.advance(Duration.ofSeconds(1));
        assertEquals(LIMIT, admittedInParallel(i -> () -> put("p" + i, "t" + i, "hot", 1)));
    }

    private static int admittedInParallel(IntFunction<Runnable> write) throws InterruptedException {
        StartGate.Results<Boolean> admitted = StartGate.runConcurrently(50, i -> {
            try {
                write.apply(i).run();
                return true;
            } catch (DynamoDbThrottledException e) {
                return false;
            }
        });
        assertEquals(List.of(), admitted.errors());
        return Math.toIntExact(admitted.values().stream().filter(Boolean::booleanValue).count());
    }

    private JsonNode call(String action, String request) throws Exception {
        Response response = handler.handle(action, mapper.readTree(request), REGION);
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }

    private static String getItem(String pk, String sk, boolean consistent) {
        return "{\"TableName\":\"Orders\",\"ConsistentRead\":" + consistent + ",\"Key\":{\"pk\":{\"S\":\"" + pk
                + "\"},\"sk\":{\"S\":\"" + sk + "\"}}}";
    }

    private static String batchGet(String pk) {
        return "{\"RequestItems\":{\"Orders\":{\"Keys\":[{\"pk\":{\"S\":\"" + pk + "\"},\"sk\":{\"S\":\"a\"}}]}}}";
    }

    private static String query(String attribute, String value, String index) {
        return "{\"TableName\":\"Orders\"," + (index == null ? "" : "\"IndexName\":\"" + index + "\",")
                + "\"KeyConditionExpression\":\"" + attribute + " = :v\",\"ExpressionAttributeValues\":{\":v\":{\"S\":\""
                + value + "\"}}}";
    }

    private String txGet(String pk) {
        return "{\"Get\":{\"TableName\":\"Orders\",\"Key\":" + key(pk, "a") + "}}";
    }

    private JsonNode txPut(String pk, String sk, int units) {
        return mapper.readTree("{\"Put\":{\"TableName\":\"Orders\",\"Item\":" + item(pk, sk, null, units) + "}}");
    }

    /** A delete of an item with the sort key "a", with a condition that fails when the item is there. */
    private JsonNode deleteIfMissing(String pk) {
        return mapper.readTree("{\"Delete\":{\"TableName\":\"Orders\",\"Key\":" + key(pk, "a")
                + ",\"ConditionExpression\":\"attribute_not_exists(pk)\"}}");
    }

    /** An update of the item with the sort key "a" that adds a number to a text. */
    private JsonNode invalidUpdate(String pk) {
        return mapper.readTree("{\"Update\":{\"TableName\":\"Orders\",\"Key\":" + key(pk, "a")
                + ",\"UpdateExpression\":\"SET n = sk + :n\",\"ExpressionAttributeValues\":{\":n\":{\"N\":\"1\"}}}}");
    }

    private static List<String> codes(TransactionCanceledException cancelled) {
        return cancelled.getCancellationReasons().stream()
                .map(TransactionCanceledException.CancellationReason::code).toList();
    }

    private JsonNode stored(String pk, String sk) {
        return service.getItem(TABLE, key(pk, sk), REGION);
    }

    private void exhaustReads(String pk) throws Exception {
        for (int i = 0; i < LIMIT; i++) {
            call("GetItem", getItem(pk, "missing", true));
        }
    }

    private void exhaust(String pk) {
        put(pk, "exhausting", null, LIMIT);
    }

    private static void assertRefused(String reason, Executable request) {
        assertEquals(List.of(reason), reasons(assertThrows(DynamoDbThrottledException.class, request)));
    }

    private static List<?> reasons(AwsException refused) {
        List<?> reasons = (List<?>) refused.getExtendedData().get("ThrottlingReasons");
        return reasons.stream().map(one -> ((Map<?, ?>) one).get("reason")).toList();
    }

    private void put(String pk, String sk, String group, int units) {
        service.putItem(TABLE, item(pk, sk, group, units), REGION);
    }

    private void update(String pk, String sk, String expression, String condition) {
        service.updateItem(TABLE, key(pk, sk), null, expression, null, mapper.readTree("{\":n\":{\"N\":\"1\"}}"),
                "NONE", condition, REGION, "NONE");
    }

    private JsonNode key(String pk, String sk) {
        return mapper.readTree("{\"pk\":{\"S\":\"" + pk + "\"},\"sk\":{\"S\":\"" + sk + "\"}}");
    }

    /** An item that costs {@code units} on the table and at most one on each index. */
    private JsonNode item(String pk, String sk, String group, int units) {
        return mapper.readTree("{\"pk\":{\"S\":\"" + pk + "\"},\"sk\":{\"S\":\"" + sk + "\"}"
                + (group == null ? "" : ",\"g\":{\"S\":\"" + group + "\"}")
                + (units == 1 ? "" : ",\"big\":{\"S\":\"" + "x".repeat(units * 1024 - 100) + "\"}") + "}");
    }
}
