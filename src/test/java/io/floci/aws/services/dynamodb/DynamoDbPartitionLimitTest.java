package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The arithmetic of the limit, on a clock the test moves. */
class DynamoDbPartitionLimitTest {

    private static final String ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/Orders";
    private static final Map<String, String> TABLE_REASON =
            Map.of("reason", "TableWriteKeyRangeThroughputExceeded", "resource", ARN);
    private static final Map<String, String> INDEX_REASON =
            Map.of("reason", "IndexWriteKeyRangeThroughputExceeded", "resource", ARN + "/index/ByGroup");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    // Not TestTime: this clock starts close to the largest value and overflows during the tests, as System.nanoTime may.
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 1_500_000_000L);
    private final TableDefinition table = table();
    private final DynamoDbPartitionLimit limit = new DynamoDbPartitionLimit(100, clock::get);

    private static TableDefinition table() {
        TableDefinition table = new TableDefinition("Orders", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("g", "S")), ARN);
        table.setGlobalSecondaryIndexes(List.of(new GlobalSecondaryIndex("ByGroup",
                List.of(new KeySchemaElement("g", "HASH")), null, "ALL", List.of())));
        return table;
    }

    @Test
    void aKeyPassesUntilItsUnitsAreGoneAndAgainInItsNextSecond() {
        admit(tableKey("a", 60));
        admit(tableKey("a", 40));
        advance(999);
        assertRefused(List.of(TABLE_REASON), tableKey("a", 1));
        advance(1);
        admit(tableKey("a", 100));
        assertRefused(List.of(TABLE_REASON), tableKey("a", 1));
    }

    @Test
    void everyCheckReadsTheClockUnderTheLock() {
        AtomicReference<DynamoDbPartitionLimit> checked = new AtomicReference<>();
        AtomicInteger reads = new AtomicInteger();
        checked.set(new DynamoDbPartitionLimit(100, () -> {
            // The constructor reads it too, before anybody else can know the limit.
            if (checked.get() != null) {
                assertTrue(Thread.holdsLock(checked.get()));
                reads.incrementAndGet();
            }
            return clock.get();
        }));
        DynamoDbKeyCharge charge = tableKey("a", 1);

        checked.get().admit(List.of(charge));
        checked.get().requireUnits(charge);
        checked.get().refusal(List.of(charge));
        checked.get().admitFailedTransaction(List.of(), () -> List.of(List.of(charge)));

        assertEquals(4, reads.get());
    }

    @Test
    void theLastUnitTakesAWriteOfAnySizeAndTheFollowingSecondsPayForIt() {
        admit(tableKey("a", 99));
        admit(tableKey("a", 301));
        for (int second = 0; second < 3; second++) {
            advance(1000);
            assertRefused(List.of(TABLE_REASON), tableKey("a", 1));
        }
        advance(1000);
        admit(tableKey("a", 1));
    }

    @Test
    void unusedUnitsAreNotSavedUp() {
        admit(tableKey("a", 1));
        advance(60_000);
        admit(tableKey("a", 100));
        assertRefused(List.of(TABLE_REASON), tableKey("a", 1));
    }

    @Test
    void keysDoNotShareUnits() {
        admit(tableKey("a", 100));
        admit(tableKey("b", 100));
        assertRefused(List.of(TABLE_REASON), tableKey("a", 1));
    }

    // Catches: a key that is full again keeping the phase of its old second, so it gets twice the limit within half a
    // second, but only while no sweep has removed it.
    @Test
    void aFullKeyStartsANewSecondWhetherOrNotASweepRemovedIt() {
        for (boolean swept : List.of(true, false)) {
            limit.clear();
            admit(tableKey("a", 50));
            if (swept) {
                advance(1100);
                admit(tableKey("other", 1));
                advance(2400);
            } else {
                advance(3500);
            }
            admit(tableKey("a", 100));
            advance(500);
            assertRefused(List.of(TABLE_REASON), tableKey("a", 1));
        }
    }

    @Test
    void aHotIndexRefusesEveryWriteToItsTable() {
        admit(tableKey("a", 1), indexKey("hot", 250));
        assertRefused(List.of(INDEX_REASON), tableKey("b", 1), indexKey("cold", 1));
        assertRefused(List.of(INDEX_REASON), tableKey("c", 1));
        advance(1999);
        assertRefused(List.of(INDEX_REASON), tableKey("c", 1));
        advance(1);
        admit(tableKey("c", 1));
    }

    @Test
    void aHotIndexDoesNotReachAnotherTable() {
        admit(tableKey("a", 1), indexKey("hot", 250));
        TableDefinition other = table();
        assertDoesNotThrow(() -> limit.admit(List.of(new DynamoDbKeyCharge(other, null, json("pk", "a"), 1, true))));
    }

    @Test
    void aRefusedWriteTakesNoUnits() {
        admit(tableKey("a", 1), indexKey("hot", 100));
        for (int i = 0; i < 200; i++) {
            assertRefused(List.of(INDEX_REASON), tableKey("b", 1));
        }
        advance(1000);
        admit(tableKey("b", 100));
    }

    @Test
    void theTableReasonComesFirstAndGivesTheMessage() {
        admit(tableKey("a", 100), indexKey("hot", 100));
        DynamoDbThrottledException refused =
                assertRefused(List.of(TABLE_REASON, INDEX_REASON), tableKey("a", 1), indexKey("hot", 1));
        assertEquals("The level of configured provisioned throughput for the table was exceeded. Consider increasing "
                + "your provisioning level with the UpdateTable API.", refused.getMessage());
    }

    @Test
    void theBillingModeDecidesTheExceptionAlsoForAnIndex() {
        admit(tableKey("a", 1), indexKey("hot", 100));
        assertEquals("ProvisionedThroughputExceededException",
                assertRefused(List.of(INDEX_REASON), tableKey("b", 1)).getErrorCode());
        table.setBillingMode("PAY_PER_REQUEST");
        DynamoDbThrottledException refused = assertThrows(DynamoDbThrottledException.class,
                () -> admit(tableKey("b", 1)));
        assertEquals("ThrottlingException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(Map.of("throttlingReasons", List.of(INDEX_REASON)), refused.getExtendedData());
    }

    @Test
    void anIndexCreatedAgainStartsAnew() {
        admit(tableKey("a", 1), indexKey("hot", 1000));
        limit.forgetIndex(table, "ByGroup");
        admit(tableKey("b", 1), indexKey("hot", 1));
    }

    // Catches: a write that was running while its index was deleted, and that then blocks all writes to the table.
    @Test
    void aChargeForADeletedIndexBlocksNoWrite() {
        DynamoDbKeyCharge late = indexKey("hot", 400);
        table.setGlobalSecondaryIndexes(List.of());
        limit.forgetIndex(table, "ByGroup");
        admit(tableKey("a", 1), late);
        admit(tableKey("b", 1));
    }

    @Test
    void aDeletedTableAndAClosedAccountLeaveNothingBehind() {
        admit(tableKey("a", 400), indexKey("hot", 400));
        limit.forgetAccount("111111111111");
        assertEquals(2, limit.trackedKeys());
        limit.forgetAccount("000000000000");
        assertEquals(0, limit.trackedKeys());
        admit(tableKey("a", 400), indexKey("hot", 400));
        limit.forget(table);
        assertEquals(0, limit.trackedKeys());
        admit(tableKey("b", 1));
    }

    @Test
    void onlyKeysOfTheLastSecondAndThoseInDebtStayInMemory() {
        for (int i = 0; i < 1000; i++) {
            admit(tableKey("key" + i, 1));
        }
        admit(tableKey("indebted", 500));
        advance(1000);
        admit(tableKey("next", 1));
        assertEquals(2, limit.trackedKeys());
    }

    @Test
    void aVeryLongPauseDoesNotOverflow() {
        DynamoDbPartitionLimit large = new DynamoDbPartitionLimit(Integer.MAX_VALUE, clock::get);
        large.admit(List.of(tableKey("a", 3.0 * Integer.MAX_VALUE)));
        clock.addAndGet(Long.MAX_VALUE / 2);
        assertDoesNotThrow(() -> large.admit(List.of(tableKey("a", 1))));
    }

    @Test
    void zeroIsOff() {
        DynamoDbPartitionLimit off = DynamoDbPartitionLimit.of(0);
        assertFalse(off.isOn());
        for (int i = 0; i < 2; i++) {
            off.admit(List.of(tableKey("a", 100), indexKey("g", 100)));
        }
        assertEquals(0, off.trackedKeys());
    }

    @Test
    void askingForTheRefusalTakesNoUnits() {
        assertNull(limit.refusal(List.of(tableKey("a", 100))));
        admit(tableKey("a", 100));
        assertEquals("ProvisionedThroughputExceededException", limit.refusal(List.of(tableKey("a", 1))).getErrorCode());
    }

    // Catches: a request walking through the list of indexes while UpdateTable changes it.
    @Test
    void theIndexesOfTheTableAreNotRead() {
        admit(tableKey("a", 1), indexKey("hot", 100));
        table.setGlobalSecondaryIndexes(null);
        assertRefused(List.of(INDEX_REASON), tableKey("b", 1));
    }

    // A hot index key throttled its own reads only, measured on AWS on 2026-12-30.
    @Test
    void aHotIndexKeyRefusesOnlyItsOwnReads() {
        admit(readOf("ByGroup", "hot", 100));
        admit(readOf("ByGroup", "cold", 1));
        admit(readOf(null, "a", 1));

        DynamoDbThrottledException refused = assertThrows(DynamoDbThrottledException.class,
                () -> admit(readOf("ByGroup", "hot", 1)));
        assertEquals(Map.of("ThrottlingReasons", List.of(Map.of("reason", "IndexReadKeyRangeThroughputExceeded",
                "resource", ARN + "/index/ByGroup"))), refused.getExtendedData());
        assertTrue(refused.getMessage().startsWith(
                "The level of configured provisioned throughput for the table was exceeded."), refused.getMessage());
    }

    @Test
    void theBillingModeDecidesTheReasonInACancelledTransaction() {
        admit(tableKey("a", 100));
        DynamoDbThrottledException refused = limit.refusal(List.of(tableKey("a", 1)));
        assertEquals(new TransactionCanceledException.CancellationReason("ProvisionedThroughputExceeded", null,
                refused.getMessage()), refused.cancellationReason());
        table.setBillingMode("PAY_PER_REQUEST");
        assertEquals("ThrottlingError", limit.refusal(List.of(tableKey("a", 1))).cancellationReason().code());
    }

    private void admit(DynamoDbKeyCharge... charges) {
        limit.admit(List.of(charges));
    }

    private DynamoDbThrottledException assertRefused(List<Map<String, String>> reasons, DynamoDbKeyCharge... charges) {
        DynamoDbThrottledException refused = assertThrows(DynamoDbThrottledException.class, () -> admit(charges),
                () -> Arrays.toString(charges));
        assertEquals(Map.of("ThrottlingReasons", reasons), refused.getExtendedData());
        return refused;
    }

    private void advance(long millis) {
        clock.addAndGet(millis * 1_000_000);
    }

    private DynamoDbKeyCharge tableKey(String value, double units) {
        return new DynamoDbKeyCharge(table, null, json("pk", value), units, true);
    }

    private DynamoDbKeyCharge indexKey(String value, double units) {
        return new DynamoDbKeyCharge(table, "ByGroup", json("g", value), units, true);
    }

    private DynamoDbKeyCharge readOf(String index, String value, double units) {
        return DynamoDbKeyCharge.read(table, index, json(index == null ? "pk" : "g", value), units);
    }

    private JsonNode json(String attribute, String value) {
        return mapper.readTree("{\"" + attribute + "\":{\"S\":\"" + value + "\"}}");
    }
}
