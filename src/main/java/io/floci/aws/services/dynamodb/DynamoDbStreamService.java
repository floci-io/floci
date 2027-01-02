package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.StreamDescription;
import io.floci.aws.services.dynamodb.model.StreamResourcePolicy;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.LongPredicate;

@ApplicationScoped
public class DynamoDbStreamService {

    private static final Logger LOG = Logger.getLogger(DynamoDbStreamService.class);

    /** The first shard of a table's first stream, which a stream with one shard that never rolls over keeps. */
    static final String SHARD_ID = shardId(1, 0);
    /** The most records a stream keeps across its shards unless configured otherwise; the oldest goes first. */
    static final int MAX_RECORDS = 1000;
    /** How long a shard iterator can be used when iterator expiry is on, as on AWS. */
    static final Duration ITERATOR_LIFETIME = Duration.ofMinutes(15);
    /** How long records, and shards once closed, are kept when retention is on, as on AWS. */
    static final Duration RETENTION = Duration.ofHours(24);
    /** The most shards one DescribeStream page lists, AWS's upper limit. */
    static final int MAX_SHARDS_PER_PAGE = 100;
    private static final String ZERO_SEQUENCE_NUMBER = "000000000000000000000";
    private static final Duration TIMESTAMP_FUTURE_TOLERANCE = Duration.ofSeconds(1);

    private static final DateTimeFormatter STREAM_LABEL_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    /**
     * How the native engine shapes its streams: the open shards each has, how long a shard stays open before a child
     * takes its keys (null for good), whether iterators expire and records age out as on AWS, and how many records a
     * stream keeps.
     */
    record Settings(int shardCount, Duration shardRollover, boolean iteratorExpiry, boolean retention,
                    int maxRecords) {

        static final Settings DEFAULTS = new Settings(1, null, false, false);

        Settings {
            if (shardCount < 1) {
                throw new IllegalArgumentException("A DynamoDB stream needs at least one shard, not " + shardCount);
            }
            if (shardRollover != null && (shardRollover.isZero() || shardRollover.isNegative())) {
                shardRollover = null;
            }
            if (maxRecords < 1) {
                throw new IllegalArgumentException("A DynamoDB stream keeps at least one record, not " + maxRecords);
            }
        }

        Settings(int shardCount, Duration shardRollover, boolean iteratorExpiry, boolean retention) {
            this(shardCount, shardRollover, iteratorExpiry, retention, MAX_RECORDS);
        }

        static Settings from(EmulatorConfig.DynamoDbServiceConfig config) {
            long rollover = config.streamShardRolloverSeconds();
            return new Settings(config.streamShardCount(), rollover > 0 ? Duration.ofSeconds(rollover) : null,
                    config.streamIteratorExpiryEnabled(), config.streamRetentionEnabled(), config.streamMaxRecords());
        }
    }

    /** A shard as DescribeStream lists it. Its ending sequence number is null while it is open. */
    record ShardDescription(String shardId, String parentShardId, String startingSequenceNumber,
                            String endingSequenceNumber) {}

    record ShardsPage(List<ShardDescription> shards, String lastEvaluatedShardId) {}

    record GetRecordsResult(List<DynamoDbStreamRecord> records, String nextShardIterator) {}

    /** Where an iterator reads from: at {@code sequence} when inclusive, else just after it. */
    private record Cursor(String sequence, boolean inclusive) {}

    /** What a shard iterator carries: the shard it reads, where, and when it was returned. */
    private record IteratorToken(String streamArn, String shardId, Cursor cursor, Instant issuedAt) {}

    /** The stream each table writes to, or last wrote to, by table ARN, which is unique per partition, region, account and table. */
    private final ConcurrentHashMap<String, StreamDescription> streams = new ConcurrentHashMap<>();
    /** Every stream by its ARN: a table's earlier streams and those of a deleted table stay readable, as on AWS. */
    private final ConcurrentHashMap<String, StreamDescription> history = new ConcurrentHashMap<>();
    /** Keyed by stream ARN. */
    private final ConcurrentHashMap<String, StreamState> states = new ConcurrentHashMap<>();
    /** Per stream (the stream ARN embeds account + region + table) so accounts never share a counter. */
    private final ConcurrentHashMap<String, AtomicLong> sequenceCounters = new ConcurrentHashMap<>();

    private final ObjectMapper objectMapper;
    private final Settings settings;
    private final Clock clock;

    @Inject
    public DynamoDbStreamService(ObjectMapper objectMapper, StorageFactory storageFactory, EmulatorConfig config) {
        this(objectMapper, storageFactory.create("dynamodb", "dynamodb-tables.json",
                new TypeReference<Map<String, TableDefinition>>() {}),
                Settings.from(config.services().dynamodb()), Clock.systemUTC());
    }

