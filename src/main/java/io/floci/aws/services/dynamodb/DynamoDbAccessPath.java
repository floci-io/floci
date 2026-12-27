package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public record DynamoDbAccessPath(String indexName, Kind kind, List<KeySchemaElement> keySchema,
                          String projectionType, List<String> nonKeyAttributes, Map<String, String> keyTypes) {

    public enum Kind { TABLE, GLOBAL_SECONDARY_INDEX, LOCAL_SECONDARY_INDEX }

    /** What decides which items an index holds and their order. A recreated index with the same key shares it. */
    public record IndexKey(List<String> partitionKeyNames, List<String> sortKeyNames, Map<String, String> keyTypes) {
    }

    static DynamoDbAccessPath resolve(TableDefinition table, String indexName) {
        return resolve(table, indexName,
                "The table does not have the specified index: " + indexName);
    }

    // Callers that phrase the missing-index error differently supply their own
    // wording: ExecuteStatement omits the index name, unlike Query/Scan
    // (characterised on real AWS, eu-west-1, 2026-09-02).
    static DynamoDbAccessPath resolve(TableDefinition table, String indexName, String missingIndexMessage) {
        if (indexName == null) {
            return new DynamoDbAccessPath(null, Kind.TABLE, table.getKeySchema(), "ALL", List.of(), Map.of());
        }

        GlobalSecondaryIndex gsi = table.findGsi(indexName).orElse(null);
        if (gsi != null) {
            if (gsi.inAllocation()) {
                throw new AwsException("ValidationException", missingIndexMessage, 400);
            }
            if (gsi.inBackfill()) {
                throw new AwsException("ValidationException",
                        "Cannot read from backfilling global secondary index: " + indexName, 400);
            }
            return new DynamoDbAccessPath(indexName, Kind.GLOBAL_SECONDARY_INDEX,
                    gsi.getKeySchema(), gsi.getProjectionType(), gsi.getNonKeyAttributes(),
                    keyTypes(table, gsi.getKeySchema()));
        }

        LocalSecondaryIndex lsi = table.findLsi(indexName).orElse(null);
        if (lsi != null) {
            return new DynamoDbAccessPath(indexName, Kind.LOCAL_SECONDARY_INDEX,
                    lsi.getKeySchema(), lsi.getProjectionType(), lsi.getNonKeyAttributes(),
                    keyTypes(table, lsi.getKeySchema()));
        }

        throw new AwsException("ValidationException", missingIndexMessage, 400);
    }

    /** The membership of an item in a secondary index keyed by this schema. */
    public static DynamoDbAccessPath ofKeySchema(TableDefinition table, List<KeySchemaElement> keySchema) {
        return new DynamoDbAccessPath(null, Kind.GLOBAL_SECONDARY_INDEX, keySchema, "ALL", List.of(),
                keyTypes(table, keySchema));
    }

    /** The secondary indexes of a table by what they hold, in a new map. Indexes with the same key are one entry. */
    public static Map<IndexKey, DynamoDbAccessPath> ofIndexes(TableDefinition table) {
        Map<IndexKey, DynamoDbAccessPath> accessPaths = new LinkedHashMap<>();
        Stream.concat(table.getGlobalSecondaryIndexes().stream().map(GlobalSecondaryIndex::getKeySchema),
                table.getLocalSecondaryIndexes().stream().map(LocalSecondaryIndex::getKeySchema)).forEach(keySchema -> {
            DynamoDbAccessPath accessPath = ofKeySchema(table, keySchema);
            accessPaths.put(accessPath.indexKey(), accessPath);
        });
        return accessPaths;
    }

    private static Map<String, String> keyTypes(TableDefinition table, List<KeySchemaElement> keySchema) {
        Map<String, String> types = new HashMap<>();
        for (KeySchemaElement key : keySchema) {
            String type = table.attributeType(key.getAttributeName());
            if (type != null) {
                types.put(key.getAttributeName(), type);
            }
        }
        return types;
    }

    public DynamoDbAccessPath {
        keySchema = keySchema != null ? List.copyOf(keySchema) : List.of();
        projectionType = projectionType != null ? projectionType : "ALL";
        nonKeyAttributes = nonKeyAttributes != null ? List.copyOf(nonKeyAttributes) : List.of();
        keyTypes = keyTypes != null ? Map.copyOf(keyTypes) : Map.of();
    }

    /** An item is in an index when each key attribute is there with its defined type and a non-empty value. */
    public boolean contains(JsonNode item) {
        for (KeySchemaElement key : keySchema) {
            String name = key.getAttributeName();
            if (!DynamoDbService.hasNonNullAttribute(item, name)) {
                return false;
            }
            JsonNode value = item.get(name);
            String type = keyTypes.get(name);
            if (type != null && !value.has(type)) {
                return false;
            }
            if ((value.has("S") && JsonNodes.asText(value.get("S")).isEmpty())
                    || (value.has("B") && JsonNodes.asText(value.get("B")).isEmpty())) {
                return false;
            }
        }
        return true;
    }

    String partitionKeyName() {
        return partitionKeyNames().getFirst();
    }

    public List<String> partitionKeyNames() {
        return keySchema.stream()
                .filter(key -> "HASH".equals(key.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .toList();
    }

    public List<String> sortKeyNames() {
        return keySchema.stream()
                .filter(key -> "RANGE".equals(key.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .toList();
    }

    String sortKeyName() {
        return sortKeyNames().stream().findFirst().orElse(null);
    }

    Set<String> keyAttributeNames() {
        return keySchema.stream()
                .map(KeySchemaElement::getAttributeName)
                .collect(Collectors.toUnmodifiableSet());
    }

    public IndexKey indexKey() {
        return new IndexKey(partitionKeyNames(), sortKeyNames(), keyTypes);
    }

    boolean hasMultiAttributeKey() {
        return 1 < partitionKeyNames().size() || 1 < sortKeyNames().size();
    }

    public boolean isIndex() {
        return kind != Kind.TABLE;
    }

    boolean isGlobalSecondaryIndex() {
        return kind == Kind.GLOBAL_SECONDARY_INDEX;
    }

    boolean fetchesFromTable(TableDefinition table, String select, Collection<String> requestedAttributes) {
        return kind == Kind.LOCAL_SECONDARY_INDEX && !"ALL".equals(projectionType)
                && ("ALL_ATTRIBUTES".equals(select)
                        || !projectedAttributeNames(table).containsAll(requestedAttributes));
    }

    Set<String> projectedAttributeNames(TableDefinition table) {
        Set<String> projected = table.getKeySchema().stream()
                .map(KeySchemaElement::getAttributeName)
                .collect(Collectors.toSet());
        projected.addAll(keyAttributeNames());
        if ("INCLUDE".equals(projectionType)) {
            projected.addAll(nonKeyAttributes);
        }
        return Set.copyOf(projected);
    }
}
