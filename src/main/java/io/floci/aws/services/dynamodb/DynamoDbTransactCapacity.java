package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * A transaction charges the table twice the normal rate. Each index keeps the normal write
 * rate. A ConditionCheck is charged as a write of the item it checks. A same-token replay
 * reports a transactional read of each member instead, sized on the images of the first call.
 */
final class DynamoDbTransactCapacity {

    private static final int WRITE_UNIT_BYTES = 1024;
    private static final int READ_UNIT_BYTES = 4096;

    private DynamoDbTransactCapacity() {}

    static DynamoDbWriteCapacity.Cost write(TableDefinition table, JsonNode oldItem, JsonNode newItem) {
        DynamoDbWriteCapacity.Cost cost = DynamoDbWriteCapacity.forWrite(table, oldItem, newItem);
        return cost.withTable(cost.table() * 2);
    }

    static DynamoDbWriteCapacity.Cost conditionCheck(TableDefinition table, JsonNode item) {
        return tableOnly(2 * units(table, item, WRITE_UNIT_BYTES));
    }

    /** What a cancelled write costs the table. newItem is null when only the existing item is known. */
    static DynamoDbWriteCapacity.Cost cancelled(TableDefinition table, JsonNode oldItem, JsonNode newItem) {
        return tableOnly(2 * Math.max(units(table, oldItem, WRITE_UNIT_BYTES), units(table, newItem, WRITE_UNIT_BYTES)));
    }

    static DynamoDbWriteCapacity.Cost read(TableDefinition table, JsonNode oldItem, JsonNode newItem) {
        return tableOnly(2 * Math.max(units(table, oldItem, READ_UNIT_BYTES), units(table, newItem, READ_UNIT_BYTES)));
    }

    private static DynamoDbWriteCapacity.Cost tableOnly(long units) {
        return new DynamoDbWriteCapacity.Cost(units, Map.of(), Map.of());
    }

    private static long units(TableDefinition table, JsonNode item, int unitBytes) {
        if (item == null) {
            return 1;
        }
        return Math.max(1, (DynamoDbItemSize.billedItemSize(table, item) + unitBytes - 1) / unitBytes);
    }
}