    /** Package-private constructor for testing. */
    DynamoDbStreamService(ObjectMapper objectMapper, StorageBackend<String, TableDefinition> tableStore) {
        this(objectMapper, tableStore, Settings.DEFAULTS, Clock.systemUTC());
    }

    /** Package-private constructor for testing streams shaped by {@code settings}, on {@code clock}. */
    DynamoDbStreamService(ObjectMapper objectMapper, StorageBackend<String, TableDefinition> tableStore,
                          Settings settings, Clock clock) {
        this.objectMapper = objectMapper;
        this.settings = settings;
        this.clock = clock;
        loadPersistedStreams(tableStore);
    }

    private void loadPersistedStreams(StorageBackend<String, TableDefinition> tableStore) {
        if (tableStore == null) {
            return;
        }
        // No request scope at startup, so keys() would only see the default account's tables.
        if (tableStore instanceof AccountAwareStorageBackend<TableDefinition> aware) {
            aware.scanAllAccountsRaw().values().forEach(this::loadPersistedStream);
            return;
        }
        for (String tableKey : tableStore.keys()) {
            tableStore.get(tableKey).ifPresent(this::loadPersistedStream);
        }
    }

    /** A table's latest stream comes back with its policy, and disabled when it was, though without its records. */
    private void loadPersistedStream(TableDefinition table) {
        if (table.getStreamArn() == null) {
            return;
        }
        StreamDescription sd = enableStream(table, table.getStreamViewType(),
                AwsArnUtils.parse(table.getTableArn()).region(), table.getStreamArn());
        StreamResourcePolicy policy = table.getStreamResourcePolicies() == null ? null
                : table.getStreamResourcePolicies().get(sd.getStreamLabel());
        if (policy != null) {
            sd.setResourcePolicy(new StreamResourcePolicy(policy.getPolicy(), policy.getRevisionId(),
                    policy.getPrincipalIds()));
        }
        if (!table.isStreamEnabled()) {
            disableStream(table.getTableArn(),
                    table.getStreamDisabledAt() != null ? table.getStreamDisabledAt() : clock.instant());
        }
    }

    public StreamDescription enableStream(TableDefinition table, String viewType, String region) {
        return enableStream(table, viewType, region, null);
    }

    private StreamDescription enableStream(TableDefinition table, String viewType, String region,
                                           String streamArnInput) {
        String tableName = table.getTableName();
        String tableArn = table.getTableArn();
        dropExpiredStreams();
        StreamDescription existing = streams.get(tableArn);
        boolean live = existing != null && "ENABLED".equals(existing.getStreamStatus());
        // "It is not possible to edit a StreamViewType once a stream has been setup", so another one takes a new
        // stream: https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Streams.html
        if (live && viewType.equals(existing.getStreamViewType())) {
            return existing;
        }

        String streamArn = streamArnInput;
        Instant now = clock.instant();
        String label;
        if (streamArn == null) {
            // Without a stream, or with all of them expired, there is none to come after: the history is not searched.
            now = existing == null ? now : afterEveryStreamOf(tableArn, now);
            label = STREAM_LABEL_FORMAT.format(now);
            streamArn = tableArn + "/stream/" + label;
        } else {
            label = streamArn.split("/stream/", 2)[1];
        }

        StreamDescription sd = new StreamDescription();
        sd.setStreamArn(streamArn);
        sd.setStreamLabel(label);
        sd.setStreamStatus("ENABLED");
        sd.setStreamViewType(viewType);
        sd.setTableName(tableName);
        sd.setCreationDateTime(now);
        sd.setStartingSequenceNumber(String.format("%021d", 1));
        sd.setKeySchema(table.getKeySchema() == null ? List.of() : List.copyOf(table.getKeySchema()));

        StreamState state = new StreamState(counter(streamArn));
        openShards(state, existing, now);
        // Shards first, so a write that already sees the stream has somewhere to land.
        states.put(streamArn, state);
        history.put(streamArn, sd);
        streams.put(tableArn, sd);
        if (live) {
            // Last, so a write that finds the old stream closed already has the new one to go to.
            disable(existing, clock.instant());
        }
        LOG.infov("Enabled stream for table {0} in region {1}: {2} ({3} shards)",
                tableName, region, streamArn, settings.shardCount());
        return sd;
    }

    /**
     * {@code now}, or the first millisecond after the table's newest stream when that is later: two streams can start
     * within one millisecond, and a clock can step back. Streams are listed newest first by the label this becomes.
     */
    private Instant afterEveryStreamOf(String tableArn, Instant now) {
        String prefix = tableArn + "/stream/";
        return history.keySet().stream()
                .filter(streamArn -> streamArn.startsWith(prefix))
                .max(Comparator.naturalOrder())
                .map(newest -> STREAM_LABEL_FORMAT.parse(newest.substring(prefix.length()), Instant::from).plusMillis(1))
                .filter(next -> next.isAfter(now))
                .orElse(now);
    }

