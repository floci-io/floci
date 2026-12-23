package io.floci.aws.services.rds.telemetry;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

@ApplicationScoped
public class PostgresLoadHistory {

    private static final long MIB = 1024L * 1024;
    private static final int EXPIRY_BATCH_SIZE = 128;
    private static final Comparator<Entry> BY_TIME = Comparator.comparing(Entry::timestamp)
            .thenComparing(entry -> entry.resource().account())
            .thenComparing(entry -> entry.resource().prefix());

    private final AccountAwareStorageBackend<StoredSample> samples;
    private final Clock clock;
    private final long resourceBudget;
    private final long accountBudget;
    private final Budget total;
    private final Map<Resource, Budget> resources = new HashMap<>();
    private final Map<String, Budget> accounts = new HashMap<>();
    private final Map<Resource, NavigableMap<Instant, NavigableSet<Entry>>> plansByTime = new HashMap<>();
    private final NavigableSet<Entry> expiry = new TreeSet<>(Comparator.comparing(Entry::expiresAt)
            .thenComparing(BY_TIME));
    private boolean indexed;

    @Inject
    public PostgresLoadHistory(StorageFactory factory) {
        this(factory, Clock.systemUTC());
    }

    PostgresLoadHistory(StorageFactory factory, Clock clock) {
        this(factory, clock, 64 * MIB, 256 * MIB, 512 * MIB);
    }

    PostgresLoadHistory(StorageFactory factory, Clock clock, long resourceBudget, long accountBudget, long totalBudget) {
        samples = factory.create("rds", "rds-postgres-load.json", new TypeReference<>() {}, WriteProfile.APPEND_HEAVY);
        this.clock = clock;
        this.resourceBudget = resourceBudget;
        this.accountBudget = accountBudget;
        total = new Budget(totalBudget);
    }

    synchronized void record(String account, String region, String resourceId, int retentionDays,
                             PostgresLoadSample sample) {
        initialize();
        Resource resource = new Resource(account, region + "/" + resourceId + "/");
        Instant timestamp = sample.sampledAt();
        Instant expiresAt = timestamp.plus(Duration.ofDays(retentionDays));
        Entry entry = Entry.of(resource, expiresAt, sample);
        Entry existing = total.entries.ceiling(entry);
        if (existing != null && BY_TIME.compare(existing, entry) == 0) {
            return;
        }
        enforceBudgets(resource);
        samples.putForAccount(account, entry.key(), new StoredSample(expiresAt, sample));
        index(entry);
        enforceBudgets(resource);
    }

    private void enforceBudgets(Resource resource) {
        enforceBudget(resources.get(resource));
        enforceBudget(accounts.get(resource.account()));
        enforceBudget(total);
    }

    /** Reads this resource's retained samples, oldest first, for the interval [start, end). */
    public List<PostgresLoadSample> read(String account, String region, String resourceId, Instant start, Instant end) {
        Resource resource = new Resource(account, region + "/" + resourceId + "/");
        Instant now = clock.instant();
        List<Entry> matching;
        synchronized (this) {
            initialize();
            Budget budget = resources.get(resource);
            if (budget == null || !start.isBefore(end)) {
                return List.of();
            }
            matching = budget.entries.subSet(new Entry(resource, start, start, 0, List.of()), true,
                    new Entry(resource, end, end, 0, List.of()), false).stream()
                    .filter(entry -> entry.expiresAt().isAfter(now)).toList();
        }
        return matching.stream().flatMap(entry -> samples.getForAccount(account, entry.key()).stream())
                .map(StoredSample::sample).toList();
    }

    /** Reads plans by their log time, independently of when the collector stored their samples. */
    public List<Plan> readPlans(String account, String region, String resourceId, Instant start, Instant end) {
        Resource resource = new Resource(account, region + "/" + resourceId + "/");
        Instant now = clock.instant();
        List<Entry> matching;
        synchronized (this) {
            initialize();
            NavigableMap<Instant, NavigableSet<Entry>> plans = plansByTime.get(resource);
            if (plans == null || !start.isBefore(end)) {
                return List.of();
            }
            NavigableSet<Entry> candidates = new TreeSet<>(BY_TIME);
            plans.subMap(start, true, end, false).values().forEach(candidates::addAll);
            matching = candidates.stream().filter(entry -> entry.expiresAt().isAfter(now)).toList();
        }
        return matching.stream().flatMap(entry -> samples.getForAccount(account, entry.key()).stream())
                .flatMap(stored -> stored.sample().plans().stream())
                .filter(plan -> !plan.loggedAt().isBefore(start) && plan.loggedAt().isBefore(end)).toList();
    }

    synchronized void removeExpired() {
        initialize();
        Instant now = clock.instant();
        delete(expiry.stream().takeWhile(entry -> !entry.expiresAt().isAfter(now)).limit(EXPIRY_BATCH_SIZE).toList());
    }

