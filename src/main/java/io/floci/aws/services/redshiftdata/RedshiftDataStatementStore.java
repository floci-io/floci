package io.floci.aws.services.redshiftdata;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ArrayNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
class RedshiftDataStatementStore {

    private static final Logger LOG = Logger.getLogger(RedshiftDataStatementStore.class);

    @RegisterForReflection
    enum Status {
        SUBMITTED, PICKED, STARTED, FINISHED, FAILED, ABORTED;

        boolean isTerminal() {
            return this == FINISHED || this == FAILED || this == ABORTED;
        }
    }

    // Statements live in the configured storage backend like every other service's state
    // (memory mode by default, so they are still lost on restart as documented). The TTL
    // sweep below evicts entries the emulator would otherwise keep forever.
    private final AccountAwareStorageBackend<StoredStatement> statements;
    private final Duration ttl;
    private final Clock clock;
    private final RedshiftDataIdempotencyStore idempotency;
    private final RegionResolver regions;
    // Created by the CDI lifecycle in start(); the test constructor never starts it, so unit
    // tests that build the store directly drive sweep() by hand and spawn no background thread.
    private ScheduledExecutorService sweeper;

    @Inject
    RedshiftDataStatementStore(StorageFactory storageFactory, EmulatorConfig config, RedshiftDataIdempotencyStore idempotency,
                               RegionResolver regions) {
        this.statements = storageFactory.create("redshift-data", "statements.json",
                new TypeReference<Map<String, StoredStatement>>() {});
        this.ttl = Duration.ofHours(Math.max(1, config.services().redshiftData().resultTtlHours()));
        this.clock = Clock.systemUTC();
        this.idempotency = idempotency;
        this.regions = regions;
    }

    RedshiftDataStatementStore(int resultTtlHours, Clock clock) {
        this(resultTtlHours, clock, new RegionResolver("us-east-1", "000000000000")); // partition-literal: test-shaped constructor default
    }

    RedshiftDataStatementStore(int resultTtlHours, Clock clock, RegionResolver regions) {
        this.statements = AccountAwareStorageBackend.inMemory("000000000000");
        this.ttl = Duration.ofHours(Math.max(1, resultTtlHours));
        this.clock = clock;
        this.idempotency = null;
        this.regions = regions;
    }