    /**
     * Opens one shard per slot of {@code state}, each the child of the slot's closed shard if there is one. Their ids
     * are ones no earlier shard of the table had, so {@code previous} is the stream the table wrote to until now, or
     * null.
     */
    private void openShards(StreamState state, StreamDescription previous, Instant now) {
        StreamState previousState = previous == null ? null : states.get(previous.getStreamArn());
        int used = 0;
        if (previousState != null) {
            synchronized (previousState) {
                used = previousState.lastGeneration;
            }
        }
        synchronized (state) {
            int generation = Math.max(used, state.lastGeneration) + 1;
            for (int slot = 0; slot < settings.shardCount(); slot++) {
                Shard closed = state.newestShard(slot);
                state.open(generation, slot, closed == null ? null : closed.id, now);
            }
            state.disabledAt = null;
        }
    }

    /**
     * Turns an earlier stream of the table back on and disables the current one, for the rollback of a stack update.
     * That rollback puts a trigger back with the stream ARN it had, so only this stream reaches it. A user cannot ask
     * for this: on AWS, a stream enabled again is a new stream. Returns null when the earlier stream is gone.
     */
    StreamDescription restoreStream(String tableArn, String streamArn) {
        dropExpiredStreams();
        StreamDescription current = streams.get(tableArn);
        StreamDescription earlier = history.get(streamArn);
        StreamState state = states.get(streamArn);
        if (current == null || earlier == null || state == null) {
            return null;
        }
        if (current == earlier && "ENABLED".equals(earlier.getStreamStatus())) {
            return earlier;
        }
        openShards(state, current, clock.instant());
        earlier.setStreamStatus("ENABLED");
        streams.put(tableArn, earlier);
        if (current != earlier) {
            disable(current, clock.instant());
        }
        LOG.infov("Restored stream {0}", streamArn);
        return earlier;
    }

    /**
     * Disabling a stream closes its open shards, as on AWS; what they hold is packed and stays readable. Returns when
     * the stream was first disabled, or null when the table has no stream.
     */
    public Instant disableStream(String tableArn) {
        return disableStream(tableArn, clock.instant());
    }

    private Instant disableStream(String tableArn, Instant at) {
        StreamDescription sd = streams.get(tableArn);
        return sd == null ? null : disable(sd, at);
    }

    private Instant disable(StreamDescription sd, Instant at) {
        sd.setStreamStatus("DISABLED");
        StreamState state = states.get(sd.getStreamArn());
        Instant disabledAt = at;
        if (state != null) {
            synchronized (state) {
                state.shards.stream().filter(Shard::open).toList().forEach(shard -> state.close(shard, at));
                if (state.disabledAt == null) {
                    state.disabledAt = at;
                }
                disabledAt = state.disabledAt;
                state.shards.forEach(shard -> shard.pack(objectMapper));
            }
        }
        LOG.infov("Disabled stream {0}", sd.getStreamArn());
        return disabledAt;
    }

    /** Emulator reset: drops every stream and its records. Sequence numbers stay monotonic. */
    public void clear() {
        streams.clear();
        history.clear();
        states.clear();
    }

    public void captureEvent(String eventName, JsonNode oldItem, JsonNode newItem,
                             TableDefinition table, String region) {
        captureEvent(eventName, oldItem, newItem, table, region, false);
    }

    /** {@code ttlDeletion} marks a removal made by the time to live sweep rather than by a caller. */
    public void captureEvent(String eventName, JsonNode oldItem, JsonNode newItem,
                             TableDefinition table, String region, boolean ttlDeletion) {
        StreamDescription sd = streams.get(table.getTableArn());
        while (sd != null && !append(sd, eventName, oldItem, newItem, table, region, ttlDeletion)) {
            StreamDescription latest = streams.get(table.getTableArn());
            // Closed since it was looked up: the change goes to the stream that took its place, if one did.
            sd = latest == sd ? null : latest;
        }
    }

