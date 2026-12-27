package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbKeyUsage.MinuteUnits;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.floci.aws.services.dynamodb.DynamoDbKeyUsage.KEYS_PER_MINUTE;
import static io.floci.aws.services.dynamodb.DynamoDbKeyUsage.MINUTES;
import static org.junit.jupiter.api.Assertions.*;

class DynamoDbKeyUsageTest {

    private final ManualClock clock = new ManualClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final DynamoDbKeyUsage usage = new DynamoDbKeyUsage(clock);
    private TableDefinition table;

    @BeforeEach
    void countATable() {
        table = table("Orders", "000000000000");
        usage.follow(table);
    }

    private static TableDefinition table(String name, String accountId) {
        TableDefinition table = new TableDefinition(name, List.of(new KeySchemaElement("pk", "HASH")),
                List.of(), "us-east-1", accountId);
        ContributorInsights insights = new ContributorInsights();
        insights.setEnabled(true);
        insights.setMode("ACCESSED_AND_THROTTLED_KEYS");
        table.setContributorInsights(insights);
        return table;
    }

    private void read(String key, double units) {
        read(table, key, units);
    }

    private void read(TableDefinition target, String key, double units) {
        usage.count(List.of(DynamoDbKeyCharge.read(target, null, JsonNodeFactory.instance.objectNode()
                .set("pk", JsonNodeFactory.instance.objectNode().put("S", key)), units)));
    }

    private Map<List<String>, Double> units(Instant time) {
        return units(table, time);
    }

    private Map<List<String>, Double> units(TableDefinition target, Instant time) {
        Instant start = time.truncatedTo(ChronoUnit.MINUTES);
        return usage.minutes(target.getTableArn()).stream().filter(minute -> minute.start().equals(start))
                .findFirst().map(MinuteUnits::unitsByKey).orElse(Map.of());
    }

    @Test
    void halfUnitsAddUp() {
        read("quiet", 0.5);
        for (int i = 0; i < 5; i++) {
            read("hot", 0.5);
        }

        assertEquals(Map.of(List.of("hot"), 2.5, List.of("quiet"), 0.5), units(clock.instant()));
    }

    @Test
    void eachMinuteCountsOnItsOwn() {
        Instant first = clock.instant();
        read("a", 1);
        clock.advance(Duration.ofMinutes(1));
        read("a", 2);
        read("b", 1);

        assertEquals(Map.of(List.of("a"), 1.0), units(first));
        assertEquals(Map.of(List.of("a"), 2.0, List.of("b"), 1.0), units(first.plus(Duration.ofMinutes(1))));
        assertEquals(Map.of(), units(first.plus(Duration.ofMinutes(2))));
    }

    @Test
    void aMinuteIsKeptUntilItsSlotIsNeededAgain() {
        Instant first = clock.instant();
        read("a", 1);
        clock.advance(Duration.ofMinutes(MINUTES - 1));
        read("b", 1);
        assertEquals(Map.of(List.of("a"), 1.0), units(first));

        clock.advance(Duration.ofMinutes(1));
        read("c", 1);
        assertEquals(Map.of(), units(first));
        assertEquals(Map.of(List.of("c"), 1.0), units(clock.instant()));
    }

    @Test
    void aMinuteEndsAfterTheWindowAlsoWithoutANewRequest() {
        read("a", 1);
        clock.advance(Duration.ofMinutes(MINUTES - 1));
        assertEquals(1, usage.minutes(table.getTableArn()).size());

        clock.advance(Duration.ofMinutes(1));
        assertEquals(List.of(), usage.minutes(table.getTableArn()));
    }

    @Test
    void inAFullMinuteANewKeyTakesOverTheCountOfTheQuietest() {
        for (int i = 0; i < KEYS_PER_MINUTE; i++) {
            read("key" + i, i == 7 ? 1 : 5);
        }
        read("new", 2);

        Map<List<String>, Double> units = units(clock.instant());
        assertEquals(KEYS_PER_MINUTE, units.size());
        assertEquals(3, units.get(List.of("new")));
        assertFalse(units.containsKey(List.of("key7")));
    }

    @Test
    void manyQuietKeysNeverHideAHotOneAndNoCountLeavesItsBound() {
        Random random = new Random(7);
        Map<String, Double> actual = new HashMap<>();
        double total = 0;
        for (int i = 0; i < 20_000; i++) {
            String key = random.nextInt(50) == 0 ? "hot" : "quiet" + random.nextInt(5_000);
            double units = (1 + random.nextInt(4)) / 2.0;
            read(key, units);
            actual.merge(key, units, Double::sum);
            total += units;
        }

        Map<List<String>, Double> units = units(clock.instant());
        double bound = total / KEYS_PER_MINUTE;
        assertTrue(actual.get("hot") > bound, "the hot key is above the share that is always kept");
        assertTrue(units.containsKey(List.of("hot")));
        units.forEach((key, counted) -> {
            double exact = actual.remove(key.getFirst());
            assertTrue(exact <= counted && counted <= exact + bound, key + " has " + counted + " but used " + exact);
        });
        actual.forEach((key, exact) -> assertTrue(exact <= bound, "forgot " + key + " with " + exact));
        assertEquals(total, units.values().stream().mapToDouble(Double::doubleValue).sum());
    }

    @Test
    void concurrentRequestsLoseNoUnit() throws Exception {
        List<Future<?>> writers = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int thread = 0; thread < 8; thread++) {
                String own = "own" + thread;
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < 1_000; i++) {
                        read("hot", 0.5);
                        read(own, 1);
                    }
                }));
            }
        }
        for (Future<?> writer : writers) {
            writer.get();
        }

        MinuteUnits minute = usage.minutes(table.getTableArn()).getFirst();
        assertEquals(16_000, minute.samples());
        assertEquals(9, minute.unitsByKey().size());
        assertEquals(4_000, minute.unitsByKey().get(List.of("hot")));
        for (int thread = 0; thread < 8; thread++) {
            assertEquals(1_000, minute.unitsByKey().get(List.of("own" + thread)));
        }
    }

    @Test
    void aMinuteKnowsHowManyRequestsItCountedAndTheirSizes() {
        read("a", 0.5);
        read("a", 4);
        read("b", 2);

        MinuteUnits minute = usage.minutes(table.getTableArn()).getFirst();
        assertEquals(3, minute.samples());
        assertEquals(0.5, minute.smallest());
        assertEquals(4, minute.largest());
    }

    @Test
    void nothingIsCountedWithoutACounter() {
        DynamoDbKeyUsage off = new DynamoDbKeyUsage(clock);
        table.getContributorInsights().setMode("THROTTLED_KEYS");
        off.follow(table);

        assertFalse(off.isOn());
        assertFalse(off.counts(table));
        assertTrue(usage.isOn());
        usage.follow(table);
        assertFalse(usage.isOn());
    }

    @Test
    void anAccountIsForgottenWithoutTheSameTableOfAnother() {
        TableDefinition other = table("Orders", "111111111111");
        usage.follow(other);
        read("a", 1);
        read(other, "b", 1);

        usage.forgetAccount("000000000000");

        assertFalse(usage.counts(table));
        assertEquals(Map.of(), units(clock.instant()));
        assertEquals(Map.of(List.of("b"), 1.0), units(other, clock.instant()));
    }
}
