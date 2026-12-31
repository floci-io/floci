package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;

import static io.floci.aws.services.dynamodb.DynamoDbKeyValueFixture.randomValue;
import static io.floci.aws.services.dynamodb.DynamoDbKeyValueFixture.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The pages of a table Query answer what sorting and filtering the whole partition would. */
class DynamoDbTableQueryPageTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Orders";

    @ParameterizedTest
    @ValueSource(strings = {"S", "N", "B"})
    void pagesMatchTheSortedPartition(String type) {
        DynamoDbService service = new DynamoDbService(new InMemoryStorage<>());
        service.createTable(TABLE, List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", type)), 5L, 5L, REGION);
        Random random = new Random(3);
        Map<JsonNode, JsonNode> partition = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            JsonNode sortKey = randomValue(type, random);
            partition.put(sortKey, sortKey);
            service.putItem(TABLE, item("p", sortKey), REGION);
            service.putItem(TABLE, item("p" + i % 3, sortKey), REGION);
        }
        for (int round = 0; round < 60; round++) {
            JsonNode a = randomValue(type, random);
            JsonNode b = randomValue(type, random);
            JsonNode low = compare(a, b) <= 0 ? a : b;
            JsonNode high = low == a ? b : a;
            Map<String, Predicate<JsonNode>> conditions = new LinkedHashMap<>();
            conditions.put("", value -> true);
            conditions.put(" AND sk = :lo", value -> compare(value, low) == 0);
            conditions.put(" AND sk < :lo", value -> compare(value, low) < 0);
            conditions.put(" AND sk <= :lo", value -> compare(value, low) <= 0);
            conditions.put(" AND sk > :lo", value -> compare(value, low) > 0);
            conditions.put(" AND sk >= :lo", value -> compare(value, low) >= 0);
            conditions.put(" AND sk BETWEEN :lo AND :hi", value -> compare(value, low) >= 0 && compare(value, high) <= 0);
            if (!"N".equals(type)) {
                conditions.put(" AND begins_with(sk, :lo)", value -> hex(value).startsWith(hex(low)));
            }
            int limit = 1 + random.nextInt(5);
            for (Map.Entry<String, Predicate<JsonNode>> condition : conditions.entrySet()) {
                List<JsonNode> expected = partition.values().stream().filter(condition.getValue())
                        .sorted(DynamoDbTableQueryPageTest::compare).toList();
                assertEquals(expected, pages(service, condition.getKey(), low, high, true, limit),
                        () -> condition.getKey() + " " + low + " " + high);
                assertEquals(expected.reversed(), pages(service, condition.getKey(), low, high, false, limit),
                        () -> "backward" + condition.getKey() + " " + low + " " + high);
            }
        }
    }

    @Test
    void anItemWithoutItsSortKeyDoesNotEndAPage() {
        JsonNode a = value("S", "a");
        JsonNode b = value("S", "b");
        ObjectNode withoutSortKey = item("p", a);
        withoutSortKey.remove("sk");
        DynamoDbService service = serviceWithStoredItems("S", withoutSortKey, item("p", a), item("p", b));

        for (int limit = 1; limit <= 3; limit++) {
            assertEquals(List.of(a), pages(service, " AND sk < :lo", b, null, true, limit));
            assertEquals(List.of(a, b), pages(service, "", null, null, true, limit));
            assertEquals(List.of(b, a), pages(service, "", null, null, false, limit));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTableWithoutASortKeyAnswersOneItemAndNoCursor(boolean forward) {
        DynamoDbService service = new DynamoDbService(new InMemoryStorage<>());
        service.createTable(TABLE, List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        for (String pk : List.of("p", "p#", "p$", "pp")) {
            service.putItem(TABLE, item(pk, value("S", "a")), REGION);
        }
        ObjectNode values = JsonNodeFactory.instance.objectNode();
        values.putObject(":p").put("S", "p");

        for (Integer limit : Arrays.asList(null, 1, 2)) {
            DynamoDbService.QueryResult page = service.query(TABLE, null, values, "pk = :p", null, limit, forward,
                    null, null, null, REGION);
            assertEquals(List.of(item("p", value("S", "a"))), page.items());
            assertNull(page.lastEvaluatedKey());
        }
    }

    /** A service that starts with items as earlier versions stored them, without the checks of a write. */
    private static DynamoDbService serviceWithStoredItems(String sortKeyType, JsonNode... stored) {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, JsonNode>> items = new InMemoryStorage<>();
        RegionResolver regions = new RegionResolver(REGION, "000000000000");
        new DynamoDbService(tables, items, regions).createTable(TABLE,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", sortKeyType)), 5L, 5L, REGION);
        Map<String, JsonNode> byKey = new LinkedHashMap<>();
        for (JsonNode item : stored) {
            byKey.put("key" + byKey.size(), item);
        }
        items.put(tables.keys().iterator().next(), byKey);
        return new DynamoDbService(tables, items, regions);
    }

    private static List<JsonNode> pages(DynamoDbService service, String condition, JsonNode low, JsonNode high,
                                        boolean forward, int limit) {
        ObjectNode values = JsonNodeFactory.instance.objectNode();
        values.putObject(":p").put("S", "p");
        if (condition.contains(":lo")) {
            values.set(":lo", low);
        }
        if (condition.contains(":hi")) {
            values.set(":hi", high);
        }
        List<JsonNode> sortKeys = new ArrayList<>();
        JsonNode cursor = null;
        do {
            DynamoDbService.QueryResult page = service.query(TABLE, null, values, "pk = :p" + condition, null, limit,
                    forward, null, cursor, null, REGION);
            page.items().forEach(item -> sortKeys.add(item.get("sk")));
            cursor = page.lastEvaluatedKey();
        } while (cursor != null);
        return sortKeys;
    }

    private static ObjectNode item(String partition, JsonNode sortKey) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", partition);
        item.set("sk", sortKey);
        return item;
    }

    private static int compare(JsonNode a, JsonNode b) {
        return ExpressionEvaluator.compareAttributeValues(a, b);
    }

    private static String hex(JsonNode value) {
        return HexFormat.of().formatHex(DynamoDbKeyHash.bytesOf(value));
    }
}
