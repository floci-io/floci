package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig.DynamoDbServiceConfig.NativeEngine;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Changing the engine changes no answer and loses no item. */
class DynamoDbNativeEngineTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Things";
    private static final List<String> TEXTS = List.of("a", "ab", "\\", "\u00e9", "\ud83d\ude00", "#", "0");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void everyEngineOfTheConfigurationIsThere() {
        assertEquals(Stream.of(NativeEngine.values()).map(Enum::name).toList(),
                Stream.of(DynamoDbNativeEngine.values()).map(Enum::name).toList());
    }

    @Test
    void bothEnginesAnswerTheSameRequestsAlike() {
        DynamoDbService v1 = inMemory(DynamoDbNativeEngine.V1);
        DynamoDbService v2 = inMemory(DynamoDbNativeEngine.V2);
        Random random = new Random(2026);
        for (int round = 0; round < 150; round++) {
            for (int write = 0; write < 20; write++) {
                long seed = random.nextLong();
                assertEquals(write(v1, new Random(seed)), write(v2, new Random(seed)), "seed " + seed);
            }
            int limit = 1 + random.nextInt(30);
            List<List<Object>> answers = answers(v1, limit);
            assertEquals(answers, answers(v2, limit), "round " + round);
            assertFalse(answers.isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"V1", "V2"})
    void descendingQueryDoesNotReadTheStartItemWithLegacyBinarySpelling(DynamoDbNativeEngine engine) {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, JsonNode>> items = new InMemoryStorage<>();
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        new DynamoDbService(tables, resolver).createTable(TABLE,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "B")), 5L, 5L, REGION);
        items.put(REGION + "::" + TABLE, Map.of(
                "p#YA==", mapper.readTree("{\"pk\":{\"S\":\"p\"},\"sk\":{\"B\":\"YA==\"}}"),
                "p#YQ", mapper.readTree("{\"pk\":{\"S\":\"p\"},\"sk\":{\"B\":\"YQ\"}}")));
        DynamoDbService service = new DynamoDbService(engine, tables, items, resolver, null);

        JsonNode start = mapper.readTree("{\"pk\":{\"S\":\"p\"},\"sk\":{\"B\":\"YQ==\"}}");
        JsonNode values = mapper.readTree("{\":p\":{\"S\":\"p\"}}");
        DynamoDbService.QueryResult page = service.query(TABLE, null, values, "pk = :p", null, 1, false,
                null, start, null, REGION);

        assertEquals("YA==", page.items().getFirst().path("sk").path("B").asString());
    }

    @ParameterizedTest
    @CsvSource({"V1, V2", "V2, V1"})
    void anEngineOpensWhatTheOtherSaved(DynamoDbNativeEngine before, DynamoDbNativeEngine after,
                                        @TempDir Path directory) {
        DynamoDbService saving = opened(before, directory);
        createTable(saving);
        Random random = new Random(7);
        for (int i = 0; i < 300; i++) {
            write(saving, random);
        }
        List<List<Object>> answers = answers(saving, 7);

        DynamoDbService reopened = opened(after, directory);

        assertEquals(answers, answers(reopened, 7));
        write(reopened, random);
        assertEquals(answers(reopened, 7), answers(opened(before, directory), 7));
    }

    private static DynamoDbService inMemory(DynamoDbNativeEngine engine) {
        DynamoDbService service = new DynamoDbService(engine, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), null);
        createTable(service);
        return service;
    }

    private static DynamoDbService opened(DynamoDbNativeEngine engine, Path directory) {
        PersistentStorage<String, TableDefinition> tables = new PersistentStorage<>(directory.resolve("tables.json"),
                new TypeReference<Map<String, TableDefinition>>() { });
        PersistentStorage<String, Map<String, JsonNode>> items = new PersistentStorage<>(
                directory.resolve("items.json"), new TypeReference<Map<String, Map<String, JsonNode>>>() { });
        tables.load();
        items.load();
        return new DynamoDbService(engine, tables, items, new RegionResolver(REGION, "000000000000"), null);
    }

    private static void createTable(DynamoDbService service) {
        service.createTable(TABLE, List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "N"),
                        new AttributeDefinition("g", "S"), new AttributeDefinition("n", "N")), 5L, 5L,
                List.of(new GlobalSecondaryIndex("ByGroup",
                        List.of(new KeySchemaElement("g", "HASH"), new KeySchemaElement("n", "RANGE")), null, "ALL",
                        List.of())),
                List.of(new LocalSecondaryIndex("ByNumber",
                        List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("n", "RANGE")), null,
                        "KEYS_ONLY")), REGION);
    }

    /** What the write answers: the item before it, or both versions. */
    private static List<Object> write(DynamoDbService service, Random random) {
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        key.putObject("pk").put("S", text(random));
        key.putObject("sk").put("N", String.valueOf(random.nextInt(40) - 20));
        List<Object> answer = new ArrayList<>();
        switch (random.nextInt(5)) {
            case 0 -> answer.add(service.deleteItem(TABLE, key, REGION));
            case 1 -> {
                ObjectNode values = JsonNodeFactory.instance.objectNode();
                values.putObject(":n").put("N", String.valueOf(random.nextInt(9)));
                values.putObject(":l").putArray("L").addObject().put("S", text(random));
                DynamoDbService.UpdateResult result = service.updateItem(TABLE, key, null,
                        random.nextBoolean() ? "SET n = :n, l = :l" : "SET l = :l REMOVE g ADD n :n", null, values,
                        "NONE", REGION);
                answer.add(result.oldItem());
                answer.add(result.newItem());
            }
            default -> {
                ObjectNode item = key.deepCopy();
                if (random.nextInt(3) != 0) {
                    item.putObject("g").put("S", text(random));
                }
                if (random.nextInt(4) != 0) {
                    item.putObject("n").put("N", random.nextInt(9) + ".50");
                }
                item.putObject("m").putObject("M").putObject("text").put("S", text(random).repeat(random.nextInt(50)));
                answer.add(service.putItem(TABLE, item, null, null, null, REGION, "NONE"));
            }
        }
        return answer;
    }

    /** Every page of a Scan, and of a Query of the table and both indexes in both directions. */
    private List<List<Object>> answers(DynamoDbService service, int limit) {
        List<List<Object>> answers = new ArrayList<>();
        JsonNode cursor = null;
        do {
            DynamoDbService.ScanResult page = service.scan(TABLE, null, null, null, null, limit, cursor, REGION);
            cursor = page.lastEvaluatedKey();
            answers.add(page(page.items(), page.scannedCount(), page.readBytes(), cursor));
        } while (cursor != null);
        for (String text : TEXTS) {
            for (boolean forward : List.of(true, false)) {
                query(service, answers, null, "pk = :t AND sk > :from", text, "-5", forward, limit);
                query(service, answers, "ByGroup", "g = :t", text, null, forward, limit);
                query(service, answers, "ByNumber", "pk = :t AND n >= :from", text, "3", forward, limit);
            }
        }
        return answers;
    }

    private void query(DynamoDbService service, List<List<Object>> answers, String index, String condition,
                       String text, String from, boolean forward, int limit) {
        ObjectNode values = mapper.createObjectNode();
        values.putObject(":t").put("S", text);
        if (from != null) {
            values.putObject(":from").put("N", from);
        }
        JsonNode cursor = null;
        do {
            DynamoDbService.QueryResult page = service.query(TABLE, null, values, condition, null, limit, forward,
                    index, cursor, null, REGION);
            cursor = page.lastEvaluatedKey();
            answers.add(page(page.items(), page.scannedCount(), page.scannedBytes(), cursor));
        } while (cursor != null);
    }

    private static List<Object> page(List<JsonNode> items, int scanned, Object bytes, JsonNode cursor) {
        List<Object> page = new ArrayList<>(items);
        page.add(scanned);
        page.add(bytes);
        page.add(cursor);
        return page;
    }

    private static String text(Random random) {
        return TEXTS.get(random.nextInt(TEXTS.size()));
    }

    /** Trees of all items at once are what made a start with a large table slow. */
    @Test
    void aBlockEngineWaitsForItsTableWithBytes() {
        JsonNode item = JacksonConfig.jsonMapper().readTree("{\"pk\":{\"S\":\"a\"},\"n\":{\"N\":\"1\"}}");

        JsonNode loaded = DynamoDbNativeEngine.V2.loadedItem(item);

        assertInstanceOf(DynamoDbHeldItem.class, loaded);
        assertEquals(item, loaded.deepCopy());
        assertSame(item, DynamoDbNativeEngine.V1.loadedItem(item));
    }
}
