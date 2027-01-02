package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudwatch.logs.filter.FilterPattern;
import io.floci.aws.services.cloudwatch.logs.filter.FilterPatternException;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.logs.model.LogStream;
import io.floci.aws.services.cloudwatch.logs.model.MetricFilter;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.services.cloudwatch.logs.model.SubscriptionFilter;
import io.floci.aws.services.iam.IamService;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import static io.floci.aws.services.cloudwatch.logs.MetricFilterRules.invalid;

@ApplicationScoped
public class CloudWatchLogsService implements ResourceProvider, Resettable {

    private static final Logger LOG = Logger.getLogger(CloudWatchLogsService.class);
    private static final int MAX_REGEX_FILTERS_PER_LOG_GROUP = 5;
    private static final int MAX_FILTER_PATTERN_LENGTH = 1024;
    private static final Set<String> LOG_GROUP_CLASSES = Set.of("STANDARD", "INFREQUENT_ACCESS", "DELIVERY");
    private static final List<Integer> RETENTION_DAYS = List.of(1, 3, 5, 7, 14, 30, 60, 90, 120, 150, 180, 365, 400,
            545, 731, 1096, 1827, 2192, 2557, 2922, 3288, 3653);
    private static final String LOG_GROUP_NAME_PATTERN = "[\\.\\-_/#A-Za-z0-9]*";

    /**
     * Orders events by timestamp, then by ingestion sequence so that events sharing the same
     * millisecond timestamp are returned in the order they were ingested (matching CloudWatch Logs).
     * Falls back to {@code eventId} so ordering stays deterministic even for legacy events that
     * predate {@code sequence} and therefore share the default value of {@code 0}.
     */
    private static final Comparator<LogEvent> EVENT_ORDER =
            Comparator.comparingLong(LogEvent::getTimestamp)
                    .thenComparingLong(LogEvent::getSequence)
                    .thenComparing(LogEvent::getEventId);

    private final StorageBackend<String, LogGroup> groupStore;
    private final StorageBackend<String, LogStream> streamStore;
    private final StorageBackend<String, LogEvent> eventStore;
    private final Map<String, LogEventIndex> eventIndexes = new ConcurrentHashMap<>();
    private volatile boolean resetting;
    private final StorageBackend<String, SubscriptionFilter> subscriptionFilterStore;
    private final StorageBackend<String, MetricFilter> metricFilterStore;
    private final StorageBackend<String, ResourcePolicy> resourcePolicyStore;
    // Keeps the principals a resource policy names by unique id; none outside a running emulator.
    private IamService iamService;
    private final Set<String> issuedRevisionIds = ConcurrentHashMap.newKeySet();
    private final RegionResolver regionResolver;
    /**
     * What ingestion and group deletion tell the rest of the emulator, so features AWS drives from
     * them (metric filters) stay out of this class. Null when built by the test constructors.
     */
    private final Event<LogEventsIngested> logEventsIngested;
    private final Event<LogGroupDeleted> logGroupDeleted;
    private final int maxEventsPerQuery;
    /** Ceiling on stored events across every group in an account; the oldest are evicted first once exceeded. */
    private final int maxStoredEvents;
    /**
     * Monotonic counter assigning an ingestion sequence to each stored event. Seeded from
     * the highest sequence already in the store so ordering survives persistence reloads.
     */
    private final AtomicLong ingestionSequence;
    private final long queryCompletionDelayMs;

    // Wall-clock source of "now" for the query lifecycle, injected so tests can drive it deterministically.
    // Non-monotonic: a backward NTP step could briefly flip a Complete query back to Running — a rare,
    // self-healing emulator artifact we accept rather than complicate the injectable clock with nanoTime.
    private final LongSupplier clock;

    /**
     * DescribeLogStreams pagination snapshots keyed by the snapshot id embedded in nextToken.
     * TTL-evicted on snapshot creation; see describeLogStreams for why pagination is
     * snapshot-based rather than offset- or cursor-based.
     */
    private final ConcurrentHashMap<String, StreamPageSnapshot> streamPageSnapshots = new ConcurrentHashMap<>();

    /** Cached Logs Insights queries keyed by queryId, bounded with LRU-style eviction. */
    private static final int MAX_STORED_QUERIES = 100;
    private final Map<String, QueryRecord> insightsQueries = BoundedMaps.leastRecentlyUsed(MAX_STORED_QUERIES);

    @Inject
    public CloudWatchLogsService(StorageFactory storageFactory,
                                  EmulatorConfig config,
                                  RegionResolver regionResolver,
                                  Event<LogEventsIngested> logEventsIngested,
                                  Event<LogGroupDeleted> logGroupDeleted,
                                  IamService iamService) {
        this(storageFactory, config, regionResolver, logEventsIngested, logGroupDeleted);
        this.iamService = iamService;
    }

    public CloudWatchLogsService(StorageFactory storageFactory,
                                  EmulatorConfig config,
                                  RegionResolver regionResolver,
                                  Event<LogEventsIngested> logEventsIngested,
                                  Event<LogGroupDeleted> logGroupDeleted) {
        this(
                storageFactory.create("cloudwatchlogs", "cwlogs-groups.json",
                        new TypeReference<>() {}),
                storageFactory.create("cloudwatchlogs", "cwlogs-streams.json",
                        new TypeReference<>() {}),
                // Every PutLogEvents call lands here, so under persistent mode the store is
                // journaled instead of rewritten in full per batch (#2500).
                storageFactory.create("cloudwatchlogs", "cwlogs-events.json",
                        new TypeReference<>() {}, WriteProfile.APPEND_HEAVY),
                storageFactory.create("cloudwatchlogs", "cwlogs-subscription-filters.json",
                        new TypeReference<>() {}),
                storageFactory.create("cloudwatchlogs", "cwlogs-metric-filters.json",
                        new TypeReference<>() {}),
                storageFactory.create("cloudwatchlogs", "cwlogs-resource-policies.json",
                        new TypeReference<>() {}),
                config.services().cloudwatchlogs().maxEventsPerQuery(),
                config.services().cloudwatchlogs().maxStoredEvents(),
                regionResolver,
                config.services().cloudwatchlogs().queryCompletionDelayMs(),
                System::currentTimeMillis,
                logEventsIngested,
                logGroupDeleted
        );
    }

    CloudWatchLogsService(StorageBackend<String, LogGroup> groupStore,
                           StorageBackend<String, LogStream> streamStore,
                           StorageBackend<String, LogEvent> eventStore,
                           StorageBackend<String, SubscriptionFilter> subscriptionFilterStore,
                           StorageBackend<String, MetricFilter> metricFilterStore,
                           int maxEventsPerQuery,
                           RegionResolver regionResolver) {
        this(groupStore, streamStore, eventStore, subscriptionFilterStore, metricFilterStore, new InMemoryStorage<>(),
                maxEventsPerQuery, Integer.MAX_VALUE, regionResolver, 0L, System::currentTimeMillis);
    }

    CloudWatchLogsService(StorageBackend<String, LogGroup> groupStore,
                           StorageBackend<String, LogStream> streamStore,
                           StorageBackend<String, LogEvent> eventStore,
                           StorageBackend<String, SubscriptionFilter> subscriptionFilterStore,
                           StorageBackend<String, MetricFilter> metricFilterStore,
                           int maxEventsPerQuery,
                           int maxStoredEvents,
                           RegionResolver regionResolver) {
        this(groupStore, streamStore, eventStore, subscriptionFilterStore, metricFilterStore, new InMemoryStorage<>(),
                maxEventsPerQuery, maxStoredEvents, regionResolver, 0L, System::currentTimeMillis);
    }

    CloudWatchLogsService(StorageBackend<String, LogGroup> groupStore,
                           StorageBackend<String, LogStream> streamStore,
                           StorageBackend<String, LogEvent> eventStore,
                           StorageBackend<String, SubscriptionFilter> subscriptionFilterStore,
                           StorageBackend<String, MetricFilter> metricFilterStore,
                           int maxEventsPerQuery,
                           RegionResolver regionResolver,
                           long queryCompletionDelayMs,
                           LongSupplier clock) {
        this(groupStore, streamStore, eventStore, subscriptionFilterStore, metricFilterStore, new InMemoryStorage<>(),
                maxEventsPerQuery, Integer.MAX_VALUE, regionResolver, queryCompletionDelayMs, clock);
    }

    CloudWatchLogsService(StorageBackend<String, LogGroup> groupStore,
                           StorageBackend<String, LogStream> streamStore,
                           StorageBackend<String, LogEvent> eventStore,
                           StorageBackend<String, SubscriptionFilter> subscriptionFilterStore,
                           StorageBackend<String, MetricFilter> metricFilterStore,
                           StorageBackend<String, ResourcePolicy> resourcePolicyStore,
                           int maxEventsPerQuery,
                           int maxStoredEvents,
                           RegionResolver regionResolver,
                           long queryCompletionDelayMs,
                           LongSupplier clock) {
        this(groupStore, streamStore, eventStore, subscriptionFilterStore, metricFilterStore, resourcePolicyStore,
                maxEventsPerQuery, maxStoredEvents, regionResolver, queryCompletionDelayMs, clock, null, null);
    }

