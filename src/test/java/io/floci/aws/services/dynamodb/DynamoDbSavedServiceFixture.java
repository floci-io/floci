package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.PersistentStorage;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

final class DynamoDbSavedServiceFixture {

    private DynamoDbSavedServiceFixture() {
    }

    /** A service with the tables and items saved in the directory, as after a restart. It saves its own there too. */
    static DynamoDbService opened(DynamoDbItemEngine engine, Path directory) {
        PersistentStorage<String, TableDefinition> tables = new PersistentStorage<>(directory.resolve("tables.json"),
                new TypeReference<Map<String, TableDefinition>>() { });
        PersistentStorage<String, Map<String, JsonNode>> items = new PersistentStorage<>(
                directory.resolve("items.json"), new TypeReference<Map<String, Map<String, JsonNode>>>() { });
        tables.load();
        items.load();
        return new DynamoDbService(engine, tables, engine.loadsFromStore() ? items : null,
                new RegionResolver("us-east-1", "000000000000"), null);
    }

    /** A table with the partition key "id". */
    static void createTable(DynamoDbService service, String name) {
        service.createTable(name, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, "us-east-1");
    }
}