    /** The factory loads persisted samples before the runtime hooks start, including samples from earlier versions. */
    synchronized void initialize() {
        if (indexed) {
            return;
        }
        clearIndex();
        samples.scanAllAccountsWithRawKeys().forEach((key, stored) -> {
            int accountEnd = key.indexOf('/');
            int timestampStart = key.lastIndexOf('/') + 1;
            Resource resource = new Resource(key.substring(0, accountEnd),
                    key.substring(accountEnd + 1, timestampStart));
            index(Entry.of(resource, stored.expiresAt(), stored.sample()));
        });
        for (Budget budget : new ArrayList<>(resources.values())) {
            enforceBudget(budget);
        }
        for (Budget budget : new ArrayList<>(accounts.values())) {
            enforceBudget(budget);
        }
        enforceBudget(total);
        indexed = true;
    }

    synchronized void clearIndex() {
        indexed = false;
        resources.clear();
        accounts.clear();
        plansByTime.clear();
        total.entries.clear();
        total.bytes = 0;
        expiry.clear();
    }

    private void index(Entry entry) {
        Resource resource = entry.resource();
        resources.computeIfAbsent(resource, ignored -> new Budget(resourceBudget)).add(entry);
        accounts.computeIfAbsent(resource.account(), ignored -> new Budget(accountBudget)).add(entry);
        total.add(entry);
        expiry.add(entry);
        for (Instant loggedAt : entry.planTimes()) {
            plansByTime.computeIfAbsent(resource, ignored -> new TreeMap<>())
                    .computeIfAbsent(loggedAt, ignored -> new TreeSet<>(BY_TIME)).add(entry);
        }
    }

    private void enforceBudget(Budget budget) {
        if (budget == null || budget.bytes <= budget.limit) {
            return;
        }
        long remaining = budget.bytes;
        List<Entry> oldest = new ArrayList<>();
        for (Entry entry : budget.entries) {
            oldest.add(entry);
            remaining -= entry.bytes();
            if (remaining <= budget.limit) {
                break;
            }
        }
        delete(oldest);
    }

    private void delete(List<Entry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Map<String, Set<String>> keys = new HashMap<>();
        for (Entry entry : entries) {
            keys.computeIfAbsent(entry.resource().account(), ignored -> new HashSet<>()).add(entry.key());
        }
        samples.deleteAllAtomicallyForAccounts(keys);
        for (Entry entry : entries) {
            Resource resource = entry.resource();
            unindex(resources, resource, entry);
            unindex(accounts, resource.account(), entry);
            total.remove(entry);
            expiry.remove(entry);
            unindexPlans(entry);
        }
    }

    private void unindexPlans(Entry entry) {
        if (entry.planTimes().isEmpty()) {
            return;
        }
        NavigableMap<Instant, NavigableSet<Entry>> plans = plansByTime.get(entry.resource());
        for (Instant loggedAt : entry.planTimes()) {
            NavigableSet<Entry> batch = plans.get(loggedAt);
            batch.remove(entry);
            if (batch.isEmpty()) {
                plans.remove(loggedAt);
            }
        }
        if (plans.isEmpty()) {
            plansByTime.remove(entry.resource());
        }
    }

    private static <K> void unindex(Map<K, Budget> index, K key, Entry entry) {
        Budget budget = index.get(key);
        budget.remove(entry);
        if (budget.entries.isEmpty()) {
            index.remove(key);
        }
    }

    /** A conservative budget charge including JSON keys and up to six encoded bytes per UTF-16 code unit. */
    private static long weight(PostgresLoadSample sample) {
        long bytes = 256;
        for (Session session : sample.sessions()) {
            bytes += 256 + 6L * (length(session.database()) + length(session.user()) + length(session.host())
                    + length(session.waitEventType()) + length(session.waitEvent()) + length(session.sql()))
                    + 12L * session.blockers().size();
        }
        for (Plan plan : sample.plans()) {
            bytes += 256 + 6L * (length(plan.database()) + length(plan.user()) + length(plan.sql())
                    + length(plan.rawPlan()));
        }
        return bytes;
    }

    private static int length(String text) {
        return text == null ? 0 : text.length();
    }

    private static final class Budget {
        final NavigableSet<Entry> entries = new TreeSet<>(BY_TIME);
        final long limit;
        long bytes;

        Budget(long limit) {
            this.limit = limit;
        }

        void add(Entry entry) {
            entries.add(entry);
            bytes += entry.bytes();
        }

        void remove(Entry entry) {
            entries.remove(entry);
            bytes -= entry.bytes();
        }
    }

    private record Resource(String account, String prefix) {}

    private record Entry(Resource resource, Instant timestamp, Instant expiresAt, long bytes,
                         List<Instant> planTimes) {
        static Entry of(Resource resource, Instant expiresAt, PostgresLoadSample sample) {
            List<Instant> planTimes = sample.plans().stream().map(Plan::loggedAt).distinct().toList();
            return new Entry(resource, sample.sampledAt(), expiresAt, weight(sample), planTimes);
        }

        String key() {
            return resource.prefix() + timestamp;
        }
    }

    @RegisterForReflection
    public record StoredSample(Instant expiresAt, PostgresLoadSample sample) {}
}