    CloudWatchLogsService(StorageBackend<String, LogGroup> groupStore,
                           StorageBackend<String, LogStream> streamStore,
                           StorageBackend<String, LogEvent> eventStore,
                           StorageBackend<String, SubscriptionFilter> subscriptionFilterStore,
                           StorageBackend<String, MetricFilter> metricFilterStore,
                           StorageBackend<String, ResourcePolicy> resourcePolicyStore,
                           int maxEventsPerQuery,
                           int maxStoredEvents,
                           RegionResolver regionResolver,
                           long queryCompletionDelayMs,
                           LongSupplier clock,
                           Event<LogEventsIngested> logEventsIngested,
                           Event<LogGroupDeleted> logGroupDeleted) {
        this.groupStore = groupStore;
        this.streamStore = streamStore;
        this.eventStore = eventStore;
        this.subscriptionFilterStore = subscriptionFilterStore;
        this.metricFilterStore = metricFilterStore;
        this.resourcePolicyStore = resourcePolicyStore;
        this.maxEventsPerQuery = maxEventsPerQuery;
        this.maxStoredEvents = maxStoredEvents;
        this.regionResolver = regionResolver;
        long maxSequence = eventStore.scan(k -> true).stream()
                .mapToLong(LogEvent::getSequence)
                .max()
                .orElse(0L);
        this.ingestionSequence = new AtomicLong(maxSequence);
        // A negative delay is meaningless; treat it as instant completion.
        this.queryCompletionDelayMs = Math.max(0, queryCompletionDelayMs);
        this.clock = clock;
        this.logEventsIngested = logEventsIngested;
        this.logGroupDeleted = logGroupDeleted;
    }

    /** Each reset hook empties every index and marks it stale; the next write refills from the store. */
    @Override
    public void beforeReset() {
        resetting = true;
        clearEveryIndex();
    }

    @Override
    public void clear() {
        clearEveryIndex();
        issuedRevisionIds.clear();
    }

    @Override
    public void afterReset() {
        clearEveryIndex();
        issuedRevisionIds.clear();
        resetting = false;
    }

    private void clearEveryIndex() {
        for (LogEventIndex index : eventIndexes.values()) {
            synchronized (index) {
                index.clear();
            }
        }
    }

    // ──────────────────────────── Log Groups ────────────────────────────

    public void createLogGroup(String name, Integer retentionInDays, Map<String, String> tags, String region) {
        createLogGroup(name, retentionInDays, tags, false, region);
    }

    public void createLogGroup(String name, Integer retentionInDays, Map<String, String> tags,
                               boolean deletionProtectionEnabled, String region) {
        createLogGroup(name, retentionInDays, tags, deletionProtectionEnabled, null, region);
    }

    public void createLogGroup(String name, Integer retentionInDays, Map<String, String> tags,
                               boolean deletionProtectionEnabled, String kmsKeyId, String region) {
        createLogGroupForAccount(null, name, retentionInDays, tags, deletionProtectionEnabled, kmsKeyId, region);
    }

    public void createLogGroup(String name, Integer retentionInDays, Map<String, String> tags,
                               boolean deletionProtectionEnabled, String kmsKeyId, String logGroupClass, String region) {
        createLogGroupForAccount(null, name, retentionInDays, tags, deletionProtectionEnabled, kmsKeyId, logGroupClass, region);
    }

    public void createLogGroupForAccount(
            String accountId, String name, Integer retentionInDays,
            Map<String, String> tags, String region) {
        createLogGroupForAccount(accountId, name, retentionInDays, tags, false, region);
    }

    public void createLogGroupForAccount(
            String accountId, String name, Integer retentionInDays,
            Map<String, String> tags, boolean deletionProtectionEnabled, String region) {
        createLogGroupForAccount(accountId, name, retentionInDays, tags, deletionProtectionEnabled, null, region);
    }

    public void createLogGroupForAccount(
            String accountId, String name, Integer retentionInDays,
            Map<String, String> tags, boolean deletionProtectionEnabled, String kmsKeyId, String region) {
        createLogGroupForAccount(accountId, name, retentionInDays, tags, deletionProtectionEnabled, kmsKeyId, null, region);
    }

    public void createLogGroupForAccount(
            String accountId, String name, Integer retentionInDays,
            Map<String, String> tags, boolean deletionProtectionEnabled, String kmsKeyId, String logGroupClass, String region) {
        synchronized (metricFilterStore) {
            if (name == null || name.isBlank()) {
                throw new AwsException("InvalidParameterException", "logGroupName is required.", 400);
            }
            validateLogGroupClass(logGroupClass);
            if (retentionInDays != null) {
                validateRetentionInDays(retentionInDays);
            }
            String key = groupKey(region, name);
            if (getForAccount(groupStore, accountId, key).isPresent()) {
                throw new AwsException("ResourceAlreadyExistsException",
                        "The specified log group already exists: " + name, 400);
            }
            LogGroup group = new LogGroup();
            group.setLogGroupName(name);
            group.setLogGroupClass(logGroupClass == null ? "STANDARD" : logGroupClass);
            group.setCreatedTime(System.currentTimeMillis());
            group.setRetentionInDays(retentionInDays);
            group.setDeletionProtectionEnabled(deletionProtectionEnabled);
            if (kmsKeyId != null && !kmsKeyId.isBlank()) {
                group.setKmsKeyId(kmsKeyId);
            }
            if (tags != null) {
                group.setTags(new HashMap<>(tags));
            }
            putForAccount(groupStore, accountId, key, group);
            LOG.infov("Created log group: {0} in region {1}", name, region);
        }
    }

    public void deleteLogGroup(String name, String region) {
        synchronized (metricFilterStore) {
            String key = groupKey(region, name);
            LogGroup group = requireNamedLogGroup(region, name);
            if (group.isDeletionProtectionEnabled()) {
                throw new AwsException("ValidationException",
                        "The specified log group has deletion protection enabled. "
                                + "Disable deletion protection before deleting the log group.",
                        400);
            }

            // Cascade: delete all streams, events and filters before removing the group.
            String streamPrefix = streamKeyPrefix(region, name);
            List<String> streamKeys = streamStore.keys().stream()
                    .filter(k -> k.startsWith(streamPrefix))
                    .toList();
            for (String sk : streamKeys) {
                LogStream stream = streamStore.get(sk).orElse(null);
                if (stream != null && name.equals(stream.getLogGroupName())
                        && sk.equals(streamKey(region, name, stream.getLogStreamName()))) {
                    deleteStreamAndEvents(region, name, stream.getLogStreamName(), sk);
                }
            }
            metricFilterStore.keys().stream().filter(k -> k.startsWith(streamPrefix)
                            && metricFilterStore.get(k).map(filter -> name.equals(filter.getLogGroupName())
                                    && k.equals(streamPrefix + filter.getFilterName())).orElse(false))
                    .toList().forEach(metricFilterStore::delete);
            String subscriptionPrefix = subscriptionFilterKeyPrefix(region, name);
            subscriptionFilterStore.keys().stream().filter(k -> k.startsWith(subscriptionPrefix)
                            && subscriptionFilterStore.get(k)
                                    .map(filter -> name.equals(filter.getLogGroupName())
                                            && k.equals(subscriptionFilterKey(region, name, filter.getFilterName())))
                                    .orElse(false))
                    .toList().forEach(subscriptionFilterStore::delete);
            groupStore.delete(key);
            // After the group is gone, so a concurrent scoped put either lands first and is removed
            // here, or sees no group and is refused.
            synchronized (resourcePolicyStore) {
                resourcePolicyStore.delete(scopedKey(region, name));
            }
            LOG.infov("Deleted log group: {0}", name);
            if (logGroupDeleted != null) {
                logGroupDeleted.fire(new LogGroupDeleted(region, name));
            }
        }
    }

    public boolean logGroupExists(String name, String region) {
        return groupStore.get(groupKey(region, name)).isPresent();
    }

    public List<LogGroup> describeLogGroups(String prefix, String region) {
        List<LogGroup> result = matchingLogGroups(prefix, region);
        result.sort(Comparator.comparing(LogGroup::getLogGroupName));
        return result;
    }

    PaginatedResult<LogGroup> describeLogGroups(String prefix, String region, int limit, String nextToken) {
        return describeLogGroups(prefix, null, null, region, limit, nextToken);
    }

    PaginatedResult<LogGroup> describeLogGroups(String prefix, String pattern, String logGroupClass, String region,
                                               int limit, String nextToken) {
        return describeLogGroups(prefix, pattern, logGroupClass, null, region, limit, nextToken);
    }

