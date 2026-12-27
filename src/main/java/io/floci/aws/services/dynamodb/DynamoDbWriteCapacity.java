package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Computes the write ConsumedCapacity of a single item write the way DynamoDB bills it.
 * The table is charged one unit per 1KB of the larger image. Each secondary index is
 * charged by how the write changes what the index stores, at one unit per 1KB of the
 * stored view: one view write for an insert, an in-place update or a delete, two view
 * writes when the index key changes (delete plus insert), and nothing when the stored
 * view is unchanged or the item never touches the index.
 *
 * <p>A vector index is charged on the same delta, but reports bytes rather than units.
 */
final class DynamoDbWriteCapacity {

    /** The smallest figure VectorWriteRequestBytes reports for an entry a write changes. */
    private static final double VECTOR_WRITE_FLOOR_BYTES = 1024;

    private DynamoDbWriteCapacity() {}

    record Cost(double table, Map<String, Double> gsi, Map<String, Double> lsi,
                Map<String, Double> vectorBytes) {

        Cost(double table, Map<String, Double> gsi, Map<String, Double> lsi) {
            this(table, gsi, lsi, Map.of());
        }

        double total() {
            double sum = table;
            for (Double units : gsi.values()) sum += units;
            for (Double units : lsi.values()) sum += units;
            return sum;
        }

        /** The same cost with the table arm replaced, which a transaction charges at twice the rate. */
        Cost withTable(double units) {
            return new Cost(units, gsi, lsi, vectorBytes);
        }

        Cost plus(Cost other) {
            LinkedHashMap<String, Double> mergedGsi = new LinkedHashMap<>(gsi);
            other.gsi().forEach((name, units) -> mergedGsi.merge(name, units, Double::sum));
            LinkedHashMap<String, Double> mergedLsi = new LinkedHashMap<>(lsi);
            other.lsi().forEach((name, units) -> mergedLsi.merge(name, units, Double::sum));
            LinkedHashMap<String, Double> mergedVector = new LinkedHashMap<>(vectorBytes);
            other.vectorBytes().forEach((name, bytes) -> mergedVector.merge(name, bytes, Double::sum));
            return new Cost(table + other.table(), mergedGsi, mergedLsi, mergedVector);
        }
    }

    /** oldItem and newItem are the stored images before and after the write; either may be null. */
    static Cost forWrite(TableDefinition table, JsonNode oldItem, JsonNode newItem) {
        double tableUnits = tableWriteUnits(table, oldItem, newItem);
        LinkedHashMap<String, Double> gsiUnits = new LinkedHashMap<>();
        List<GlobalSecondaryIndex> gsis = table.getGlobalSecondaryIndexes();
        if (gsis != null) {
            for (GlobalSecondaryIndex gsi : gsis) {
                if (gsi.inAllocation()) {
                    continue;
                }
                double units = indexUnits(table, gsi.getKeySchema(), gsi.getProjectionType(),
                        gsi.getNonKeyAttributes(), oldItem, newItem);
                if (units > 0) {
                    gsiUnits.put(gsi.getIndexName(), units);
                }
            }
        }
        LinkedHashMap<String, Double> lsiUnits = new LinkedHashMap<>();
        List<LocalSecondaryIndex> lsis = table.getLocalSecondaryIndexes();
        if (lsis != null) {
            for (LocalSecondaryIndex lsi : lsis) {
                double units = indexUnits(table, lsi.getKeySchema(), lsi.getProjectionType(),
                        lsi.getNonKeyAttributes(), oldItem, newItem);
                if (units > 0) {
                    lsiUnits.put(lsi.getIndexName(), units);
                }
            }
        }
        LinkedHashMap<String, Double> vectorBytes = new LinkedHashMap<>();
        for (VectorIndex vectorIndex : table.getVectorIndexes()) {
            double bytes = vectorEntryBytes(vectorIndex,
                    vectorView(table, vectorIndex, oldItem),
                    vectorView(table, vectorIndex, newItem));
            if (bytes > 0) {
                vectorBytes.put(vectorIndex.getIndexName(), bytes);
            }
        }
        return new Cost(tableUnits, gsiUnits, lsiUnits, vectorBytes);
    }

    private static double vectorEntryBytes(VectorIndex index, JsonNode oldView, JsonNode newView) {
        if (oldView == null) {
            return newView == null ? 0 : entryBytes(index, newView);
        }
        if (newView == null) {
            return entryBytes(index, oldView);
        }
        if (oldView.equals(newView)) {
            return 0;
        }
        return Math.max(entryBytes(index, oldView), entryBytes(index, newView));
    }

    /**
     * The stored entry's size: every projected attribute at its item size, with the vector
     * itself costing four bytes per component instead of the decimal text the item carries.
     * The components are never read, only counted.
     */
    private static double entryBytes(VectorIndex index, JsonNode view) {
        String vectorAttribute = index.getVectorAttributeName();
        double bytes = DynamoDbItemSize.utf8Length(vectorAttribute)
                + DynamoDbItemSize.VECTOR_COMPONENT_BYTES * index.getDimensions();
        for (Map.Entry<String, JsonNode> field : view.properties()) {
            if (!vectorAttribute.equals(field.getKey())) {
                bytes += DynamoDbItemSize.utf8Length(field.getKey())
                        + DynamoDbItemSize.attributeValueSize(field.getValue());
            }
        }
        return Math.max(VECTOR_WRITE_FLOOR_BYTES, bytes);
    }

