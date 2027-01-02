package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ArgumentsSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Travels in time: random writes over weeks, and a note of what the table holds after each of them. A restore to any
 * of these times has to give what the note says, also after a restart, until the recovery period has passed.
 */
@ParameterizedClass
@ArgumentsSource(DynamoDbEveryEngine.class)
class DynamoDbPointInTimeModelTest {

    private static final String REGION = "us-east-1";
    private static final int PERIOD_IN_DAYS = 7;

    private final DynamoDbItemEngine engine;
    private final MutableClock clock = new MutableClock();
    private final Random random = new Random(26);
    private final Map<String, JsonNode> live = new TreeMap<>();
    private final NavigableMap<Instant, Map<String, JsonNode>> notes = new TreeMap<>();

    @TempDir
    private Path directory;

    DynamoDbPointInTimeModelTest(DynamoDbItemEngine engine) {
        this.engine = engine;
    }

    @Test
    void aRestoreGivesWhatTheTableHeldAtThatTime() {
        DynamoDbService service = start();
        service.createTable("Past", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        service.updateContinuousBackups("Past", true, PERIOD_IN_DAYS, REGION);
        note();

        for (int step = 0; step < 400; step++) {
            clock.advance(random.nextInt(10) == 0 ? Duration.ofHours(random.nextInt(24))
                    : Duration.ofSeconds(random.nextInt(600)));
            write(service, step);
            note();
            if (step % 100 == 99) {
                checkNotes(service);
                service = start();
                checkNotes(service);
            }
        }
    }

    @Test
    void theHistoryGoesWhenTheRecoveryPeriodHasPassed() {
        DynamoDbService service = start();
        service.createTable("Past", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        service.updateContinuousBackups("Past", true, PERIOD_IN_DAYS, REGION);
        for (int step = 0; step < 50; step++) {
            put(service, "item" + step % 12, step);
        }
        note();
        int entries = changes().keys().size();
        assertTrue(1 < entries && entries < 50, () -> "entries: " + entries);

        clock.advance(Duration.ofDays(PERIOD_IN_DAYS + 1));
        put(service, "item0", 50);
        note();

        assertEquals(1, changes().keys().size());
        checkNotes(service);
    }

    private void write(DynamoDbService service, int step) {
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        String id = "item" + random.nextInt(12);
        key.putObject("id").put("S", id);
        switch (random.nextInt(4)) {
            case 0 -> {
                service.deleteItem("Past", key, REGION);
                live.remove(id);
            }
            case 1 -> {
                ObjectNode values = JsonNodeFactory.instance.objectNode();
                values.putObject(":v").put("N", String.valueOf(step));
                service.updateItem("Past", key, null, "SET updated = :v", null, values, "NONE", REGION);
                ObjectNode item = live.containsKey(id) ? (ObjectNode) live.get(id).deepCopy() : key.deepCopy();
                live.put(id, item.set("updated", values.get(":v")));
            }
            default -> put(service, id, step);
        }
    }

    private void put(DynamoDbService service, String id, int step) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("id").put("S", id);
        item.putObject("text").put("S", "\u017elu\u0165 \ud83d\ude00".repeat(1 + random.nextInt(400)));
        item.putObject("put").put("N", String.valueOf(step));
        service.putItem("Past", item, REGION);
        live.put(id, item);
    }

    private void note() {
        notes.put(clock.instant(), new TreeMap<>(live));
    }

    private void checkNotes(DynamoDbService service) {
        Instant earliest = clock.instant().minus(Duration.ofDays(PERIOD_IN_DAYS));
        notes.forEach((time, items) -> {
            if (time.isBefore(earliest)) {
                AwsException refused = assertThrows(AwsException.class, () -> stateAt(service, time));
                assertEquals("InvalidRestoreTimeException", refused.getErrorCode());
            } else if (Duration.ofMinutes(1).compareTo(Duration.between(earliest, time)) < 0) {
                assertEquals(items, stateAt(service, time), () -> "at " + time);
            }
        });
        assertTrue(notes.lastKey().isAfter(earliest));
    }

    private static Map<String, JsonNode> stateAt(DynamoDbService service, Instant time) {
        Map<String, JsonNode> items = new TreeMap<>();
        service.pointInTimeState("Past", REGION, REGION, false, time).items()
                .forEach(item -> items.put(item.path("id").path("S").asString(), item));
        return items;
    }

    private DynamoDbService start() {
        return new DynamoDbService(
                stored("tables.json", new TypeReference<Map<String, TableDefinition>>() { }),
                stored("items.json", new TypeReference<Map<String, Map<String, JsonNode>>>() { }),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), changes(),
                new RegionResolver(REGION, "000000000000"), null, null, null, JacksonConfig.jsonMapper(), 0, 0, 0,
                clock, Runnable::run, DynamoDbService.TableStateWindows.NONE, 0, engine, true,
                DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES);
    }

    private PersistentStorage<String, PointInTimeChange> changes() {
        return stored("changes.json", new TypeReference<Map<String, PointInTimeChange>>() { });
    }

    private <V> PersistentStorage<String, V> stored(String file, TypeReference<Map<String, V>> type) {
        PersistentStorage<String, V> storage = new PersistentStorage<>(directory.resolve(file), type);
        storage.load();
        return storage;
    }
}
