package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbKeyCounters.MinuteUnits;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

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

    @Test
    void refusalsAreCountedNextToTheUnitsAndForgottenWithTheTable() {
        read("a", 2);
        usage.countRefused(List.of(DynamoDbKeyCharge.read(table, null, JsonNodeFactory.instance.objectNode()
                .set("pk", JsonNodeFactory.instance.objectNode().put("S", "a")), 400)));

        assertEquals(Map.of(List.of("a"), 2.0), units(clock.instant()));
        assertEquals(Map.of(List.of("a"), 1.0), usage.refusedMinutes(table.getTableArn()).getFirst().unitsByKey());

        usage.forget(table);
        usage.follow(table);
        assertEquals(List.of(), usage.refusedMinutes(table.getTableArn()));
    }
}
