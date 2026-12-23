package io.floci.aws.services.rds.telemetry;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresLoadHistoryTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String RESOURCE = "db-synthetic";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void reopensScopedHistoryAndEnforcesEachSamplesRetention(String mode) {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant expiry = start.plus(Duration.ofDays(7));
        Instant end = expiry.plusSeconds(1);
        Instant loggedAt = start.minusMillis(10);
        Plan plan = new Plan(loggedAt, 42, "appdb", "app", 9L, "SELECT $1", "{}");
        PostgresLoadSample blocked = new PostgresLoadSample(start, 1, List.of(
                new Session(42, "appdb", "app", "127.0.0.1", "Lock", "advisory", 9L, "SELECT $1", true)), List.of(plan));
        PostgresLoadSample idle = new PostgresLoadSample(start.plusSeconds(1), 0, List.of());

        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            PostgresLoadHistory history = new PostgresLoadHistory(first, Clock.fixed(start, ZoneOffset.UTC));
            history.record(ACCOUNT, REGION, RESOURCE, 7, blocked);
            history.record(ACCOUNT, REGION, RESOURCE, 31, idle);
        } finally {
            first.shutdownAll();
        }

        StorageFactory reopened = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            PostgresLoadHistory beforeExpiry = new PostgresLoadHistory(
                    reopened, Clock.fixed(expiry.minusSeconds(1), ZoneOffset.UTC));
            assertEquals(List.of(blocked, idle), beforeExpiry.read(ACCOUNT, REGION, RESOURCE, start, end));
            assertEquals(List.of(blocked), beforeExpiry.read(ACCOUNT, REGION, RESOURCE, start, idle.sampledAt()));
            assertTrue(beforeExpiry.read("222222222222", REGION, RESOURCE, start, end).isEmpty());
            assertTrue(beforeExpiry.read(ACCOUNT, "us-west-2", RESOURCE, start, end).isEmpty());
            assertTrue(beforeExpiry.read(ACCOUNT, REGION, "db-other", start, end).isEmpty());

            assertEquals(List.of(plan), beforeExpiry.readPlans(ACCOUNT, REGION, RESOURCE, loggedAt, start));
            assertTrue(beforeExpiry.readPlans(ACCOUNT, REGION, RESOURCE, start, end).isEmpty());
            assertTrue(beforeExpiry.readPlans("222222222222", REGION, RESOURCE, loggedAt, start).isEmpty());

            PostgresLoadHistory atExpiry = new PostgresLoadHistory(reopened, Clock.fixed(expiry, ZoneOffset.UTC));
            assertEquals(List.of(idle), atExpiry.read(ACCOUNT, REGION, RESOURCE, start, end));
            assertTrue(atExpiry.readPlans(ACCOUNT, REGION, RESOURCE, loggedAt, start).isEmpty());
            atExpiry.removeExpired();
            assertEquals(List.of(idle), beforeExpiry.read(ACCOUNT, REGION, RESOURCE, start, end));
            assertTrue(beforeExpiry.readPlans(ACCOUNT, REGION, RESOURCE, loggedAt, start).isEmpty());
        } finally {
            reopened.shutdownAll();
        }
    }

    @Test
    void sustainedSamplesEvictOldestAcrossResourceAccountAndGlobalBudgets() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        String secondAccount = "222222222222";
        String thirdAccount = "333333333333";
        String otherResource = "db-other";
        Session session = new Session(42, "appdb", "app", "127.0.0.1", "Lock", "advisory", 9L,
                "Q".repeat(1024), false);
        StorageFactory factory = StorageFactories.open(directory, "memory", ACCOUNT);
        try {
            PostgresLoadHistory history = new PostgresLoadHistory(factory, Clock.fixed(start, ZoneOffset.UTC),
                    14_000, 21_000, 35_000);
            for (int i = 0; i < 300; i++) {
                PostgresLoadSample sample = new PostgresLoadSample(start.plusSeconds(i), 1, List.of(session));
                history.record(ACCOUNT, REGION, RESOURCE, 7, sample);
                history.record(ACCOUNT, REGION, otherResource, 7,
                        new PostgresLoadSample(sample.sampledAt().plusNanos(1000), 1, List.of(session)));
            }
            Instant end = start.plusSeconds(305);
            assertEquals(1, history.read(ACCOUNT, REGION, RESOURCE, start, end).size());
            assertEquals(2, history.read(ACCOUNT, REGION, otherResource, start, end).size());
            for (int i = 0; i < 4; i++) {
                PostgresLoadSample sample = new PostgresLoadSample(start.plusSeconds(300 + i), 1, List.of(session));
                history.record(secondAccount, REGION, RESOURCE, 7, sample);
                history.record(thirdAccount, REGION, RESOURCE, 7, sample);
            }
            assertEquals(2, history.read(secondAccount, REGION, RESOURCE, start, end).size());
            assertEquals(2, history.read(thirdAccount, REGION, RESOURCE, start, end).size());
            assertTrue(history.read(ACCOUNT, REGION, RESOURCE, start, end).isEmpty());
            assertEquals(List.of(start.plusSeconds(299).plusNanos(1000)), history
                    .read(ACCOUNT, REGION, otherResource, start, end).stream().map(PostgresLoadSample::sampledAt).toList());
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void chargesPlansAndBlockersAgainstTheResourceBudget() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        StorageFactory factory = StorageFactories.open(directory, "memory", ACCOUNT);
        try {
            PostgresLoadHistory history = new PostgresLoadHistory(factory, Clock.fixed(start, ZoneOffset.UTC),
                    4_000, 8_000, 16_000);
            Plan plan = new Plan(start, 42, "appdb", "app", 9L, "SELECT 1", "P".repeat(2_000));
            history.record(ACCOUNT, REGION, RESOURCE, 7,
                    new PostgresLoadSample(start, 0, List.of(), List.of(plan)));
            assertTrue(history.read(ACCOUNT, REGION, RESOURCE, start, start.plusSeconds(1)).isEmpty());
            assertTrue(history.readPlans(ACCOUNT, REGION, RESOURCE, start, start.plusSeconds(1)).isEmpty());
            Session blocked = new Session(42, "appdb", "app", null, "Lock", "advisory", 9L,
                    "SELECT 1", false, IntStream.range(100, 600).boxed().toList());
            history.record(ACCOUNT, REGION, RESOURCE, 7,
                    new PostgresLoadSample(start.plusSeconds(1), 1, List.of(blocked)));
            assertTrue(history.read(ACCOUNT, REGION, RESOURCE, start, start.plusSeconds(2)).isEmpty());
        } finally {
            factory.shutdownAll();
        }
    }

}