    /**
     * A page of the region's log groups, by name. {@code pattern} keeps the names containing it, case-sensitively;
     * AWS refuses it alongside a prefix. A non-null {@code identifiers} keeps only the groups it names.
     */
    PaginatedResult<LogGroup> describeLogGroups(String prefix, String pattern, String logGroupClass,
                                               List<String> identifiers, String region, int limit,
                                               String nextToken) {
        if (prefix != null && pattern != null) {
            throw new AwsException("InvalidParameterException",
                    "logGroupNamePrefix and logGroupNamePattern are mutually exclusive.", 400);
        }
        validateLogGroupNamePattern(pattern);
        validateLogGroupClass(logGroupClass);
        validateDescribeLimit(limit);
        if (nextToken != null && nextToken.isEmpty()) {
            throw invalidNextToken();
        }
        List<LogGroup> groups = matchingLogGroups(prefix, region).stream()
                .filter(group -> logGroupClass == null || logGroupClass.equals(group.getLogGroupClass()))
                .filter(group -> pattern == null || group.getLogGroupName().contains(pattern))
                .filter(group -> identifiers == null || identifiers.contains(group.getLogGroupName()))
                .toList();
        return Pagination.paginate(groups, LogGroup::getLogGroupName, limit, nextToken,
                "DescribeLogGroups" + (logGroupClass == null ? "" : "/" + logGroupClass)
                        + (pattern == null ? "" : "/pattern=" + pattern)
                        + (identifiers == null ? "" : "/identifiers=" + String.join("\n", new TreeSet<>(identifiers)))
                        + ":" + region + ":" + (prefix == null ? "" : prefix),
                token -> invalidNextToken());
    }

