package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

final class DynamoDbIndexOrderFixture {

    private DynamoDbIndexOrderFixture() {
    }

    /** The order of items tied on an index key. */
    static Comparator<JsonNode> tieOrder(TableDefinition table, DynamoDbAccessPath accessPath) {
        List<String> hashed = DynamoDbKeyHash.indexTieKeyNames(table, accessPath);
        return Comparator.comparing(item -> DynamoDbKeyHash.of(item, hashed), Arrays::compareUnsigned);
    }
}
