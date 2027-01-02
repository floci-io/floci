package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The part of a request's consumed capacity that belongs to one key of a table, or of a global secondary
 * index when {@code indexName} is set. {@code keySource} is any node that holds the key: an item or the key
 * the request names. The charges of a successful request add up to the capacity it reports, except for the rest
 * that the even split of a write transaction drops. A failed condition is charged too, but reports no capacity.
 *
 * <p>A local secondary index has the partition key of its table, so its units are part of the table's charge.
 */
record DynamoDbKeyCharge(TableDefinition table, String indexName, JsonNode keySource, double units, boolean write) {

    private static final int THROUGHPUT_UNITS_PER_WRITE_UNIT = 3;

    static DynamoDbKeyCharge read(TableDefinition table, String indexName, JsonNode keySource, double units) {
        return new DynamoDbKeyCharge(table, indexName, keySource, units, false);
    }

    /** The read of a whole item by its key, which a missing or a projected item costs too. */
    static DynamoDbKeyCharge ofGet(TableDefinition table, JsonNode key, JsonNode item, boolean consistentRead) {
        return read(table, null, key, DynamoDbReadCapacity.units(
                item == null ? 0 : DynamoDbItemSize.billedItemSize(table, item), consistentRead));
    }

    /**
     * "The amount consumed is dependent on the size of the existing item (or a minimum of 1)", says the guide in
     * "Working with items and attributes", "Capacity units consumed by conditional writes". The indexes are not touched.
     */
    static DynamoDbKeyCharge ofFailedCondition(TableDefinition table, JsonNode key, JsonNode existingItem) {
        return new DynamoDbKeyCharge(table, null, key,
                DynamoDbWriteCapacity.tableWriteUnits(table, existingItem, null), true);
    }

    /**
     * Splits the cost of a write over the keys it touches. {@code key} holds the table key, which a delete of a
     * missing item has in neither image. A write that moves an item to another partition of an index is a
     * delete under the old key and an insert under the new one.
     */
    static List<DynamoDbKeyCharge> ofWrite(TableDefinition table, JsonNode key, JsonNode oldItem, JsonNode newItem,
                                           DynamoDbWriteCapacity.Cost cost) {
        List<DynamoDbKeyCharge> charges = new ArrayList<>();
        charges.add(new DynamoDbKeyCharge(table, null, key, tableKeyUnits(cost), true));
        addIndexCharges(charges, table, oldItem, newItem, cost);
        return charges;
    }

    /** What one member of a write transaction names, the item before and after it, and its cost. */
    record TransactMember(JsonNode key, JsonNode oldItem, JsonNode newItem, DynamoDbWriteCapacity.Cost cost) {}

    /**
     * Splits the table units of a write transaction evenly over its members, whatever each of them costs, in whole
     * units rounded down. An entry of a global index counts for its own key. The split and the rounding are not
     * documented, only measured on AWS on 2026-12-27.
     *
     * <p>{@code members} are those of one table. Two things are assumed: that each table is split on its own, as
     * ConsumedCapacity is per table too, and that the units of a local index are part of the sum.
     */
    static List<DynamoDbKeyCharge> ofTransaction(TableDefinition table, List<TransactMember> members) {
        double tableUnits = 0;
        for (TransactMember member : members) {
            tableUnits += tableKeyUnits(member.cost());
        }
        double share = Math.floor(tableUnits / members.size());
        List<DynamoDbKeyCharge> charges = new ArrayList<>();
        for (TransactMember member : members) {
            charges.add(new DynamoDbKeyCharge(table, null, member.key(), share, true));
            addIndexCharges(charges, table, member.oldItem(), member.newItem(), member.cost());
        }
        return charges;
    }

    private static double tableKeyUnits(DynamoDbWriteCapacity.Cost cost) {
        double tableUnits = cost.table();
        for (double units : cost.lsi().values()) {
            tableUnits += units;
        }
        return tableUnits;
    }

    private static void addIndexCharges(List<DynamoDbKeyCharge> charges, TableDefinition table, JsonNode oldItem,
                                        JsonNode newItem, DynamoDbWriteCapacity.Cost cost) {
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            Double units = cost.gsi().get(index.getIndexName());
            if (units == null) {
                continue;
            }
            if (samePartition(index, oldItem, newItem)) {
                charges.add(new DynamoDbKeyCharge(table, index.getIndexName(), newItem, units, true));
                continue;
            }
            double removed = DynamoDbWriteCapacity.entryUnits(table, index, oldItem);
            if (removed > 0) {
                charges.add(new DynamoDbKeyCharge(table, index.getIndexName(), oldItem, removed, true));
            }
            if (units > removed) {
                charges.add(new DynamoDbKeyCharge(table, index.getIndexName(), newItem, units - removed, true));
            }
        }
    }

    private static boolean samePartition(GlobalSecondaryIndex index, JsonNode oldItem, JsonNode newItem) {
        if (oldItem == null || newItem == null) {
            return false;
        }
        for (KeySchemaElement element : index.getKeySchema()) {
            if ("HASH".equals(element.getKeyType())) {
                JsonNode oldValue = oldItem.get(element.getAttributeName());
                if (oldValue == null || !oldValue.equals(newItem.get(element.getAttributeName()))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** ConsumedThroughputUnits: "(3 x consumed write capacity units) + consumed read capacity units". */
    double throughputUnits() {
        return write ? THROUGHPUT_UNITS_PER_WRITE_UNIT * units : units;
    }

    /**
     * The values of the partition key, one unless an index has a partition key of several attributes, written as
     * CloudWatch shows them: a number in its normal form, a binary value as its base64 text in brackets.
     */
    List<String> partitionKey() {
        if (indexName == null) {
            return List.of(text(table.getPartitionKeyName()));
        }
        return table.findGsi(indexName).stream()
                .flatMap(index -> index.getKeySchema().stream())
                .filter(element -> "HASH".equals(element.getKeyType()))
                .map(element -> text(element.getAttributeName()))
                .toList();
    }

    private String text(String attributeName) {
        JsonNode value = keySource.path(attributeName);
        if (value.has("N")) {
            return DynamoDbNumberUtils.normalizedOrRaw(JsonNodes.asText(value.get("N")));
        }
        if (value.has("B")) {
            return "[" + JsonNodes.asText(value.get("B")) + "]";
        }
        return JsonNodes.asText(value.path("S"), "");
    }
}
