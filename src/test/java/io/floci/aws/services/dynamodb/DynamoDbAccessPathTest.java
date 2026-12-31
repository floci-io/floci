package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.index;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.table;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbAccessPathTest {

    @Test
    void indexesWithTheSameKeyAreOneEntry() {
        LocalSecondaryIndex byNumber = index("ByNumber", "n");
        TableDefinition table = table(byNumber, index("ByNumberToo", "n"), index("ByName", "name"));
        table.setGlobalSecondaryIndexes(List.of(new GlobalSecondaryIndex("OfNames",
                List.of(new KeySchemaElement("name", "HASH")), null, "ALL", List.of())));

        assertEquals(List.of(List.of("name"), List.of("pk", "n"), List.of("pk", "name")),
                DynamoDbAccessPath.ofIndexes(table).values().stream()
                        .map(path -> path.keySchema().stream().map(KeySchemaElement::getAttributeName).toList())
                        .toList());
    }
}
