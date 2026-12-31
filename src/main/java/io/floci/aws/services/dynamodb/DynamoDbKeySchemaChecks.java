package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.VectorIndex;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in the keys, attribute definitions and indexes of a request, in its order. */
final class DynamoDbKeySchemaChecks {

    private static final int MAX_KEYS_OF_ONE_TYPE = 4;
    private static final int MAX_GLOBAL_INDEX_KEYS = 2 * MAX_KEYS_OF_ONE_TYPE;

    private DynamoDbKeySchemaChecks() {
    }

    static void requireValidTable(List<KeySchemaElement> keySchema, List<AttributeDefinition> definitions,
                                  List<LocalSecondaryIndex> localIndexes, List<GlobalSecondaryIndex> globalIndexes,
                                  List<VectorIndex> vectorIndexes) {
        requireHashAndRange(keySchema, definitions);
        if (localIndexes.isEmpty() && globalIndexes.isEmpty() && vectorIndexes.isEmpty()) {
            if (definitions.size() != keySchema.size()) {
                throw invalidParameter("Number of attributes in KeySchema does not exactly match number of "
                        + "attributes defined in AttributeDefinitions");
            }
            return;
        }
        Set<String> used = new LinkedHashSet<>(namesOf(keySchema));
        Set<String> indexNames = new HashSet<>();
        for (LocalSecondaryIndex index : localIndexes) {
            requireRangeKeyForLocalIndex(keySchema);
            requireLocalIndexKeys(index.getIndexName(), index.getKeySchema(), keySchema, definitions);
            requireNewName(indexNames, index.getIndexName());
            used.addAll(namesOf(index.getKeySchema()));
        }
        for (GlobalSecondaryIndex index : globalIndexes) {
            requireGlobalIndexKeys(index.getKeySchema(), definitions);
            requireNewName(indexNames, index.getIndexName());
            used.addAll(namesOf(index.getKeySchema()));
        }
        for (VectorIndex index : vectorIndexes) {
            requireNewName(indexNames, index.getIndexName());
            used.addAll(index.getSearchSchemaAttributeNames());
        }
        List<String> defined = definitions.stream().map(AttributeDefinition::getAttributeName).toList();
        if (!used.containsAll(defined)) {
            throw invalidParameter("Some AttributeDefinitions are not used. AttributeDefinitions: "
                    + defined + ", keys used: " + used);
        }
    }

    static void requireAtMostTwoKeys(List<KeySchemaElement> keySchema) {
        requireAtMost(2, keySchema);
    }

    private static void requireAtMost(int max, List<KeySchemaElement> keySchema) {
        if (max < keySchema.size()) {
            String elements = keySchema.stream()
                    .map(key -> key == null ? "null" : "KeySchemaElement(attributeName=" + key.getAttributeName()
                            + ", keyType=" + key.getKeyType() + ")")
                    .collect(Collectors.joining(", ", "[", "]"));
            throw SmithyValidationErrors.validationException("Value '" + elements
                    + "' at 'keySchema' failed to satisfy constraint: Member must have length less than or equal to "
                    + max);
        }
    }

    static void requireGlobalIndexKeys(List<KeySchemaElement> keySchema, List<AttributeDefinition> definitions) {
        requireAtMost(MAX_GLOBAL_INDEX_KEYS, keySchema);
        requireDefinedKeys(keySchema, definitions);
        requireOrderedKeys(keySchema);
    }

    static void requireOrderedKeys(List<KeySchemaElement> keySchema) {
        List<String> types = keySchema.stream().map(KeySchemaElement::getKeyType).toList();
        long hashKeys = types.stream().filter("HASH"::equals).count();
        if (types.stream().limit(hashKeys).anyMatch("RANGE"::equals)) {
            throw invalidParameter("All HASH key attributes must precede RANGE key attributes in the KeySchema");
        }
        if (hashKeys > MAX_KEYS_OF_ONE_TYPE) {
            throw invalidParameter("The KeySchema exceeds the maximum allowed number of HASH key attributes");
        }
        if (types.size() - hashKeys > MAX_KEYS_OF_ONE_TYPE) {
            throw invalidParameter("The KeySchema exceeds the maximum allowed number of RANGE key attributes");
        }
    }

    static void requireRangeKeyForLocalIndex(List<KeySchemaElement> tableKeys) {
        if (tableKeys.size() < 2) {
            throw invalidParameter("Table KeySchema does not have a range key, which is required when specifying a "
                    + "LocalSecondaryIndex");
        }
    }

    static void requireLocalIndexKeys(String indexName, List<KeySchemaElement> keys,
                                      List<KeySchemaElement> tableKeys, List<AttributeDefinition> definitions) {
        requireAtMostTwoKeys(keys);
        requireHashAndRange(keys, definitions);
        if (keys.size() < 2) {
            throw invalidParameter("Index KeySchema does not have a range key for index: " + indexName);
        }
        String indexHashKey = keys.getFirst().getAttributeName();
        String tableHashKey = tableKeys.getFirst().getAttributeName();
        if (!indexHashKey.equals(tableHashKey)) {
            throw invalidParameter("Index KeySchema does not have the same leading hash key as table KeySchema for "
                    + "index: " + indexName + ". index hash key: " + indexHashKey + ", table hash key: "
                    + tableHashKey);
        }
    }

    static void requireHashAndRange(List<KeySchemaElement> keySchema, List<AttributeDefinition> definitions) {
        requireDefinedKeys(keySchema, definitions);
        if (keySchema.size() > 1 && !"RANGE".equals(keySchema.get(1).getKeyType())) {
            throw invalidKeySchema("The second KeySchemaElement is not a RANGE key type");
        }
    }

    private static void requireDefinedKeys(List<KeySchemaElement> keySchema, List<AttributeDefinition> definitions) {
        if (keySchema.size() > definitions.size()) {
            throw invalidKeySchema("Some index key attribute have no definition");
        }
        if (keySchema.stream().anyMatch(Objects::isNull)) {
            throw invalidKeySchema("One element in KeySchema is null");
        }
        List<String> keyNames = namesOf(keySchema);
        if (new HashSet<>(keyNames).size() < keyNames.size()) {
            throw new AwsException("ValidationException", keyNames.size() == 2
                    ? "Both the Hash Key and the Range Key element in the KeySchema have the same name"
                    : "The KeySchema contains multiple key attributes with the same name", 400);
        }
        Set<String> definedNames = new LinkedHashSet<>();
        for (AttributeDefinition definition : definitions) {
            if (!definedNames.add(definition.getAttributeName())) {
                throw new AwsException("ValidationException",
                        "Attribute Name is duplicated: " + definition.getAttributeName(), 400);
            }
        }
        if (!definedNames.containsAll(keyNames)) {
            throw invalidParameter("Some index key attributes are not defined in AttributeDefinitions. Keys: "
                    + keyNames + ", AttributeDefinitions: " + definedNames);
        }
        if (!keySchema.isEmpty() && !"HASH".equals(keySchema.getFirst().getKeyType())) {
            throw invalidKeySchema("The first KeySchemaElement is not a HASH key type");
        }
    }

    static void requireNewName(Set<String> indexNames, String indexName) {
        if (!indexNames.add(indexName)) {
            throw invalidParameter("Duplicate index name: " + indexName);
        }
    }

    private static List<String> namesOf(List<KeySchemaElement> keySchema) {
        return keySchema.stream().map(KeySchemaElement::getAttributeName).toList();
    }

    private static AwsException invalidKeySchema(String message) {
        return new AwsException("ValidationException", "Invalid KeySchema: " + message, 400);
    }
}