    /** Adds a change to {@code sd}, or returns false when that stream is closed. */
    private boolean append(StreamDescription sd, String eventName, JsonNode oldItem, JsonNode newItem,
                           TableDefinition table, String region, boolean ttlDeletion) {
        if (!"ENABLED".equals(sd.getStreamStatus())) {
            return false;
        }

        JsonNode sourceItem = newItem != null ? newItem : oldItem;
        ObjectNode keys = DynamoDbKeyAttributes.of(sourceItem, table);

        String viewType = sd.getStreamViewType();
        JsonNode newImage = buildImage(newItem, viewType, true);
        JsonNode oldImage = buildImage(oldItem, viewType, false);

        DynamoDbStreamRecord record = new DynamoDbStreamRecord();
        record.setEventId(UUID.randomUUID().toString());
        record.setEventVersion("1.1");
        record.setEventName(eventName);
        record.setEventSource("aws:dynamodb");
        record.setAwsRegion(region);
        record.setKeys(keys);
        record.setNewImage(newImage);
        record.setOldImage(oldImage);
        record.setStreamViewType(viewType);
        record.setTtlDeletion(ttlDeletion);

        StreamState state = states.get(sd.getStreamArn());
        if (state == null) {
            return false;
        }
        int slot = slotOf(keys, table);
        synchronized (state) {
            Instant now = clock.instant();
            maintain(state, now);
            record.setApproximateCreationDateTime(now.getEpochSecond());
            Shard shard = state.openShard(slot);
            if (shard == null) {
                // Disabled since the status check above, which closed every shard.
                return false;
            }
            // Kept in order when the clock steps back, as AT_TIMESTAMP binary-searches them.
            shard.lastCreatedAtMillis = Math.max(shard.lastCreatedAtMillis, now.toEpochMilli());
            record.setCreatedAtMillis(shard.lastCreatedAtMillis);
            record.setSequenceNumber(sequence(state.counter.incrementAndGet()));
            shard.add(record);
            shard.lastSequence = record.getSequenceNumber();
            state.retained++;
            while (state.retained > settings.maxRecords()) {
                state.trimOldest();
            }
            return true;
        }
    }

    /**
     * The slot whose open shard takes an item's changes, from its partition key, so one item's changes always land
     * on one shard and stay in order.
     */
    private int slotOf(ObjectNode keys, TableDefinition table) {
        if (settings.shardCount() == 1) {
            return 0;
        }
        for (KeySchemaElement element : table.getKeySchema()) {
            if ("HASH".equals(element.getKeyType()) && keys.has(element.getAttributeName())) {
                return Math.floorMod(keys.get(element.getAttributeName()).toString().hashCode(),
                        settings.shardCount());
            }
        }
        return 0;
    }

    private JsonNode buildImage(JsonNode item, String viewType, boolean isNewImage) {
        if (item == null) {
            return null;
        }
        return switch (viewType) {
            case "KEYS_ONLY" -> null;
            case "NEW_IMAGE" -> isNewImage ? DynamoDbHeldItem.toKeep(item) : null;
            case "OLD_IMAGE" -> !isNewImage ? DynamoDbHeldItem.toKeep(item) : null;
            case "NEW_AND_OLD_IMAGES" -> DynamoDbHeldItem.toKeep(item);
            default -> null;
        };
    }

    /** With retention on, a stream goes 24 hours after it is disabled, when AWS has deleted its records. */
    private void dropExpiredStreams() {
        if (!settings.retention()) {
            return;
        }
        Instant disabledBefore = clock.instant().minus(RETENTION);
        for (StreamDescription sd : history.values()) {
            StreamState state = states.get(sd.getStreamArn());
            if (state == null) {
                continue;
            }
            boolean expired;
            synchronized (state) {
                expired = state.disabledAt != null && state.disabledAt.isBefore(disabledBefore);
            }
            if (expired) {
                history.remove(sd.getStreamArn());
                states.remove(sd.getStreamArn());
                sequenceCounters.remove(sd.getStreamArn());
                streams.values().remove(sd);
            }
        }
    }

    /** Newest first within a table, as AWS lists streams in descending ARN order. */
    public List<StreamDescription> listStreams(String tableNameFilter, String accountId, String region) {
        dropExpiredStreams();
        List<StreamDescription> result = new ArrayList<>();
        for (StreamDescription sd : history.values()) {
            if (tableNameFilter != null && !tableNameFilter.equals(sd.getTableName())) {
                continue;
            }
            AwsArnUtils.Arn streamArn = AwsArnUtils.parse(sd.getStreamArn());
            if (!accountId.equals(streamArn.accountId()) || !region.equals(streamArn.region())) {
                continue;
            }
            result.add(sd);
        }
        result.sort(Comparator.comparing(StreamDescription::getStreamArn).reversed());
        return result;
    }

    /** The stream {@code streamArn} names, a table's earlier streams and a deleted table's included, or null. */
    StreamDescription findStream(String streamArn) {
        dropExpiredStreams();
        return history.get(streamArn);
    }

    StreamDescription describeStream(String streamArn) {
        StreamDescription sd = findStream(streamArn);
        if (sd == null) {
            throw streamNotFound(streamArn);
        }
        return sd;
    }