    /**
     * What the vector index stores for the item, or null when the item is not in the index:
     * it carries no vector attribute, or none for the search schema's HASH attribute. Both
     * leave the item out silently rather than failing the write.
     */
    private static JsonNode vectorView(TableDefinition table, VectorIndex index, JsonNode item) {
        if (item == null || !item.has(index.getVectorAttributeName())) {
            return null;
        }
        String hashAttribute = index.getHashAttributeName();
        if (hashAttribute != null && !item.has(hashAttribute)) {
            return null;
        }
        String projectionType = index.getProjectionType();
        if (projectionType == null || "ALL".equals(projectionType)) {
            return item;
        }
        LinkedHashSet<String> keep = new LinkedHashSet<>();
        keep.add(table.getPartitionKeyName());
        if (table.getSortKeyName() != null) {
            keep.add(table.getSortKeyName());
        }
        keep.add(index.getVectorAttributeName());
        keep.addAll(index.getSearchSchemaAttributeNames());
        if ("INCLUDE".equals(projectionType)) {
            keep.addAll(index.getNonKeyAttributes());
        }
        ObjectNode view = JsonNodeFactory.instance.objectNode();
        for (String name : keep) {
            if (item.has(name)) {
                view.set(name, item.get(name));
            }
        }
        return view;
    }

    /** What storing or removing the entry of one item costs in the index, 0 when the item is not in it. */
    static double entryUnits(TableDefinition table, GlobalSecondaryIndex gsi, JsonNode item) {
        return indexUnits(table, gsi.getKeySchema(), gsi.getProjectionType(), gsi.getNonKeyAttributes(), item, null);
    }

    private static double indexUnits(TableDefinition table, List<KeySchemaElement> keySchema,
                                     String projectionType, List<String> nonKeyAttributes,
                                     JsonNode oldItem, JsonNode newItem) {
        if (keySchema == null) {
            return 0;
        }
        DynamoDbAccessPath index = DynamoDbAccessPath.ofKeySchema(table, keySchema);
        boolean oldIn = oldItem != null && index.contains(oldItem);
        boolean newIn = newItem != null && index.contains(newItem);
        if (!oldIn && !newIn) {
            return 0;
        }
        Set<String> stored = storedNames(table, keySchema, projectionType, nonKeyAttributes);
        if (oldIn && newIn && !indexKeyChanged(keySchema, oldItem, newItem)) {
            return sameEntry(stored, oldItem, newItem) ? 0
                    : Math.max(entryUnits(stored, oldItem), entryUnits(stored, newItem));
        }
        return (oldIn ? entryUnits(stored, oldItem) : 0) + (newIn ? entryUnits(stored, newItem) : 0);
    }

    /**
     * The attributes the index stores, each name once, or null when it stores the whole item. Not
     * {@link DynamoDbAccessPath#projectedAttributeNames}, with which a write to five indexes took 25 to 70% longer.
     */
    private static Set<String> storedNames(TableDefinition table, List<KeySchemaElement> keySchema,
                                           String projectionType, List<String> nonKeyAttributes) {
        if (projectionType == null || "ALL".equals(projectionType)) {
            return null;
        }
        Set<String> names = new HashSet<>();
        for (KeySchemaElement element : table.getKeySchema()) {
            names.add(element.getAttributeName());
        }
        for (KeySchemaElement element : keySchema) {
            names.add(element.getAttributeName());
        }
        if ("INCLUDE".equals(projectionType) && nonKeyAttributes != null) {
            names.addAll(nonKeyAttributes);
        }
        return names;
    }

    private static boolean sameEntry(Set<String> stored, JsonNode oldItem, JsonNode newItem) {
        if (stored == null) {
            return oldItem.equals(newItem);
        }
        for (String name : stored) {
            if (!Objects.equals(oldItem.get(name), newItem.get(name))) {
                return false;
            }
        }
        return true;
    }

    private static long entryUnits(Set<String> stored, JsonNode item) {
        if (stored == null) {
            return units(DynamoDbItemSize.calculateItemSize(item));
        }
        int bytes = 0;
        for (String name : stored) {
            JsonNode value = item.get(name);
            if (value != null) {
                bytes += DynamoDbItemSize.utf8Length(name) + DynamoDbItemSize.attributeValueSize(value);
            }
        }
        return units(bytes);
    }

    private static boolean indexKeyChanged(List<KeySchemaElement> keySchema,
                                           JsonNode oldItem, JsonNode newItem) {
        for (KeySchemaElement element : keySchema) {
            String name = element.getAttributeName();
            if (!oldItem.get(name).equals(newItem.get(name))) {
                return true;
            }
        }
        return false;
    }

    /** The table's part of {@link #forWrite}, at least one unit. */
    static double tableWriteUnits(TableDefinition table, JsonNode oldItem, JsonNode newItem) {
        return Math.max(1, Math.max(tableUnits(table, oldItem), tableUnits(table, newItem)));
    }

    private static long tableUnits(TableDefinition table, JsonNode item) {
        return item == null ? 0 : units(DynamoDbItemSize.billedItemSize(table, item));
    }

    private static long units(int bytes) {
        return Math.max(1, (bytes + 1023) / 1024);
    }
}
