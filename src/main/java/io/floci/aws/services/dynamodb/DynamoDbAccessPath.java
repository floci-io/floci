package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

record DynamoDbAccessPath(String indexName, Kind kind, List<KeySchemaElement> keySchema,
                          String projectionType, List<String> nonKeyAttributes) {

    enum Kind { TABLE, GLOBAL_SECONDARY_INDEX, LOCAL_SECONDARY_INDEX }

    static DynamoDbAccessPath resolve(TableDefinition table, String indexName) {
        return resolve(table, indexName,
                "The table does not have the specified index: " + indexName);
    }

    // Callers that phrase the missing-index error differently supply their own
    // wording: ExecuteStatement omits the index name, unlike Query/Scan
    // (characterised on real AWS, eu-west-1, 2026-09-02).
    static DynamoDbAccessPath resolve(TableDefinition table, String indexName, String missingIndexMessage) {
        if (indexName == null) {
            return new DynamoDbAccessPath(null, Kind.TABLE, table.getKeySchema(), "ALL", List.of());
        }

        GlobalSecondaryIndex gsi = table.findGsi(indexName).orElse(null);
        if (gsi != null) {
            return new DynamoDbAccessPath(indexName, Kind.GLOBAL_SECONDARY_INDEX,
                    gsi.getKeySchema(), gsi.getProjectionType(), gsi.getNonKeyAttributes());
        }

        LocalSecondaryIndex lsi = table.findLsi(indexName).orElse(null);
        if (lsi != null) {
            return new DynamoDbAccessPath(indexName, Kind.LOCAL_SECONDARY_INDEX,
                    lsi.getKeySchema(), lsi.getProjectionType(), lsi.getNonKeyAttributes());
        }

        throw new AwsException("ValidationException", missingIndexMessage, 400);
    }

    DynamoDbAccessPath {
        keySchema = keySchema != null ? List.copyOf(keySchema) : List.of();
        projectionType = projectionType != null ? projectionType : "ALL";
        nonKeyAttributes = nonKeyAttributes != null ? List.copyOf(nonKeyAttributes) : List.of();
    }

    String partitionKeyName() {
        return partitionKeyNames().getFirst();
    }

    List<String> partitionKeyNames() {
        return keySchema.stream()
                .filter(key -> "HASH".equals(key.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .toList();
    }

    List<String> sortKeyNames() {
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

    boolean hasMultiAttributeKey() {
        return 1 < partitionKeyNames().size() || 1 < sortKeyNames().size();
    }

    boolean isIndex() {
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