    private static void validateLogGroupNamePattern(String pattern) {
        if (pattern == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        String length = SmithyValidationErrors.lengthOutOfRange("logGroupNamePattern", pattern, 0, 512);
        if (length != null) {
            violations.add(length);
        }
        if (!Pattern.matches(LOG_GROUP_NAME_PATTERN, pattern)) {
            violations.add(SmithyValidationErrors.pattern("logGroupNamePattern", pattern, LOG_GROUP_NAME_PATTERN));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidParameterException", violations);
        }
    }

    static void validateDescribeLimit(int limit) {
        CloudWatchLogsRequestShapes.LimitBounds bounds = CloudWatchLogsRequestShapes.limitBounds("DescribeLogGroups");
        String violation = SmithyValidationErrors.outOfRange("limit", limit, bounds.min(), bounds.max());
        if (violation != null) {
            throw SmithyValidationErrors.exception("InvalidParameterException", violation);
        }
    }

    /** Refuses a log group class outside the model's enum, as {@code CreateLogGroup} does; null is the default. */
    public static void validateLogGroupClass(String logGroupClass) {
        if (logGroupClass != null && !LOG_GROUP_CLASSES.contains(logGroupClass)) {
            throw SmithyValidationErrors.exception("InvalidParameterException",
                    "Value '" + logGroupClass + "' at 'logGroupClass' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [STANDARD, INFREQUENT_ACCESS, DELIVERY]");
        }
    }

    private List<LogGroup> matchingLogGroups(String prefix, String region) {
        String storagePrefix = groupKeyPrefix(region);
        return groupStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) {
                return false;
            }
            if (prefix == null || prefix.isBlank()) {
                return true;
            }
            String groupName = k.substring(storagePrefix.length());
            return groupName.startsWith(prefix);
        });
    }

    public long getStoredBytesForLogGroup(String groupName, String region) {
        String storagePrefix = streamKeyPrefix(region, groupName);
        return streamStore.scan(k -> k.startsWith(storagePrefix)).stream()
                .mapToLong(LogStream::getStoredBytes)
                .sum();
    }

    public void putLogGroupDeletionProtection(String groupName, boolean enabled, String region) {
        String key = groupKey(region, groupName);
        LogGroup group = requireLogGroup(region, groupName);
        group.setDeletionProtectionEnabled(enabled);
        groupStore.put(key, group);
    }

    private static void validateRetentionInDays(int days) {
        if (!RETENTION_DAYS.contains(days)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid retentionInDays: " + days + ". Allowed values are " + RETENTION_DAYS + ".", 400);
        }
    }

    public void putRetentionPolicy(String groupName, int days, String region) {
        validateRetentionInDays(days);
        String key = groupKey(region, groupName);
        LogGroup group = requireNamedLogGroup(region, groupName);
        group.setRetentionInDays(days);
        groupStore.put(key, group);
    }

    public void deleteRetentionPolicy(String groupName, String region) {
        String key = groupKey(region, groupName);
        LogGroup group = requireNamedLogGroup(region, groupName);
        group.setRetentionInDays(null);
        groupStore.put(key, group);
    }

    /** The account and partition this service mints its ARNs in. */
    RegionResolver regionResolver() {
        return regionResolver;
    }

    public LogGroupTagTarget resolveTagTarget(String resourceArn, String region) {
        return LogGroupTagTarget.resolve(resourceArn, region, regionResolver.getAccountId(), regionResolver.getPartition());
    }

    /**
     * Gives the group a new map holding its tags and {@code tags}, under the lock creating and deleting a group take,
     * so a tag call never puts back a group a delete has removed.
     */
    public void tagLogGroup(String groupName, Map<String, String> tags, String region) {
        synchronized (metricFilterStore) {
            String key = groupKey(region, groupName);
            LogGroup group = requireNamedLogGroup(region, groupName);
            Map<String, String> merged = new HashMap<>(group.getTags() != null ? group.getTags() : Map.of());
            merged.putAll(tags);
            group.setTags(merged);
            groupStore.put(key, group);
        }
    }

    /**
     * Gives the group a new map holding its tags but {@code tagKeys}, under the lock creating and deleting a group
     * take, so an untag call never puts back a group a delete has removed.
     */
    public void untagLogGroup(String groupName, List<String> tagKeys, String region) {
        synchronized (metricFilterStore) {
            String key = groupKey(region, groupName);
            LogGroup group = requireNamedLogGroup(region, groupName);
            Map<String, String> remaining = new HashMap<>(group.getTags() != null ? group.getTags() : Map.of());
            tagKeys.forEach(remaining::remove);
            group.setTags(remaining);
            groupStore.put(key, group);
        }
    }

    /**
     * Associates a KMS CMK with a log group so its stored events are encrypted with it.
     *
     * <p>The association is a property of the group, not of each event, and it is surfaced by
     * {@code DescribeLogGroups}: callers converge by reading {@code kmsKeyId} back and only
     * re-associating when it differs from the key they want.
     */
    public void associateKmsKey(String groupName, String kmsKeyId, String region) {
        if (kmsKeyId == null || kmsKeyId.isBlank()) {
            throw new AwsException("InvalidParameterException", "kmsKeyId required.", 400);
        }
        String key = groupKey(region, groupName);
        LogGroup group = requireLogGroup(region, groupName);
        group.setKmsKeyId(kmsKeyId);
        groupStore.put(key, group);
        LOG.infov("Associated KMS key {0} with log group {1}", kmsKeyId, groupName);
    }

    public void disassociateKmsKey(String groupName, String region) {
        String key = groupKey(region, groupName);
        LogGroup group = requireLogGroup(region, groupName);
        group.setKmsKeyId(null);
        groupStore.put(key, group);
        LOG.infov("Disassociated KMS key from log group {0}", groupName);
    }

    public Map<String, String> listTagsLogGroup(String groupName, String region) {
        LogGroup group = requireNamedLogGroup(region, groupName);
        return group.getTags();
    }

    /**
     * The tags of the log group named {@code name} in {@code region} of {@code accountId}, read in place where its tag
     * handlers read; none when that account holds no such group. Tag calls give the group a new map one at a time, so
     * the read is of one whole set.
     */
    Map<String, String> groupTagsInAccount(String accountId, String region, String name) {
        return getForAccount(groupStore, accountId, groupKey(region, name))
                .filter(stored -> name.equals(stored.getLogGroupName()))
                .map(LogGroup::getTags)
                .orElse(Map.of());
    }

    // ──────────────────────────── Log Streams ────────────────────────────

    public void createLogStream(String groupName, String streamName, String region) {
        createLogStreamForAccount(null, groupName, streamName, region);
    }

    public void createLogStreamForAccount(
            String accountId, String groupName, String streamName, String region) {
        requireLogGroupForAccount(accountId, region, groupName);

        String streamKey = streamKey(region, groupName, streamName);
        if (getForAccount(streamStore, accountId, streamKey).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsException",
                    "The specified log stream already exists: " + streamName, 400);
        }

        LogStream stream = new LogStream();
        stream.setLogGroupName(groupName);
        stream.setLogStreamName(streamName);
        stream.setCreatedTime(System.currentTimeMillis());
        stream.setUploadSequenceToken(UUID.randomUUID().toString());
        putForAccount(streamStore, accountId, streamKey, stream);
        LOG.infov("Created log stream: {0}/{1}", groupName, streamName);
    }

    public void deleteLogStream(String groupName, String streamName, String region) {
        String streamKey = streamKey(region, groupName, streamName);
        streamStore.get(streamKey)
                .filter(stored -> groupName.equals(stored.getLogGroupName())
                        && streamName.equals(stored.getLogStreamName()))
                .orElseThrow(CloudWatchLogsService::logStreamNotFound);

        deleteStreamAndEvents(region, groupName, streamName, streamKey);
        LOG.infov("Deleted log stream: {0}/{1}", groupName, streamName);
    }

    public record DescribeLogStreamsResult(List<LogStream> logStreams, String nextToken) {}

    public List<LogStream> describeLogStreams(String groupName, String prefix, String region) {
        return describeLogStreams(groupName, prefix, null, false, 0, null, region).logStreams();
    }

    public DescribeLogStreamsResult describeLogStreams(String groupName, String prefix, String orderBy,
                                                       boolean descending, int limit, String nextToken,
                                                       String region) {
        boolean byLastEventTime = "LastEventTime".equals(orderBy);
        if (orderBy != null && !orderBy.isBlank() && !byLastEventTime && !"LogStreamName".equals(orderBy)) {
            throw SmithyValidationErrors.exception("InvalidParameterException",
                    "Value '" + orderBy + "' at 'orderBy' failed to satisfy "
                            + "constraint: Member must satisfy enum value set: [LogStreamName, LastEventTime]");
        }
        // Matches real AWS: LastEventTime ordering cannot be combined with a name prefix.
        if (byLastEventTime && prefix != null && !prefix.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Cannot order by LastEventTime with a logStreamNamePrefix.", 400);
        }

        // Verify group exists
        requireLogGroup(region, groupName);

        int maxResults = Math.min(limit > 0 ? limit : 50, 50);

        // Pagination works over a snapshot of the ordering taken when the first page is
        // served: the token names a stored snapshot plus a position in it. Re-sorting the
        // live collection on every page (whether resumed by offset or by sort-key cursor)
        // skips or repeats streams whenever creates, deletes or PutLogEvents reorder streams
        // across a page boundary — e.g. an unreturned stream that receives a newer event
        // between descending LastEventTime pages jumps ahead of any cursor and is never
        // returned. The snapshot freezes membership and order; attributes are re-read live
        // per page and streams deleted since the snapshot are dropped, so every stream that
        // existed when pagination started is returned at most once, with current attributes.
        if (nextToken != null && !nextToken.isBlank()) {
            return resumeStreamPage(nextToken, groupName, prefix, byLastEventTime, descending,
                    maxResults, region);
        }

        String storagePrefix = streamKeyPrefix(region, groupName);
        List<LogStream> result = streamStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) {
                return false;
            }
            if (prefix == null || prefix.isBlank()) {
                return true;
            }
            String streamName = k.substring(storagePrefix.length());
            return streamName.startsWith(prefix);
        });
        // Streams that never received events have no lastEventTimestamp; sort them oldest,
        // with the name as tie-break so the order stays deterministic.
        Comparator<LogStream> base = byLastEventTime
                ? Comparator.comparingLong((LogStream s) ->
                                s.getLastEventTimestamp() == null ? Long.MIN_VALUE : s.getLastEventTimestamp())
                        .thenComparing(LogStream::getLogStreamName)
                : Comparator.comparing(LogStream::getLogStreamName);
        result.sort(descending ? base.reversed() : base);

        int end = Math.min(maxResults, result.size());
        String token = null;
        if (end < result.size()) {
            String snapshotId = UUID.randomUUID().toString();
            streamPageSnapshots.put(snapshotId, new StreamPageSnapshot(
                    groupKey(region, groupName), prefix == null ? "" : prefix,
                    byLastEventTime, descending,
                    result.stream().map(LogStream::getLogStreamName).toList(),
                    clock.getAsLong()));
            evictExpiredStreamPageSnapshots();
            token = encodeStreamPageToken(snapshotId, end);
        }
        return new DescribeLogStreamsResult(result.subList(0, end), token);
    }

    private DescribeLogStreamsResult resumeStreamPage(String nextToken, String groupName, String prefix,
                                                      boolean byLastEventTime, boolean descending,
                                                      int maxResults, String region) {
        String[] parts;
        try {
            String raw = Base64Url.decode(nextToken);
            parts = raw.split(":", 3);
        } catch (IllegalArgumentException e) {
            throw invalidNextToken();
        }
        int position;
        if (parts.length != 3 || !"v2".equals(parts[0])) {
            throw invalidNextToken();
        }
        try {
            position = Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            throw invalidNextToken();
        }
        StreamPageSnapshot snapshot = streamPageSnapshots.get(parts[1]);
        // A token replayed against a different group or query shape resumes at a meaningless
        // position; reject it like an unknown or expired token.
        if (snapshot == null
                || position < 0
                || !snapshot.groupKey().equals(groupKey(region, groupName))
                || !snapshot.prefix().equals(prefix == null ? "" : prefix)
                || snapshot.byLastEventTime() != byLastEventTime
                || snapshot.descending() != descending) {
            throw invalidNextToken();
        }

        List<LogStream> page = new ArrayList<>();
        List<String> names = snapshot.streamNames();
        int index = position;
        while (index < names.size() && page.size() < maxResults) {
            streamStore.get(streamKey(region, groupName, names.get(index))).ifPresent(page::add);
            index++;
        }
        String token = index < names.size() ? encodeStreamPageToken(parts[1], index) : null;
        return new DescribeLogStreamsResult(page, token);
    }

    private record StreamPageSnapshot(String groupKey, String prefix, boolean byLastEventTime,
                                      boolean descending, List<String> streamNames, long createdAtMs) {}

    private static final long STREAM_PAGE_SNAPSHOT_TTL_MS = 15 * 60 * 1000;

    private void evictExpiredStreamPageSnapshots() {
        long cutoff = clock.getAsLong() - STREAM_PAGE_SNAPSHOT_TTL_MS;
        streamPageSnapshots.values().removeIf(s -> s.createdAtMs() < cutoff);
    }

    private static String encodeStreamPageToken(String snapshotId, int position) {
        String raw = "v2:" + snapshotId + ":" + position;
        return Base64Url.encode(raw);
    }

    static AwsException invalidNextToken() {
        return new AwsException("InvalidParameterException", "The specified nextToken is invalid.", 400);
    }

    private LogGroup requireLogGroup(String region, String name) {
        return groupStore.get(groupKey(region, name))
                .orElseThrow(CloudWatchLogsService::logGroupNotFound);
    }

    private LogGroup requireNamedLogGroup(String region, String name) {
        return requireLogGroupForAccount(null, region, name);
    }

    private LogGroup requireLogGroupForAccount(String accountId, String region, String name) {
        return getForAccount(groupStore, accountId, groupKey(region, name))
                .filter(stored -> name.equals(stored.getLogGroupName()))
                .orElseThrow(CloudWatchLogsService::logGroupNotFound);
    }

    static AwsException logGroupNotFound() {
        return new AwsException("ResourceNotFoundException", "The specified log group does not exist.", 400);
    }

    static AwsException logStreamNotFound() {
        return new AwsException("ResourceNotFoundException", "The specified log stream does not exist.", 400);
    }

    // ──────────────────────────── Log Events ────────────────────────────

    public String putLogEvents(String groupName, String streamName,
                               List<Map<String, Object>> events, String region) {
        return putLogEventsForAccount(null, groupName, streamName, events, region);
    }

    public String putLogEventsForAccount(
            String accountId, String groupName, String streamName,
            List<Map<String, Object>> events, String region) {
        requireLogGroupForAccount(accountId, region, groupName);
        String streamKey = streamKey(region, groupName, streamName);
        getForAccount(streamStore, accountId, streamKey)
                .orElseThrow(CloudWatchLogsService::logStreamNotFound);

        long now = System.currentTimeMillis();
        long totalBytes = 0;
        Long minTs = null;
        Long maxTs = null;
        List<LogEvent> stored = new ArrayList<>(events.size());
        Map<String, LogEvent> logEvents = new LinkedHashMap<>();

        for (Map<String, Object> evt : events) {
            long ts = toLong(evt.get("timestamp"), now);
            String msg = (String) evt.getOrDefault("message", "");

            LogEvent logEvent = new LogEvent();
            logEvent.setEventId(UUID.randomUUID().toString());
            logEvent.setTimestamp(ts);
            logEvent.setMessage(msg);
            logEvent.setIngestionTime(now);
            logEvent.setSequence(ingestionSequence.incrementAndGet());

            String eventKey = eventKey(region, groupName, streamName, ts, logEvent.getEventId());
            logEvents.put(eventKey, logEvent);
            stored.add(logEvent);

            totalBytes += msg.getBytes().length + 26; // approx overhead
            if (minTs == null || ts < minTs) { minTs = ts; }
            if (maxTs == null || ts > maxTs) { maxTs = ts; }
        }
        String nextToken = UUID.randomUUID().toString();
        LogEventIndex index = eventIndex(indexAccount(accountId));
        synchronized (index) {
            // Again under the lock: DeleteLogStream removes the stream and its events while holding it,
            // and the stream's metadata is written here too, so a put can't bring a deleted stream back.
            LogStream stream = getForAccount(streamStore, accountId, streamKey)
                    .orElseThrow(CloudWatchLogsService::logStreamNotFound);
            boolean done = false;
            try {
                refillIfStale(index, accountId);
                putAllForAccount(eventStore, accountId, logEvents);
                String group = streamKeyPrefix(region, groupName);
                logEvents.forEach((key, event) -> index.add(key, group, event));
                evictEventsPastRetention(accountId, index, region, groupName, now);
                evictEventsBeyondCapacity(accountId, index);
                done = true;
            } finally {
                if (!done || resetting) {
                    index.markStale();
                }
            }

            if (minTs != null) {
                if (stream.getFirstEventTimestamp() == null || minTs < stream.getFirstEventTimestamp()) {
                    stream.setFirstEventTimestamp(minTs);
                }
            }
            if (maxTs != null) {
                stream.setLastEventTimestamp(maxTs);
            }
            stream.setLastIngestionTime(now);
            stream.setStoredBytes(stream.getStoredBytes() + totalBytes);
            stream.setUploadSequenceToken(nextToken);
            putForAccount(streamStore, accountId, streamKey, stream);
        }

        if (logEventsIngested != null && !stored.isEmpty()) {
            logEventsIngested.fire(new LogEventsIngested(accountId, region, groupName, streamName, List.copyOf(stored)));
        }
        return nextToken;
    }

    /**
     * Drops this group's events older than its retention policy. AWS expires them lazily in the
     * background; doing it on ingest keeps the on-disk store from growing past what a
     * {@code PutRetentionPolicy} promised.
     */
    private void evictEventsPastRetention(String accountId, LogEventIndex index, String region, String groupName,
                                          long now) {
        Integer retentionInDays = getForAccount(groupStore, accountId, groupKey(region, groupName))
                .map(LogGroup::getRetentionInDays)
                .orElse(null);
        if (retentionInDays == null) {
            return;
        }
        long cutoff = now - retentionInDays * 86_400_000L;
        for (String key : index.olderThan(streamKeyPrefix(region, groupName), cutoff)) {
            deleteForAccount(eventStore, accountId, key);
            index.remove(key);
        }
    }

    /**
     * Keeps an account's event store under {@link #maxStoredEvents} by dropping the oldest events.
     * The ceiling bounds the memory footprint and the snapshot that the store is compacted into:
     * under persistent mode a batch is appended to the journal and the whole store is rewritten
     * only on the compaction interval, but without a ceiling a chatty function would still grow
     * every snapshot without bound.
     * <p>
     * The oldest events come from the account's {@link LogEventIndex}, so an ingest at the
     * ceiling costs a few index operations rather than a sort of the whole store.
     */
    private void evictEventsBeyondCapacity(String accountId, LogEventIndex index) {
        int excess = index.size() - maxStoredEvents;
        if (excess <= 0) {
            return;
        }
        for (String key : index.oldest(excess)) {
            deleteForAccount(eventStore, accountId, key);
            index.remove(key);
        }
        LOG.debugv("Evicted {0} oldest log event(s) to stay within the {1}-event store ceiling", excess, maxStoredEvents);
    }

    /** The account's event index; every write to the account's events holds its monitor. */
    LogEventIndex eventIndex(String account) {
        return eventIndexes.computeIfAbsent(account, a -> new LogEventIndex());
    }

    /** Refills a stale index from the store. The caller holds the index's monitor. */
    private void refillIfStale(LogEventIndex index, String accountId) {
        if (!index.isStale()) {
            return;
        }
        index.startRefill();
        for (String key : keysForAccount(eventStore, accountId)) {
            getForAccount(eventStore, accountId, key)
                    .ifPresent(event -> index.add(key, groupPrefixFromEventKey(key), event));
        }
        index.markFilled();
    }

    /** The partition {@code accountId} writes to, or the request's when null; "" for a plain store. */
    private String indexAccount(String accountId) {
        if (eventStore instanceof AccountAwareStorageBackend<?> aware) {
            return accountId != null ? accountId : aware.accountId();
        }
        return "";
    }

    private <V> Optional<V> getForAccount(
            StorageBackend<String, V> store, String accountId, String key) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<?> rawAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<V> aware = (AccountAwareStorageBackend<V>) rawAware;
            return aware.getForAccount(accountId, key);
        }
        return store.get(key);
    }

    private <V> void putForAccount(
            StorageBackend<String, V> store, String accountId, String key, V value) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<?> rawAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<V> aware = (AccountAwareStorageBackend<V>) rawAware;
            aware.putForAccount(accountId, key, value);
            return;
        }
        store.put(key, value);
    }

    private <V> void putAllForAccount(
            StorageBackend<String, V> store, String accountId, Map<String, V> entries) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<?> rawAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<V> aware = (AccountAwareStorageBackend<V>) rawAware;
            aware.putAllForAccount(accountId, entries);
            return;
        }
        store.putAll(entries);
    }

    private <V> Set<String> keysForAccount(StorageBackend<String, V> store, String accountId) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<?> rawAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<V> aware = (AccountAwareStorageBackend<V>) rawAware;
            return aware.keysForAccount(accountId);
        }
        return store.keys();
    }

    private <V> void deleteForAccount(StorageBackend<String, V> store, String accountId, String key) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<?> rawAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<V> aware = (AccountAwareStorageBackend<V>) rawAware;
            aware.deleteForAccount(accountId, key);
            return;
        }
        store.delete(key);
    }

    public record LogEventsResult(List<LogEvent> events, String nextForwardToken, String nextBackwardToken) {}

    public LogEventsResult getLogEvents(String groupName, String streamName,
                                        Long startTime, Long endTime,
                                        int limit, boolean startFromHead, String nextToken, String region) {
        requireLogGroup(region, groupName);
        streamStore.get(streamKey(region, groupName, streamName))
                .orElseThrow(CloudWatchLogsService::logStreamNotFound);

        int maxEvents = Math.min(limit > 0 ? limit : Integer.MAX_VALUE,
                maxEventsPerQuery);

        String eventPrefix = eventKeyPrefix(region, groupName, streamName);
        List<LogEvent> all = eventStore.scan(k -> k.startsWith(eventPrefix));

        // Filter before sorting so a narrow time window only pays the comparison cost for
        // the events it keeps, instead of sorting the whole stream and discarding most of it.
        List<LogEvent> filtered = all.stream()
                .filter(e -> (startTime == null || e.getTimestamp() >= startTime)
                        && (endTime == null || e.getTimestamp() <= endTime))
                .sorted(EVENT_ORDER)
                .toList();

        int total = filtered.size();
        int pageStart;
        int pageEnd;

        if (nextToken != null && nextToken.startsWith("f/")) {
            int offset = parseTokenIndex(nextToken, 2);
            pageStart = Math.min(offset, total);
            // Take the window out of what is left rather than adding to the offset, so a
            // max-events cap configured near Integer.MAX_VALUE cannot overflow the end
            // index negative once pagination has moved past the first page.
            pageEnd = pageStart + Math.min(maxEvents, total - pageStart);
        } else if (nextToken != null && nextToken.startsWith("b/")) {
            int end = parseTokenIndex(nextToken, 2);
            pageEnd = Math.min(end, total);
            pageStart = Math.max(pageEnd - maxEvents, 0);
        } else if (nextToken != null) {
            throw invalidNextToken();
        } else if (!startFromHead) {
            pageEnd = total;
            pageStart = Math.max(total - maxEvents, 0);
        } else {
            pageStart = 0;
            pageEnd = Math.min(maxEvents, total);
        }

        List<LogEvent> page = filtered.subList(pageStart, pageEnd);
        return new LogEventsResult(page, "f/" + pageEnd, "b/" + pageStart);
    }

    private int parseTokenIndex(String token, int prefixLen) {
        int index;
        try {
            index = Integer.parseInt(token.substring(prefixLen));
        } catch (NumberFormatException e) {
            throw invalidNextToken();
        }
        if (index < 0) {
            throw invalidNextToken();
        }
        return index;
    }

    /**
     * A FilterLogEvents match paired with the stream that emitted it. FilterLogEvents is the
     * cross-stream API, so the stream is what lets a caller attribute a hit; GetLogEvents needs
     * no such pairing because the caller named the stream in the request.
     */
    public record FilteredEvent(String logStreamName, LogEvent event) {}

    public record FilteredLogEventsResult(List<FilteredEvent> events, String nextToken) {}

    public FilteredLogEventsResult filterLogEvents(String groupName, List<String> streamNames,
                                                    Long startTime, Long endTime,
                                                    String filterPattern, int limit,
                                                    String nextToken, String region) {
        return filterLogEvents(groupName, streamNames, null, startTime, endTime, filterPattern, limit, nextToken, region);
    }

    public FilteredLogEventsResult filterLogEvents(String groupName, List<String> streamNames,
                                                    String streamNamePrefix, Long startTime, Long endTime,
                                                    String filterPattern, int limit,
                                                    String nextToken, String region) {
        requireNamedLogGroup(region, groupName);

        int maxEvents = Math.min(limit > 0 ? limit : Integer.MAX_VALUE,
                maxEventsPerQuery);
        // The filter pattern syntax metric and subscription filters use: terms, quoted phrases,
        // ?alternatives, -exclusions, JSON and space-delimited patterns. Parsed before the scan,
        // so an invalid pattern is refused whatever the group holds.
        FilterPattern pattern = filterPattern == null || filterPattern.isBlank()
                ? null : requireFilterPattern(filterPattern);

        String groupPrefix = groupKeyPrefix(region) + groupName + "::";
        List<String> requested = streamNames == null ? List.of() : streamNames;

        // Walk keys rather than values: the key is the only place the emitting stream is
        // recorded, so reading it back is what lets each match carry its stream name. It also
        // keeps a stream-restricted filter to one pass over the keyset instead of one scan per
        // requested stream, since every scan walks the whole keyset regardless of its prefix.
        List<FilteredEvent> all = new ArrayList<>();
        for (String key : eventStore.keys()) {
            if (!key.startsWith(groupPrefix)) {
                continue;
            }
            String streamName = streamNameFromEventKey(key, groupPrefix);
            if (!requested.isEmpty() && !requested.contains(streamName)) {
                continue;
            }
            if (streamNamePrefix != null && !streamName.startsWith(streamNamePrefix)) {
                continue;
            }
            eventStore.get(key).ifPresent(e -> all.add(new FilteredEvent(streamName, e)));
        }

        // Filter before sorting so a narrow time window or pattern only pays the comparison
        // cost for the events it keeps, instead of sorting every stored event up front.
        List<FilteredEvent> matches = all.stream()
                .filter(f -> (startTime == null || f.event().getTimestamp() >= startTime)
                        && (endTime == null || f.event().getTimestamp() <= endTime))
                .filter(f -> pattern == null || pattern.match(f.event().getMessage()).matched())
                .sorted(Comparator.comparing(FilteredEvent::event, EVENT_ORDER))
                .toList();

        // The cursor indexes matches rather than stored events, which is why the window is applied
        // here instead of folded into the stream as a limit. Forward-only, so one prefix where
        // GetLogEvents needs two.
        int total = matches.size();
        int pageStart;
        if (nextToken != null && nextToken.startsWith("f/")) {
            pageStart = Math.min(parseTokenIndex(nextToken, 2), total);
        } else if (nextToken != null) {
            throw invalidNextToken();
        } else {
            pageStart = 0;
        }
        // Subtracting from `total` rather than adding to `pageStart` keeps the arithmetic inside
        // the list's own bounds, so a max-events cap configured near Integer.MAX_VALUE cannot
        // overflow the end index negative.
        int pageEnd = pageStart + Math.min(maxEvents, total - pageStart);

        List<FilteredEvent> page = matches.subList(pageStart, pageEnd);

        // Unlike GetLogEvents, which echoes its token back so an SDK paginator can stop on a repeat,
        // FilterLogEvents signals exhaustion by omitting the token, and its paginators keep going
        // while one is present. The second clause refuses a cursor that cannot advance, which a
        // max-events cap of zero would otherwise produce.
        String pageToken = pageEnd < total && pageEnd > pageStart ? "f/" + pageEnd : null;
        return new FilteredLogEventsResult(page, pageToken);
    }

    // ──────────────────────────── Logs Insights Queries ────────────────────────────

    /**
     * A query's status and (once Complete) its projected rows: the AWS GetQueryResults shape.
     * {@code failureReason} is {@code null} unless {@code status} is {@code Failed}; it is not
     * part of the AWS wire response (GetQueryResults carries no such field) but is exposed here
     * for callers and tests that want to know why an unsupported query failed.
     */
    public record QueryState(String status, List<LinkedHashMap<String, String>> rows,
                             long recordsScanned, long recordsMatched, String failureReason) {}

    /** Lifecycle state of a stored Insights query; {@link #label()} is the AWS wire form. */
    private enum InsightsQueryStatus {
        RUNNING("Running"),
        COMPLETE("Complete"),
        CANCELLED("Cancelled"),
        FAILED("Failed");

        private final String label;

        InsightsQueryStatus(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    /**
     * A stored Insights query. Results are computed eagerly at StartQuery, but the query reports
     * {@code Running} until {@code completeAtMs} (an artificial delay emulating AWS's asynchronous
     * execution), then either {@code Complete} or, if the query string contained syntax this engine
     * cannot evaluate, {@code Failed}, unless cancelled by StopQuery first, after which it is
     * {@code Cancelled}. State transitions are time-driven and computed on read. For a Complete or
     * Cancelled query, {@code recordsMatched} is captured at construction so it survives the
     * Running/Cancelled row masking and the row-drop on cancel; a Failed query never evaluated any
     * matches, so its {@code recordsMatched} is always zero.
     */
    private static final class QueryRecord {
        private List<LinkedHashMap<String, String>> rows;
        private final long recordsScanned;
        private final long recordsMatched;
        private final long completeAtMs;
        private final String failureReason;
        private boolean cancelled;

        QueryRecord(List<LinkedHashMap<String, String>> rows, long recordsScanned,
                    long recordsMatched, long completeAtMs) {
            this(rows, recordsScanned, recordsMatched, completeAtMs, null);
        }

        private QueryRecord(List<LinkedHashMap<String, String>> rows, long recordsScanned,
                             long recordsMatched, long completeAtMs,
                             String failureReason) {
            this.rows = rows;
            this.recordsScanned = recordsScanned;
            this.recordsMatched = recordsMatched;
            this.completeAtMs = completeAtMs;
            this.failureReason = failureReason;
        }

        /** A query whose string could not be fully evaluated: it never produces rows and ends up {@code Failed}. */
        static QueryRecord failed(long recordsScanned, long completeAtMs, String failureReason) {
            return new QueryRecord(List.of(), recordsScanned, 0, completeAtMs, failureReason);
        }

        private InsightsQueryStatus status(long nowMs) {
            if (cancelled) {
                return InsightsQueryStatus.CANCELLED;
            }
            if (nowMs < completeAtMs) {
                return InsightsQueryStatus.RUNNING;
            }
            return failureReason != null ? InsightsQueryStatus.FAILED : InsightsQueryStatus.COMPLETE;
        }

        /**
         * Snapshot this query in the AWS GetQueryResults shape. Rows are exposed only once
         * {@code Complete}, and always as a defensive copy (the cached list is never handed out); while
         * Running or Cancelled the rows are masked empty, but {@code recordsMatched} still reports the
         * evaluated count (matched events for stats, returned rows otherwise). A Failed query exposes
         * neither: it has no rows and no matches to report,
         * so both fields are empty and zero respectively.
         */
        synchronized QueryState snapshot(long nowMs) {
            InsightsQueryStatus status = status(nowMs);
            List<LinkedHashMap<String, String>> visible =
                    status == InsightsQueryStatus.COMPLETE ? List.copyOf(rows) : List.of();
            return new QueryState(status.label(), visible, recordsScanned, recordsMatched, failureReason);
        }

        /** Cancels the query iff still running, dropping its now-unreachable rows. Returns true if this call stopped it. */
        synchronized boolean stopIfRunning(long nowMs) {
            if (!cancelled && nowMs < completeAtMs) {
                cancelled = true;
                rows = List.of();
                return true;
            }
            return false;
        }
    }

    /**
     * Start a CloudWatch Logs Insights query and cache it under a new queryId. Results are computed
     * eagerly (the scan is in-memory); the query then reports {@code Running} until the configured
     * completion delay elapses (default 0 = immediate), emulating AWS's async execution, then either
     * {@code Complete} or, if the query string could not be fully evaluated, {@code Failed}.
     * {@code startTimeSeconds}/{@code endTimeSeconds} are epoch <em>seconds</em> (the StartQuery
     * contract); {@link LogEvent} timestamps are epoch millis, so they are scaled for comparison.
     */
    public String startQuery(List<String> logGroupNames, long startTimeSeconds, long endTimeSeconds,
                             String queryString, Integer limit, String region) {
        String tooLong = SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthOutOfRange(
                "queryString", queryString, 0, 10_000);
        if (tooLong != null) {
            throw SmithyValidationErrors.exception("InvalidParameterException", tooLong);
        }
        long startMs = startTimeSeconds * 1000L;
        long endMs = endTimeSeconds * 1000L;

        // De-duplicate the requested groups (the same group can arrive via multiple selectors, e.g.
        // logGroupNames + logGroupIdentifiers) so it is scanned — and counted — once, not twice.
        List<String> distinctGroups = logGroupNames.stream()
                .filter(g -> g != null && !g.isBlank())
                .distinct()
                .toList();
        if (distinctGroups.isEmpty()) {
            // AWS StartQuery requires a log-group selector; an empty or all-blank one is an invalid
            // request, not a valid query that happens to match nothing.
            throw new AwsException("InvalidParameterException",
                    "StartQuery must specify at least one log group.", 400);
        }

        List<LogEvent> gathered = new ArrayList<>();
        for (String groupName : distinctGroups) {
            // Real AWS StartQuery returns ResourceNotFoundException for a log group that does not exist,
            // rather than a successful empty query; mirror that instead of silently scanning nothing.
            requireLogGroup(region, groupName);
            String prefix = region + "::" + groupName + "::";
            for (LogEvent e : eventStore.scan(k -> k.startsWith(prefix))) {
                if (e.getTimestamp() >= startMs && e.getTimestamp() <= endMs) {
                    gathered.add(e);
                }
            }
        }

        LogsInsightsQuery parsedQuery = LogsInsightsQuery.parse(queryString);
        String queryId = UUID.randomUUID().toString();
        long completeAtMs = clock.getAsLong() + queryCompletionDelayMs;

        if (parsedQuery.isUnsupported()) {
            // A query containing syntax this engine cannot evaluate must not come back as a
            // "successful" empty or partial result set: fail it, so the caller can tell the
            // difference between "the filter matched nothing" and "the filter was never applied".
            insightsQueries.put(queryId, QueryRecord.failed(gathered.size(), completeAtMs, parsedQuery.getUnsupportedReason()));
            LOG.warnv("Logs Insights query {0} will fail: {1}", queryId, parsedQuery.getUnsupportedReason());
            return queryId;
        }

        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, maxEventsPerQuery) : maxEventsPerQuery;
        LogsInsightsQuery.Evaluation evaluation = parsedQuery.evaluate(gathered, effectiveLimit);
        List<LinkedHashMap<String, String>> rows = evaluation.rows();

        insightsQueries.put(queryId, new QueryRecord(rows, gathered.size(), evaluation.recordsMatched(), completeAtMs));
        LOG.infov("Logs Insights query {0}: scanned {1} event(s) across {2} group(s) -> {3} row(s)",
                queryId, gathered.size(), distinctGroups.size(), rows.size());
        return queryId;
    }

    /**
     * Return a query's status and, once {@code Complete}, its rows. Mirrors AWS: while {@code Running}
     * or after a StopQuery ({@code Cancelled}) the result set is empty, though {@code recordsMatched}
     * still reports the evaluated count; once the query string contains unsupported syntax
     * ({@code Failed}) both the rows and {@code recordsMatched} are empty, since such a query is never
     * evaluated. Only a Complete query exposes rows. An unknown queryId is an error on real AWS, and a
     * query that has fallen out of the bounded LRU cache 404s the same way.
     */
    public QueryState getQueryResults(String queryId) {
        QueryRecord rec = insightsQueries.get(queryId);
        if (rec == null) {
            throw new AwsException("ResourceNotFoundException",
                    "The specified query does not exist.", 400);
        }
        return rec.snapshot(clock.getAsLong());
    }

    /**
     * Stop an in-progress query. Mirrors AWS StopQuery: a running query is cancelled and returns
     * {@code success=true}; an already-ended query throws {@code InvalidParameterException} ("not
     * running"); an unknown queryId throws {@code ResourceNotFoundException}.
     */
    public boolean stopQuery(String queryId) {
        QueryRecord rec = insightsQueries.get(queryId);
        if (rec == null) {
            throw new AwsException("ResourceNotFoundException",
                    "The specified query does not exist.", 400);
        }
        if (rec.stopIfRunning(clock.getAsLong())) {
            return true;
        }
        throw new AwsException("InvalidParameterException",
                "The query you are trying to stop is not running.", 400);
    }

    // ──────────────────────────── Subscription Filters ────────────────────────────

    /**
     * The canonical factory-backed metric store is also the shared monitor for both filter
     * families' check-and-write operations and group creation/deletion. Direct constructors must
     * supply this same store rather than silently creating a second quota pool.
     */
    StorageBackend<String, MetricFilter> metricFilterStore() {
        return metricFilterStore;
    }

    StorageBackend<String, SubscriptionFilter> subscriptionFilterStore() {
        return subscriptionFilterStore;
    }

    static FilterPattern requireFilterPattern(String filterPattern) {
        if (filterPattern == null) {
            throw invalid("filterPattern is required.");
        }
        if (filterPattern.length() > MAX_FILTER_PATTERN_LENGTH) {
            throw invalid("filterPattern must be at most " + MAX_FILTER_PATTERN_LENGTH + " characters.");
        }
        try {
            return FilterPattern.parse(filterPattern);
        } catch (FilterPatternException e) {
            throw invalid(e.getMessage());
        }
    }

    /** Called with the metric store monitor held through the caller's subsequent write. */
    void validateFilterRegexQuota(String logGroupName, String filterName, FilterPattern pattern,
                                  boolean metricFilter, String region) {
        if (pattern.regexCount() == 0) {
            return;
        }
        int used = 1;
        String metricPrefix = region + "::" + logGroupName + "::";
        for (MetricFilter other : metricFilterStore.scan(k -> k.startsWith(metricPrefix))) {
            if ((!metricFilter || !filterName.equals(other.getFilterName()))
                    && requireFilterPattern(other.getFilterPattern()).regexCount() > 0) {
                used++;
            }
        }
        String subscriptionPrefix = subscriptionFilterKeyPrefix(region, logGroupName);
        for (SubscriptionFilter other : subscriptionFilterStore.scan(k -> k.startsWith(subscriptionPrefix))) {
            if ((metricFilter || !filterName.equals(other.getFilterName()))
                    && requireFilterPattern(other.getFilterPattern()).regexCount() > 0) {
                used++;
            }
        }
        if (used > MAX_REGEX_FILTERS_PER_LOG_GROUP) {
            throw new AwsException("LimitExceededException",
                    "The log group " + logGroupName + " already has the maximum of "
                            + MAX_REGEX_FILTERS_PER_LOG_GROUP + " filters containing regular expressions.", 400);
        }
    }

    public void putSubscriptionFilter(String logGroupName, String filterName, String filterPattern,
                                       String destinationArn, String distribution, String region) {
        synchronized (metricFilterStore) {
            requireLogGroup(region, logGroupName);
            String normalizedPattern = filterPattern != null ? filterPattern : "";
            FilterPattern pattern = requireFilterPattern(normalizedPattern);
            validateFilterRegexQuota(logGroupName, filterName, pattern, false, region);

            SubscriptionFilter filter = new SubscriptionFilter();
            filter.setFilterName(filterName);
            filter.setLogGroupName(logGroupName);
            filter.setFilterPattern(normalizedPattern);
            filter.setDestinationArn(destinationArn);
            filter.setDistribution(distribution != null ? distribution : "ByLogStream");
            filter.setCreationTime(System.currentTimeMillis());

            String filterKey = subscriptionFilterKey(region, logGroupName, filterName);
            subscriptionFilterStore.put(filterKey, filter);
            LOG.infov("Created subscription filter: {0} on log group: {1}", filterName, logGroupName);
        }
    }

    public record DescribeSubscriptionFiltersResult(List<SubscriptionFilter> subscriptionFilters, String nextToken) {}

    public DescribeSubscriptionFiltersResult describeSubscriptionFilters(String logGroupName, String filterNamePrefix,
                                                                          String nextToken, int limit, String region) {
        requireLogGroup(region, logGroupName);

        String prefix = subscriptionFilterKeyPrefix(region, logGroupName);
        List<SubscriptionFilter> all = subscriptionFilterStore.scan(k -> {
            if (!k.startsWith(prefix)) return false;
            if (filterNamePrefix == null || filterNamePrefix.isBlank()) return true;
            String name = k.substring(prefix.length());
            return name.startsWith(filterNamePrefix);
        });
        all.sort(Comparator.comparing(SubscriptionFilter::getFilterName));

        int maxResults = Math.min(limit > 0 ? limit : 50, 50);
        int offset = 0;
        if (nextToken != null && !nextToken.isBlank()) {
            try {
                offset = Integer.parseInt(nextToken);
            } catch (NumberFormatException e) {
                offset = 0;
            }
        }

        int end = Math.min(offset + maxResults, all.size());
        List<SubscriptionFilter> page = all.subList(offset, end);
        String token = end < all.size() ? String.valueOf(end) : null;
        return new DescribeSubscriptionFiltersResult(page, token);
    }

    public void deleteSubscriptionFilter(String logGroupName, String filterName, String region) {
        synchronized (metricFilterStore) {
            requireLogGroup(region, logGroupName);

            String filterKey = subscriptionFilterKey(region, logGroupName, filterName);
            subscriptionFilterStore.get(filterKey)
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "The specified subscription filter does not exist.", 400));
            subscriptionFilterStore.delete(filterKey);
            LOG.infov("Deleted subscription filter: {0} on log group: {1}", filterName, logGroupName);
        }
    }

    // ──────────────────────────── Resource Policies ────────────────────────────

    public ResourcePolicy putResourcePolicy(String policyName, String policyDocument, String resourceArn,
                                            String expectedRevisionId, String region) {
        boolean scoped = resourceArn != null;
        String groupName = scoped ? scopedGroupName(resourceArn, region) : null;
        String key = scoped ? scopedKey(region, groupName) : resourcePolicyKey(region, policyName);
        synchronized (resourcePolicyStore) {
            ResourcePolicy existing = resourcePolicyStore.get(key).orElse(null);
            if (scoped) {
                if (!logGroupExists(groupName, region)) {
                    throw new AwsException("ResourceNotFoundException", "The specified log group does not exist.", 400);
                }
                if (existing == null && expectedRevisionId != null) {
                    throw new AwsException("InvalidParameterException",
                            "expectedRevisionId must be omitted when creating the resource policy for a "
                                    + "resource for the first time", 400);
                }
                if (existing != null && expectedRevisionId == null) {
                    throw new AwsException("InvalidParameterException",
                            "expectedRevisionId is required when resourceArn names a resource that already "
                                    + "has a resource policy", 400);
                }
                if (existing != null && !expectedRevisionId.equals(existing.getRevisionId())) {
                    throw revisionConflict(expectedRevisionId, region);
                }
            }
            ResourcePolicy policy = new ResourcePolicy();
            policy.setPolicyName(scoped ? (existing != null ? existing.getPolicyName()
                    : "ResourcePolicy-" + UUID.randomUUID()) : policyName);
            policy.setPolicyDocument(policyDocument);
            policy.setPolicyPrincipalIds(iamService == null ? null : iamService.keptPolicyPrincipals(policyDocument));
            policy.setLastUpdatedTime(System.currentTimeMillis());
            if (scoped) {
                policy.setResourceArn(resourceArn);
                policy.setRevisionId(UUID.randomUUID().toString());
                issuedRevisionIds.add(region + "::" + policy.getRevisionId());
            }
            resourcePolicyStore.put(key, policy);
            return policy;
        }
    }

    /** Package-private for tests: the IAM that keeps the principals a resource policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The document of {@code policy} as it is shown, by the ids it keeps: a role or user deleted since by its
     * unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    public String policyAsKept(ResourcePolicy policy) {
        return iamService == null || policy.getPolicyDocument() == null ? policy.getPolicyDocument()
                : iamService.resourcePolicyAsKept(policy.getPolicyDocument(), policy.getPolicyPrincipalIds());
    }

    public List<ResourcePolicy> describeResourcePolicies(boolean resourceScope, String resourceArn, String region) {
        List<ResourcePolicy> policies;
        if (resourceScope && resourceArn != null) {
            policies = new ArrayList<>(resourcePolicyStore
                    .get(scopedKey(region, scopedGroupName(resourceArn, region))).stream().toList());
        } else {
            String prefix = resourceScope ? scopedKeyPrefix(region) : resourcePolicyKeyPrefix(region);
            policies = resourcePolicyStore.scan(key -> key.startsWith(prefix));
        }
        policies.sort(Comparator.comparing(ResourcePolicy::getPolicyName));
        return policies;
    }

    public void deleteResourcePolicy(String policyName, String region) {
        String key = resourcePolicyKey(region, policyName);
        if (resourcePolicyStore.get(key).isEmpty()) {
            throw new AwsException("ResourceNotFoundException",
                    "Policy with name [" + policyName + "] does not exist.", 400);
        }
        resourcePolicyStore.delete(key);
    }

    public void deleteResourcePolicyByArn(String resourceArn, String expectedRevisionId, String region) {
        String key = scopedKey(region, scopedGroupName(resourceArn, region));
        synchronized (resourcePolicyStore) {
            ResourcePolicy policy = resourcePolicyStore.get(key).orElseThrow(() -> new AwsException(
                    "ResourceNotFoundException", "The specified resource policy does not exist.", 400));
            if (!expectedRevisionId.equals(policy.getRevisionId())) {
                throw revisionConflict(expectedRevisionId, region);
            }
            resourcePolicyStore.delete(key);
        }
    }

    /** The group a scoped policy names: only a log-group ARN of this account and region, never a bare name. */
    private String scopedGroupName(String resourceArn, String region) {
        if (!AwsArnUtils.isArn(resourceArn)) {
            throw new AwsException("InvalidParameterException", "resourceArn must be a log group ARN", 400);
        }
        return resolveTagTarget(resourceArn, region).name();
    }

    // Its own prefix, so no account policy name can ever select a scoped entry
    private static String scopedKeyPrefix(String region) {
        return region + "::scopedpolicy::";
    }

    private static String scopedKey(String region, String groupName) {
        return scopedKeyPrefix(region) + groupName;
    }

    /** A revision this store never issued is invalid; one it issued and has since superseded is a conflict. */
    private AwsException revisionConflict(String expectedRevisionId, String region) {
        if (!issuedRevisionIds.contains(region + "::" + expectedRevisionId)) {
            return new AwsException("InvalidParameterException", "Invalid ExpectedRevisionId", 400);
        }
        return new AwsException("OperationAbortedException",
                "A conflicting operation is currently in progress against this resource. Please try again.", 400);
    }

    // ──────────────────────────── Helpers ────────────────────────────

    /**
     * The record and its events go in one hold of the index lock, record first, so a put sees either
     * the stream with its events or neither, and a stream recreated under the same name cannot write
     * until the old one's events are gone.
     */
    private void deleteStreamAndEvents(String region, String groupName, String streamName, String streamKey) {
        String eventPrefix = eventKeyPrefix(region, groupName, streamName);
        String groupPrefix = streamKeyPrefix(region, groupName);
        LogEventIndex index = eventIndex(indexAccount(null));
        synchronized (index) {
            boolean done = false;
            try {
                streamStore.delete(streamKey);
                List<String> keys = eventStore.keys().stream()
                        .filter(k -> k.startsWith(eventPrefix)
                                && streamName.equals(streamNameFromEventKey(k, groupPrefix)))
                        .toList();
                keys.forEach(eventStore::delete);
                keys.forEach(index::remove);
                done = true;
            } finally {
                if (!done || resetting) {
                    index.markStale();
                }
            }
        }
    }

    /**
     * The status reason a log delivery settles to when its destination log group does not exist, as ElastiCache's log
     * delivery and AMP's logging configurations give it.
     */
    public static String missingLogGroupReason(String logGroup) {
        return "Destination log group " + logGroup + " does not exist.";
    }

    public String buildArn(String groupName, String region) {
        return regionResolver.buildArn("logs", region, "log-group:" + groupName);
    }

    private static String groupKeyPrefix(String region) {
        return region + "::";
    }

    private static String groupKey(String region, String groupName) {
        return region + "::" + groupName;
    }

    private static String streamKeyPrefix(String region, String groupName) {
        return region + "::" + groupName + "::";
    }

    private static String streamKey(String region, String groupName, String streamName) {
        return region + "::" + groupName + "::" + streamName;
    }

    private static String eventKeyPrefix(String region, String groupName, String streamName) {
        return region + "::" + groupName + "::" + streamName + "::";
    }

    private static String eventKey(String region, String groupName, String streamName,
                                    long timestamp, String uuid) {
        return region + "::" + groupName + "::" + streamName + "::"
                + String.format("%015d", timestamp) + "::" + uuid;
    }

    /**
     * Recover the emitting stream from an event key, which {@link #eventKey} lays out as
     * {@code <region>::<group>::<stream>::<timestamp>::<uuid>}. The stream is bounded by the
     * caller's group prefix on the left and by the trailing timestamp and uuid on the right, both
     * of which are generated here and contain no "::", so the name comes back whole even though
     * nothing stops a caller from creating a stream whose name holds a ':'.
     */
    private static String streamNameFromEventKey(String eventKey, String groupPrefix) {
        int uuidSeparator = eventKey.lastIndexOf("::");
        int timestampSeparator = uuidSeparator < 0 ? -1 : eventKey.lastIndexOf("::", uuidSeparator - 1);
        return timestampSeparator < groupPrefix.length()
                ? eventKey.substring(groupPrefix.length())
                : eventKey.substring(groupPrefix.length(), timestampSeparator);
    }

    /**
     * The {@code <region>::<group>::} an event key starts with. AWS allows no ':' in a stream name,
     * and the timestamp and uuid are generated here, so the prefix ends at the third "::" from the right.
     */
    private static String groupPrefixFromEventKey(String eventKey) {
        int uuidSeparator = eventKey.lastIndexOf("::");
        int timestampSeparator = eventKey.lastIndexOf("::", uuidSeparator - 1);
        int streamSeparator = eventKey.lastIndexOf("::", timestampSeparator - 1);
        return eventKey.substring(0, streamSeparator + 2);
    }

    static String subscriptionFilterKeyPrefix(String region, String logGroupName) {
        return region + "::" + logGroupName + "::filter::";
    }

    private static String subscriptionFilterKey(String region, String logGroupName, String filterName) {
        return region + "::" + logGroupName + "::filter::" + filterName;
    }

    private static String resourcePolicyKeyPrefix(String region) {
        return region + "::policy::";
    }

    private static String resourcePolicyKey(String region, String policyName) {
        return resourcePolicyKeyPrefix(region) + policyName;
    }

    private static long toLong(Object value, long defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    /**
     * Log groups carry no Region of their own — the store keys them {@code region::name} — so the
     * key is the only place the Region can come from.
     */
    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (String key : groupStore.keys()) {
            int separator = key.indexOf("::");
            if (separator < 0) {
                continue;
            }
            LogGroup group = groupStore.get(key).orElse(null);
            if (group == null || group.getLogGroupName() == null) {
                continue;
            }
            String region = key.substring(0, separator);
            resources.add(new ExplorerResource(
                    AwsArnUtils.Arn.of("logs", region, regionResolver.getAccountId(),
                            "log-group:" + group.getLogGroupName() + ":*").toString(),
                    "logs:log-group", "logs",
                    region, regionResolver.getAccountId(),
                    group.getCreatedTime() > 0 ? Instant.ofEpochMilli(group.getCreatedTime()) : Instant.now(),
                    group.getTags() != null ? group.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("logs:log-group", "logs", true));
    }
}
