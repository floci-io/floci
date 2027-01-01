package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.sum;
import static io.floci.aws.services.dynamodb.DynamoDbKeyCountersTest.charge;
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
        usage.count(List.of(charge(target, key, units)));
    }

    private Map<List<String>, Double> units(TableDefinition target) {
        return sum(usage.minutes(target.getTableArn()));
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
        assertEquals(Map.of(), units(table));
        assertEquals(Map.of(List.of("b"), 1.0), units(other));
    }

    @Test
    void refusalsAreCountedNextToTheUnitsAndForgottenWithTheTable() {
        read("a", 2);
        usage.countRefused(List.of(charge(table, "a", 400)));

        assertEquals(Map.of(List.of("a"), 2.0), units(table));
        assertEquals(Map.of(List.of("a"), 1.0), sum(usage.refusedMinutes(table.getTableArn())));

        usage.forget(table);
        usage.follow(table);
        assertEquals(List.of(), usage.refusedMinutes(table.getTableArn()));
    }
}