    /** The stream's shards after {@code exclusiveStartShardId}, in shard ID order, a page of at most {@code limit}. */
    ShardsPage describeShards(String streamArn, String exclusiveStartShardId, Integer limit) {
        describeStream(streamArn);
        StreamState state = states.get(streamArn);
        if (state == null) {
            return new ShardsPage(List.of(), null);
        }
        requirePositiveLimit(limit);
        int pageSize = limit == null ? MAX_SHARDS_PER_PAGE : Math.min(limit, MAX_SHARDS_PER_PAGE);
        List<ShardDescription> page = new ArrayList<>();
        boolean more = false;
        synchronized (state) {
            maintain(state, clock.instant());
            for (Shard shard : state.shards) {
                if (exclusiveStartShardId != null && shard.id.compareTo(exclusiveStartShardId) <= 0) {
                    continue;
                }
                if (page.size() == pageSize) {
                    more = true;
                    break;
                }
                page.add(new ShardDescription(shard.id, shard.parentId, shard.startingSequenceNumber,
                        shard.endingSequenceNumber));
            }
        }
        return new ShardsPage(List.copyOf(page), more ? page.get(page.size() - 1).shardId() : null);
    }

    /**
     * Refuses a GetShardIterator request whose iterator type does not fit its sequence number or timestamp, as AWS
     * does before it looks for the stream.
     */
    void requireIteratorRequest(String iteratorType, String sequenceNumber, Instant timestamp) {
        switch (iteratorType) {
            case "AT_SEQUENCE_NUMBER", "AFTER_SEQUENCE_NUMBER" -> {
                if (sequenceNumber == null) {
                    throw invalidParameter("SequenceNumber cannot be null");
                }
                if (timestamp != null) {
                    throw invalidParameter("Timestamp should not be passed for this iterator type");
                }
            }
            case "AT_TIMESTAMP" -> {
                if (timestamp == null || timestamp.toEpochMilli() <= 0) {
                    throw invalidParameter("Valid timestamp must be provided when the iterator type is AT_TIMESTAMP");
                }
                if (sequenceNumber != null) {
                    throw invalidParameter("SequenceNumber should not be passed for this iterator type");
                }
                if (timestamp.isAfter(clock.instant().plus(TIMESTAMP_FUTURE_TOLERANCE))) {
                    throw invalidParameter("Timestamp parameter cannot be greater than the current timestamp");
                }
            }
            default -> {
                if (timestamp != null) {
                    throw invalidParameter("Timestamp should not be passed for this iterator type");
                }
            }
        }
    }

    private static AwsException invalidParameter(String detail) {
        return new AwsException("ValidationException", "One or more parameter values were invalid: " + detail, 400);
    }

    String getShardIterator(String streamArn, String shardId,
                            String iteratorType, String sequenceNumber) {
        return issueIterator(streamArn, shardId, (state, shard) -> switch (iteratorType) {
            case "TRIM_HORIZON", "LATEST" -> {
                if (sequenceNumber != null) {
                    throw invalidParameter("SequenceNumber should not be passed for this iterator type");
                }
                yield "LATEST".equals(iteratorType) ? latest(shard) : oldest(shard);
            }
            default -> {
                if (settings.retention()) {
                    requireHeld(state, shard, sequenceNumber);
                }
                yield new Cursor(sequenceNumber, "AT_SEQUENCE_NUMBER".equals(iteratorType));
            }
        });
    }

    /**
     * An iterator at the first record written at or after {@code timestamp}, compared to the millisecond. With none
     * yet, AWS starts at the shard's tip, so a record written later but before {@code timestamp} is read too.
     */
    String getShardIteratorAt(String streamArn, String shardId, Instant timestamp) {
        long millis = timestamp.toEpochMilli();
        return issueIterator(streamArn, shardId, (state, shard) -> {
            int index = shard.records.firstIndexWhere(record -> record.getCreatedAtMillis() >= millis);
            return index == shard.records.size()
                    ? latest(shard) : new Cursor(shard.records.get(index).getSequenceNumber(), true);
        });
    }

    /** An iterator where {@code start} puts it in the shard, called under the stream's monitor. */
    private String issueIterator(String streamArn, String shardId, BiFunction<StreamState, Shard, Cursor> start) {
        dropExpiredStreams();
        StreamDescription sd = history.get(streamArn);
        if (sd == null || !"ENABLED".equals(sd.getStreamStatus()) && !"DISABLED".equals(sd.getStreamStatus())) {
            throw streamDoesNotExist();
        }
        StreamState state = states.get(streamArn);
        if (state == null) {
            throw shardNotFound();
        }
        Instant now = clock.instant();
        Cursor cursor;
        synchronized (state) {
            maintain(state, now);
            Shard shard = state.find(shardId);
            if (shard == null) {
                throw shardNotFound();
            }
            cursor = start.apply(state, shard);
        }
        return encodeIterator(new IteratorToken(streamArn, shardId, cursor, now));
    }

    private static Cursor oldest(Shard shard) {
        return shard.records.isEmpty()
                ? shard.afterTrimmed() : new Cursor(shard.records.getFirst().getSequenceNumber(), true);
    }