    @PostConstruct
    void start() {
        for (AccountAwareStorageBackend.AccountEntry<StoredStatement> entry
                : statements.scanAllAccountEntries(k -> true)) {
            StoredStatement interrupted = entry.value().snapshot();
            if (interrupted.status != null && !interrupted.status.isTerminal()) {
                interrupted.status = Status.FAILED;
                interrupted.error = "Execution interrupted by emulator restart";
                interrupted.updatedAt = Instant.now(clock);
                statements.putForAccount(entry.accountId(), entry.key(), interrupted);
            }
        }
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "redshift-data-statement-sweep");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleAtFixedRate(this::sweepSafely, 30, 30, TimeUnit.MINUTES);
    }

    @PreDestroy
    void stop() {
        if (sweeper != null) {
            sweeper.shutdownNow();
        }
    }

    void put(StoredStatement statement) {
        statements.put(statement.id, statement.snapshot());
    }

    void putForAccount(String accountId, StoredStatement statement) {
        statements.putForAccount(accountId, statement.id, statement.snapshot());
    }

    void admitForAccount(String accountId, StoredStatement statement) {
        statements.putAllAtomicallyForAccount(accountId, Map.of(statement.id, statement.snapshot()));
    }

    void deleteForAccount(String accountId, String id) {
        statements.deleteForAccount(accountId, id);
    }

    void flush() {
        statements.flush();
    }

    Instant expiresAt(Instant createdAt) {
        return createdAt.plus(ttl);
    }

    /**
     * The statement {@code id} names in the request's account and Region, or null when it ran in another Region. A batch's
     * sub-statement ({@code <batch id>:<n>}) belongs to its batch's Region.
     */
    StoredStatement get(String id) {
        StoredStatement stored = statements.get(id).map(StoredStatement::snapshot).orElse(null);
        if (stored == null) {
            return null;
        }
        int childSuffix = id.indexOf(':');
        StoredStatement owner = childSuffix < 0 ? stored : statements.get(id.substring(0, childSuffix)).orElse(null);
        return owner != null && inRequestRegion(owner) ? stored : null;
    }

    StoredStatement getForAccount(String accountId, String id) {
        return statements.getForAccount(accountId, id).map(StoredStatement::snapshot).orElse(null);
    }

    /** The request's account's statements that ran in the request's Region, batches' sub-statements left out. */
    List<StoredStatement> values() {
        return statements.scan(k -> k.indexOf(':') < 0).stream()
                .filter(this::inRequestRegion)
                .map(StoredStatement::summary).toList();
    }

    void clear() {
        statements.clear();
    }

    /**
     * Statement ids are random, so a statement keeps its key and is placed by the Region it records. One stored before
     * statements recorded a Region is the default Region's, as {@code RegionScopedStorage} reads a regionless key.
     */
    private boolean inRequestRegion(StoredStatement statement) {
        String region = statement.region == null ? regions.getDefaultRegion() : statement.region;
        return region.equals(regions.getRegion());
    }

    String accountId() {
        return statements.accountId();
    }

    void sweep() {
        if (idempotency != null) {
            try {
                idempotency.sweep();
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Failed to sweep expired Redshift Data API client-token receipts");
            }
        }
        Instant cutoff = Instant.now(clock).minus(ttl);
        // The sweep thread has no request context, so it iterates every account's partition
        // and deletes per account rather than through the current-account view.
        for (AccountAwareStorageBackend.AccountEntry<StoredStatement> entry
                : statements.scanAllAccountEntries(k -> true)) {
            if (entry.value().status != null && entry.value().status.isTerminal()
                    && entry.value().createdAt.isBefore(cutoff)) {
                statements.deleteForAccount(entry.accountId(), entry.key());
            }
        }
    }

    private void sweepSafely() {
        try {
            sweep();
        } catch (Exception e) {
            LOG.warn("Failed to sweep expired Redshift Data API statements", e);
        }
    }

    @RegisterForReflection
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    record StoredParameter(String name, String value) {
    }

    @RegisterForReflection
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    static final class StoredStatement {
        String id;
        String sql;
        List<String> sqls;
        boolean batch;
        String statementName;
        String clusterIdentifier;
        /** Set instead of {@code clusterIdentifier} for a statement run against a serverless workgroup. */
        String workgroupName;
        /** The name of the workgroup the statement ran on, also when {@code workgroupName} holds its ARN. */
        String targetWorkgroup;
        String database;
        String dbUser;
        List<String> dbGroups = List.of();
        String sessionId;
        String resultFormat = "JSON";
        /** The {@code ExecutionMode} a batch named, or null when it named none. */
        String executionMode;
        Status status;
        String error;
        Instant createdAt;
        Instant updatedAt;
        long durationNanos;
        boolean hasResultSet;
        long resultRows;
        long resultSize;
        ArrayNode columnMetadata;
        List<ArrayNode> rows;
        List<StoredStatement> subStatements;
        List<StoredParameter> queryParameters;
        String accountId;
        String region;
        String resourceArn;
        String principal;
        boolean withEvent;
        Instant expiresAt;

        /**
         * Independent copy for storage and reads. Result data is written once when the statement
         * completes, so the row nodes and column metadata are shared instead of deep-copied.
         */
        StoredStatement snapshot() {
            return copy(true);
        }

        /** Copy without result data or sub-statements, for listings that only need statement metadata. */
        StoredStatement summary() {
            return copy(false);
        }

        private StoredStatement copy(boolean withResults) {
            StoredStatement copy = new StoredStatement();
            copy.id = id;
            copy.sql = sql;
            copy.sqls = sqls == null ? null : List.copyOf(sqls);
            copy.batch = batch;
            copy.statementName = statementName;
            copy.clusterIdentifier = clusterIdentifier;
            copy.workgroupName = workgroupName;
            copy.targetWorkgroup = targetWorkgroup;
            copy.database = database;
            copy.dbUser = dbUser;
            copy.dbGroups = dbGroups;
            copy.sessionId = sessionId;
            copy.resultFormat = resultFormat;
            copy.executionMode = executionMode;
            copy.status = status;
            copy.error = error;
            copy.createdAt = createdAt;
            copy.updatedAt = updatedAt;
            copy.durationNanos = durationNanos;
            copy.hasResultSet = hasResultSet;
            copy.resultRows = resultRows;
            copy.resultSize = resultSize;
            copy.queryParameters = queryParameters == null ? null : List.copyOf(queryParameters);
            if (withResults) {
                copy.columnMetadata = columnMetadata;
                copy.rows = rows == null ? null : List.copyOf(rows);
                copy.subStatements = subStatements == null ? null : subStatements.stream().map(StoredStatement::snapshot).toList();
            }
            copy.accountId = accountId;
            copy.region = region;
            copy.resourceArn = resourceArn;
            copy.principal = principal;
            copy.withEvent = withEvent;
            copy.expiresAt = expiresAt;
            return copy;
        }
    }
}
