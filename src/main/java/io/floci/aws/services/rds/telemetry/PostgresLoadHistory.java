package io.floci.aws.services.rds.telemetry;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;

@ApplicationScoped
public class PostgresLoadHistory {

    private final AccountAwareStorageBackend<StoredSample> samples;
    private final Clock clock;

    @Inject
    public PostgresLoadHistory(StorageFactory factory) {
        this(factory, Clock.systemUTC());
    }

    PostgresLoadHistory(StorageFactory factory, Clock clock) {
        samples = factory.create("rds", "rds-postgres-load.json", new TypeReference<>() {}, WriteProfile.APPEND_HEAVY);
        this.clock = clock;
    }

    void record(String account, String region, String resourceId, int retentionDays, PostgresLoadSample sample) {
        Instant timestamp = sample.sampledAt();
        samples.putForAccount(account, prefix(region, resourceId) + timestamp,
                new StoredSample(timestamp.plus(Duration.ofDays(retentionDays)), sample));
    }

    /** Reads this resource's retained samples, oldest first, for the interval [start, end). */
    public List<PostgresLoadSample> read(String account, String region, String resourceId, Instant start, Instant end) {
        String prefix = prefix(region, resourceId);
        Instant now = clock.instant();
        return samples.scanForAccount(account, key -> key.startsWith(prefix)).stream()
                .filter(stored -> stored.expiresAt().isAfter(now))
                .map(StoredSample::sample)
                .filter(sample -> !sample.sampledAt().isBefore(start) && sample.sampledAt().isBefore(end))
                .sorted(Comparator.comparing(PostgresLoadSample::sampledAt))
                .toList();
    }

    void removeExpired() {
        Instant now = clock.instant();
        samples.deleteAllAccountsMatching(stored -> !stored.expiresAt().isAfter(now));
    }

    private static String prefix(String region, String resourceId) {
        return region + "/" + resourceId + "/";
    }

    @RegisterForReflection
    public record StoredSample(Instant expiresAt, PostgresLoadSample sample) {}
}