    private static Cursor latest(Shard shard) {
        return shard.records.isEmpty()
                ? shard.afterTrimmed() : new Cursor(shard.records.getLast().getSequenceNumber(), false);
    }

    /**
     * Refuses a sequence number the shard never held, as AWS does with ValidationException, and one it held but has
     * trimmed, with TrimmedDataAccessException. A sequence number at or below the shard's trim point cannot be told
     * apart from another shard's, so it is taken as trimmed. A shard's starting sequence number is no exception: the
     * first shards of a stream all start at the same one, and only the shard whose record it is holds it.
     */
    private static void requireHeld(StreamState state, Shard shard, String sequenceNumber) {
        BigInteger requested;
        try {
            requested = new BigInteger(sequenceNumber);
        } catch (NumberFormatException e) {
            throw invalidSequenceNumber();
        }
        if (requested.compareTo(new BigInteger(shard.startingSequenceNumber)) < 0
                || requested.compareTo(BigInteger.valueOf(state.counter.get())) > 0
                || (!shard.open() && requested.compareTo(new BigInteger(shard.endingSequenceNumber)) > 0)) {
            throw invalidSequenceNumber();
        }
        if (shard.trimmedThrough != null && requested.compareTo(new BigInteger(shard.trimmedThrough)) <= 0) {
            throw trimmed();
        }
        int index = shard.records.firstIndexWhere(
                record -> new BigInteger(record.getSequenceNumber()).compareTo(requested) >= 0);
        if (index == shard.records.size()
                || new BigInteger(shard.records.get(index).getSequenceNumber()).compareTo(requested) != 0) {
            throw invalidSequenceNumber();
        }
    }

    GetRecordsResult getRecords(String shardIterator, Integer limit) {
        requirePositiveLimit(limit);
        IteratorToken iterator = decodeIterator(shardIterator);
        Instant now = clock.instant();
        if (settings.iteratorExpiry() && now.isAfter(iterator.issuedAt().plus(ITERATOR_LIFETIME))) {
            throw new AwsException("ExpiredIteratorException", "The provided iterator exceeds the maximum age allowed.",
                    400);
        }
        StreamState state = states.get(iterator.streamArn());
        if (state == null) {
            throw shardNotFound();
        }
        Cursor cursor = iterator.cursor();
        List<DynamoDbStreamRecord> page;
        Cursor next;
        boolean ended;
        synchronized (state) {
            maintain(state, now);
            Shard shard = state.find(iterator.shardId());
            if (shard == null) {
                throw shardNotFound();
            }
            if (shard.trimmedThrough != null) {
                int trimmedAgainstCursor = shard.trimmedThrough.compareTo(cursor.sequence());
                if (cursor.inclusive() ? trimmedAgainstCursor >= 0 : trimmedAgainstCursor > 0) {
                    throw trimmed();
                }
            }
            page = readFrom(shard.records, cursor, limit != null ? limit : 100);
            next = page.isEmpty() ? cursor : new Cursor(page.getLast().getSequenceNumber(), false);
            // A closed shard read to its end has no next iterator, which is how a reader learns it is done.
            ended = !shard.open() && page.isEmpty();
        }
        return new GetRecordsResult(page, ended ? null
                : encodeIterator(new IteratorToken(iterator.streamArn(), iterator.shardId(), next, now)));
    }

    /**
     * Up to {@code limit} of {@code records}, oldest first, from where {@code cursor} reads. Records are kept in
     * sequence order, so a binary search finds the first one without walking or copying the shard.
     */
    private static List<DynamoDbStreamRecord> readFrom(OrderedRecords<DynamoDbStreamRecord> records, Cursor cursor,
                                                       int limit) {
        int from = records.firstIndexWhere(record -> reads(cursor, record));
        return records.slice(from, from + Math.min(limit, records.size() - from));
    }

    /** Whether {@code record} is at or past where {@code cursor} reads from. */
    private static boolean reads(Cursor cursor, DynamoDbStreamRecord record) {
        int againstCursor = record.getSequenceNumber().compareTo(cursor.sequence());
        return cursor.inclusive() ? againstCursor >= 0 : againstCursor > 0;
    }

    /**
     * Whether a record written at {@code createdSeconds}, epoch seconds, is past the 24 hours a stream keeps a record at
     * {@code now}: AWS has trimmed it by then, and so does Floci with retention on.
     */
    public static boolean pastRetention(long createdSeconds, Instant now) {
        return createdSeconds < now.minus(RETENTION).getEpochSecond();
    }

