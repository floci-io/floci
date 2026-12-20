package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbItemKeyOrderTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final DynamoDbService service = new DynamoDbService(new InMemoryStorage<>());

    @Test
    void stringSortKeysOrderByTheirUtf8Bytes() {
        List<String> ascending = List.of("a", "Ａ", new String(Character.toChars(0x1F600)));

        assertEquals(ascending, sortedByItemKey("S", ascending));
    }

    @Test
    void numberSortKeysOrderByValue() {
        List<String> ascending = List.of("-9.9E+125", "-100", "-10.5", "-1", "0", "1E-130", "0.5", "1", "1.5", "2",
                "10", "12345678901234567890123456789012345678", "9.9E+125");

        assertEquals(ascending, sortedByItemKey("N", ascending));
    }

    @Test
    void binarySortKeysOrderByTheirBytes() {
        List<String> ascending = List.of("AA==", "AP8=", "fw==", "gA==", "/w==");

        assertEquals(ascending, sortedByItemKey("B", ascending));
    }

    private List<String> sortedByItemKey(String type, List<String> ascending) {
        TableDefinition table = service.createTable("Keys" + type,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", type)), 5L, 5L, "us-east-1");
        List<String> shuffled = new ArrayList<>(ascending);
        Collections.reverse(shuffled);
        return shuffled.stream()
                .map(value -> new String[] {service.buildItemKey(table, item(type, value)), value})
                .sorted((a, b) -> a[0].compareTo(b[0]))
                .map(pair -> pair[1])
                .toList();
    }

    private static ObjectNode item(String type, String value) {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "p");
        item.putObject("sk").put(type, value);
        return item;
    }
}
