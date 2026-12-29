package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.json;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbKeyChargeTest {

    private TableDefinition table;

    /** A charge as the tests compare it: where, which partition key, how many units. */
    private record Split(String indexName, List<String> partitionKey, double units) {}

    @BeforeEach
    void setUp() {
        table = new TableDefinition();
        table.setKeySchema(List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")));
        table.setGlobalSecondaryIndexes(List.of(
                new GlobalSecondaryIndex("byG", List.of(new KeySchemaElement("g", "HASH"),
                        new KeySchemaElement("r", "RANGE")), null, "ALL", List.of()),
                new GlobalSecondaryIndex("byTwo", List.of(new KeySchemaElement("h1", "HASH"),
                        new KeySchemaElement("h2", "HASH")), null, "KEYS_ONLY", List.of())));
        table.setLocalSecondaryIndexes(List.of(new LocalSecondaryIndex("byL",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("l", "RANGE")), null, "ALL")));
    }

    private List<Split> write(String key, String oldItem, String newItem) {
        JsonNode before = oldItem == null ? null : json(oldItem);
        JsonNode after = newItem == null ? null : json(newItem);
        DynamoDbWriteCapacity.Cost cost = DynamoDbWriteCapacity.forWrite(table, before, after);
        List<DynamoDbKeyCharge> charges = DynamoDbKeyCharge.ofWrite(table, json(key), before, after, cost);
        assertEquals(cost.total(), charges.stream().mapToDouble(DynamoDbKeyCharge::units).sum());
        assertEquals(3 * cost.total(), charges.stream().mapToDouble(DynamoDbKeyCharge::throughputUnits).sum());
        return charges.stream()
                .map(charge -> new Split(charge.indexName(), charge.partitionKey(), charge.units())).toList();
    }

    private static final String KEY = "{'pk':{'S':'p'},'sk':{'S':'1'}}";

    private static String item(String attributes) {
        return "{'pk':{'S':'p'},'sk':{'S':'1'}," + attributes + "}";
    }

    @Test
    void aLocalIndexBelongsToTheTableKeyAndAGlobalOneToItsOwn() {
        assertEquals(List.of(new Split(null, List.of("p"), 2), new Split("byG", List.of("g1"), 1)),
                write(KEY, null, item("'l':{'S':'l'},'g':{'S':'g1'},'r':{'S':'r'}")));
    }

    @Test
    void anItemThatMovesToAnotherPartitionChargesBothKeysTheirOwnEntry() {
        String large = "'pad':{'S':'" + "x".repeat(1500) + "'}";
        assertEquals(List.of(new Split(null, List.of("p"), 2), new Split("byG", List.of("g1"), 2),
                        new Split("byG", List.of("g2"), 1)),
                write(KEY, item("'g':{'S':'g1'},'r':{'S':'r'}," + large), item("'g':{'S':'g2'},'r':{'S':'r'}")));
    }

    @Test
    void anItemThatMovesWithinItsPartitionChargesOneKeyForBothEntries() {
        assertEquals(List.of(new Split(null, List.of("p"), 1), new Split("byG", List.of("g1"), 2)),
                write(KEY, item("'g':{'S':'g1'},'r':{'S':'r1'}"), item("'g':{'S':'g1'},'r':{'S':'r2'}")));
    }

    @Test
    void anItemThatLeavesAnIndexChargesTheOldKeyWhateverIsMissing() {
        String before = item("'g':{'S':'g1'},'r':{'S':'r1'}");
        List<Split> expected = List.of(new Split(null, List.of("p"), 1), new Split("byG", List.of("g1"), 1));

        assertEquals(expected, write(KEY, before, null));
        assertEquals(expected, write(KEY, before, item("'g':{'S':'g1'}")));
        assertEquals(expected, write(KEY, before, item("'g':{'S':'g2'}")));
        assertEquals(expected, write(KEY, before, item("'r':{'S':'r1'}")));
    }

    @Test
    void aTransactionSplitsTheTableUnitsInWholeUnitsAndLeavesTheIndexUnitsToTheirKeys() {
        JsonNode indexed = json(item("'g':{'S':'g1'},'r':{'S':'r'}"));
        DynamoDbWriteCapacity.Cost two = new DynamoDbWriteCapacity.Cost(2, Map.of(), Map.of());
        DynamoDbWriteCapacity.Cost six = new DynamoDbWriteCapacity.Cost(6, Map.of("byG", 1.0), Map.of("byL", 1.0));

        List<DynamoDbKeyCharge> charges = DynamoDbKeyCharge.ofTransaction(table, List.of(
                new DynamoDbKeyCharge.TransactMember(json("{'pk':{'S':'a'}}"), null, null, two),
                new DynamoDbKeyCharge.TransactMember(json("{'pk':{'S':'b'}}"), null, null, two),
                new DynamoDbKeyCharge.TransactMember(json(KEY), null, indexed, six)));

        assertEquals(List.of(new Split(null, List.of("a"), 3), new Split(null, List.of("b"), 3),
                        new Split(null, List.of("p"), 3), new Split("byG", List.of("g1"), 1)),
                charges.stream().map(charge -> new Split(charge.indexName(), charge.partitionKey(), charge.units()))
                        .toList());
    }

    @Test
    void aDeleteOfAMissingItemChargesTheKeyOfTheRequest() {
        assertEquals(List.of(new Split(null, List.of("p"), 1)), write(KEY, null, null));
    }

    @Test
    void aPartitionKeyOfSeveralAttributesKeepsThemApart() {
        assertEquals(List.of(new Split(null, List.of("p"), 1), new Split("byTwo", List.of("a", "7"), 1)),
                write(KEY, null, item("'h1':{'S':'a'},'h2':{'N':'7.0'}")));
    }

    @Test
    void oneNumberIsOneKeyHoweverTheRequestSpellsIt() {
        for (String spelled : List.of("1", "1.0", "1e0", "01")) {
            assertEquals(List.of("1"), DynamoDbKeyCharge.read(table, null,
                    json("{'pk':{'N':'" + spelled + "'}}"), 0.5).partitionKey());
        }
        for (String raw : List.of("not a number", "", "1E+200", "100E2147483647")) {
            assertEquals(List.of(raw),
                    DynamoDbKeyCharge.read(table, null, json("{'pk':{'N':'" + raw + "'}}"), 0.5).partitionKey());
        }
        assertEquals(List.of("[YQ==]"), DynamoDbKeyCharge.read(table, null, json("{'pk':{'B':'YQ=='}}"), 0.5).partitionKey());
    }

    @Test
    void aReadUnitCountsOnceAndAWriteUnitThreeTimes() {
        assertEquals(0.5, DynamoDbKeyCharge.read(table, null, json(KEY), 0.5).throughputUnits());
        assertEquals(6, new DynamoDbKeyCharge(table, null, json(KEY), 2, true).throughputUnits());
    }
}