    /**
     * How many records at the head of a batch, stream records or the events made from them, have an
     * {@code ApproximateCreationDateTime}, in epoch seconds, that {@code old} accepts. A shard's records come in the
     * order they were written, so the old ones lead the batch; a record without a creation time ends the count.
     */
    public static int leadingRecordsWritten(List<JsonNode> records, LongPredicate old) {
        int count = 0;
        for (JsonNode record : records) {
            long created = JsonNodes.asLong(record.path("dynamodb").path("ApproximateCreationDateTime"), 0L);
            if (created <= 0 || !old.test(created)) {
                break;
            }
            count++;
        }
        return count;
    }

    /**
     * Applies the passage of time to a stream: with retention on, records past 24 hours are trimmed and shards closed
     * longer ago are dropped; with a rollover, each open shard that has been open that long closes and a child takes
     * its keys. Done on every use of the stream rather than on a timer, so it costs nothing while idle. A closed shard
     * that holds no records is dropped once the shard that replaced it has closed too: nothing is left to read in it,
     * and a reader has had a whole rollover to reach its end. That keeps an idle stream at two generations of shards,
     * and a busy one at the shards that still hold records.
     */
    private void maintain(StreamState state, Instant now) {
        if (settings.retention()) {
            for (Shard shard : state.shards) {
                state.trimFirst(shard, shard.records.leadingWhere(
                        record -> pastRetention(record.getApproximateCreationDateTime(), now)));
            }
            Instant closedBefore = now.minus(RETENTION);
            state.shards.removeIf(shard -> {
                boolean expired = !shard.open() && shard.closedAt.isBefore(closedBefore);
                if (expired) {
                    state.retained -= shard.records.size();
                }
                return expired;
            });
        }
        if (settings.shardRollover() != null) {
            for (int i = 0, existing = state.shards.size(); i < existing; i++) {
                Shard shard = state.shards.get(i);
                if (shard.open() && !now.isBefore(shard.openedAt.plus(settings.shardRollover()))) {
                    state.close(shard, now);
                    state.open(shard.generation + 1, shard.slot, shard.id, now);
                }
            }
        }
        state.shards.removeIf(shard -> !shard.open() && shard.records.isEmpty() && shard.replacementClosed);
    }

    private String encodeIterator(IteratorToken iterator) {
        String raw = iterator.streamArn() + "|" + iterator.shardId() + "|" + iterator.cursor().sequence() + "|"
                + iterator.cursor().inclusive() + "|" + iterator.issuedAt().toEpochMilli();
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** The stream an iterator reads, rejecting a malformed iterator as GetRecords does. */
    String streamArnOf(String shardIterator) {
        return decodeIterator(shardIterator).streamArn();
    }

    /** Fields are read from the right, so the stream ARN keeps whatever it holds. */
    private IteratorToken decodeIterator(String token) {
        String raw;
        try {
            raw = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalidIterator();
        }
        String[] fields = new String[5];
        int end = raw.length();
        for (int field = 4; field > 0; field--) {
            int pipe = raw.lastIndexOf('|', end - 1);
            if (pipe < 0) {
                throw invalidIterator();
            }
            fields[field] = raw.substring(pipe + 1, end);
            end = pipe;
        }
        fields[0] = raw.substring(0, end);
        if (fields[0].isEmpty() || fields[1].isEmpty() || fields[2].isEmpty()
                || !("true".equals(fields[3]) || "false".equals(fields[3]))) {
            throw invalidIterator();
        }
        try {
            return new IteratorToken(fields[0], fields[1], new Cursor(fields[2], Boolean.parseBoolean(fields[3])),
                    Instant.ofEpochMilli(Long.parseLong(fields[4])));
        } catch (NumberFormatException e) {
            throw invalidIterator();
        }
    }

    private AtomicLong counter(String streamArn) {
        return sequenceCounters.computeIfAbsent(streamArn, ignored -> new AtomicLong());
    }

    /** Generation 1, slot 0 is {@code shardId-0000000001-00000000001}; IDs sort in generation, then slot, order. */
    private static String shardId(int generation, int slot) {
        return String.format("shardId-%010d-%011d", generation, slot + 1);
    }

    private static String sequence(long value) {
        return String.format("%021d", value);
    }

    /** {@code Limit} of DescribeStream and GetRecords is at least 1; AWS refuses less before reading anything. */
    private static void requirePositiveLimit(Integer limit) {
        if (limit != null && limit < 1) {
            throw new AwsException("ValidationException", "1 validation error detected: Value at 'limit' failed to "
                    + "satisfy constraint: Member must have value greater than or equal to 1", 400);
        }
    }

    /** How DescribeStream answers a stream it does not know. */
    static AwsException streamNotFound(String streamArn) {
        return new AwsException("ResourceNotFoundException",
                "Requested resource not found: Stream: " + streamArn + " not found", 400);
    }

    /** How GetShardIterator answers a stream it does not know. */
    static AwsException streamDoesNotExist() {
        return new AwsException("ResourceNotFoundException", "Requested resource not found: Stream does not exist",
                400);
    }

    private static AwsException shardNotFound() {
        return new AwsException("ResourceNotFoundException", "Requested resource not found: Shard does not exist", 400);
    }

    private static AwsException trimmed() {
        return new AwsException("TrimmedDataAccessException", "The data you are trying to access has been trimmed.", 400);
    }

    private static AwsException invalidSequenceNumber() {
        return new AwsException("ValidationException", "Invalid SequenceNumber for the shard", 400);
    }

    private static AwsException invalidIterator() {
        return new AwsException("ValidationException", "Invalid shard iterator", 400);
    }

    /** A stream's shards, oldest first, and the records they keep. Guarded by its own monitor. */
    private static final class StreamState {
        final List<Shard> shards = new ArrayList<>();
        final AtomicLong counter;
        /** Records kept across every shard, held to {@link Settings#maxRecords()}. */
        int retained;
        int lastGeneration;
        Instant disabledAt;

        StreamState(AtomicLong counter) {
            this.counter = counter;
        }

        void open(int generation, int slot, String parentId, Instant now) {
            shards.add(new Shard(generation, slot, parentId, sequence(counter.get() + 1), now));
            lastGeneration = Math.max(lastGeneration, generation);
        }

        Shard find(String shardId) {
            for (Shard shard : shards) {
                if (shard.id.equals(shardId)) {
                    return shard;
                }
            }
            return null;
        }

        /** Closes {@code shard} and tells its parent, which no reader needs once it is empty and this has closed. */
        void close(Shard shard, Instant now) {
            shard.close(now);
            Shard parent = shard.parentId == null ? null : find(shard.parentId);
            if (parent != null) {
                parent.replacementClosed = true;
            }
        }

        Shard openShard(int slot) {
            for (Shard shard : shards) {
                if (shard.slot == slot && shard.open()) {
                    return shard;
                }
            }
            return null;
        }

        Shard newestShard(int slot) {
            for (Shard shard : shards.reversed()) {
                if (shard.slot == slot) {
                    return shard;
                }
            }
            return null;
        }

        /** Trims the stream's oldest record, whichever shard holds it. */
        void trimOldest() {
            Shard oldest = null;
            for (Shard shard : shards) {
                if (!shard.records.isEmpty() && (oldest == null || shard.records.getFirst().getSequenceNumber()
                        .compareTo(oldest.records.getFirst().getSequenceNumber()) < 0)) {
                    oldest = shard;
                }
            }
            if (oldest != null) {
                trimFirst(oldest, 1);
            }
        }

        void trimFirst(Shard shard, int count) {
            if (count == 0) {
                return;
            }
            shard.trimmedThrough = shard.records.get(count - 1).getSequenceNumber();
            shard.records.removeFirst(count);
            retained -= count;
        }
    }

    private static final class Shard {
        final String id;
        final String parentId;
        final int generation;
        final int slot;
        final String startingSequenceNumber;
        final Instant openedAt;
        /** Takes new records. Null once the stream is disabled, when {@link #records} is packed. */
        private RingBuffer<DynamoDbStreamRecord> tail = new RingBuffer<>();
        OrderedRecords<DynamoDbStreamRecord> records = tail;
        /** The sequence number of the newest record ever added, or null. */
        String lastSequence;
        long lastCreatedAtMillis;
        /** The sequence number of the newest record trimmed away, or null: a cursor at or before it lost records. */
        String trimmedThrough;
        String endingSequenceNumber;
        Instant closedAt;
        /** Whether the child shard that took this one's keys has closed in turn. */
        boolean replacementClosed;

        Shard(int generation, int slot, String parentId, String startingSequenceNumber, Instant openedAt) {
            this.id = shardId(generation, slot);
            this.parentId = parentId;
            this.generation = generation;
            this.slot = slot;
            this.startingSequenceNumber = startingSequenceNumber;
            this.openedAt = openedAt;
        }

        boolean open() {
            return closedAt == null;
        }

        void add(DynamoDbStreamRecord record) {
            tail.addLast(record);
        }

        /** Compresses the records of a shard nothing is written to any more. */
        void pack(ObjectMapper mapper) {
            if (tail != null) {
                records = new PackedStreamRecords(tail, mapper);
                tail = null;
            }
        }

        void close(Instant now) {
            closedAt = now;
            endingSequenceNumber = lastSequence != null ? lastSequence : startingSequenceNumber;
        }

        /** Where TRIM_HORIZON and LATEST read an empty shard: after anything it trimmed, so no trim is reported. */
        Cursor afterTrimmed() {
            return new Cursor(trimmedThrough != null ? trimmedThrough : ZERO_SEQUENCE_NUMBER, false);
        }
    }
}
