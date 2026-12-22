package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.Totp;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.DynamoDbCapacityQuotas.Capacity;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.GsiThroughputUpdate;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.ConditionalCheckFailedException;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.ExportDescription;
import io.floci.aws.services.dynamodb.model.ExportSummary;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ImportSummary;
import io.floci.aws.services.dynamodb.model.ImportTableDescription;
import io.floci.aws.services.dynamodb.model.IncrementalExportSpecification;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.StreamDescription;
import io.floci.aws.services.dynamodb.model.StreamResourcePolicy;
import io.floci.aws.services.dynamodb.model.TableBackup;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.services.dynamodb.DynamoDbTimestamps.epochSeconds;
import static io.floci.aws.services.dynamodb.DynamoDbTimestamps.instantOf;

@ApplicationScoped
public class DynamoDbService {

    static final String RESOURCE_IN_USE = "Attempt to change a resource which is still in use: ";

    private static final String LOCAL_REPLICA_UPDATE_ERROR =
            "Cannot add, delete, or update the local region through ReplicaUpdates. "
                    + "Use CreateTable, DeleteTable, or UpdateTable as required.";

    private static final Logger LOG = Logger.getLogger(DynamoDbService.class);

    /**
     * View type applied when a stream is requested without an explicit StreamViewType.
     *
     * <p>Not an AWS default: the CloudFormation schema marks StreamViewType required inside
     * StreamSpecification, and the DynamoDB API documents no default either.
     * {@link NativeDynamoDbTableService} applies the same fallback on CreateTable/UpdateTable, so
     * an under-specified template gets a working stream instead of a rejection, and every entry
     * point agrees.
     */
    static final String DEFAULT_STREAM_VIEW_TYPE = "NEW_AND_OLD_IMAGES";

    private final StorageBackend<String, TableDefinition> tableStore;
    private final StripedLocks tableControlLocks = new StripedLocks(256);
    private final StripedLocks exportTokenLocks = new StripedLocks(256);
    private final StorageBackend<String, Map<String, JsonNode>> itemStore;
    private final StorageBackend<String, ExportDescription> exportStore;
    private final StorageBackend<String, ImportTableDescription> importStore;
    private final StorageBackend<String, TableBackup> backupStore;
    private final DynamoDbPointInTimeRecovery pointInTimeRecovery;
    private final Clock clock;
    private final Executor exportExecutor;
    // Items stored per table: storageKey -> Map<itemKey, item>
    // itemKey is "pk" or "pk#sk" depending on table schema
    private final ConcurrentHashMap<String, ConcurrentSkipListMap<String, JsonNode>> itemsByTable = new ConcurrentHashMap<>();

    // transactWriteItems relies on the re-entrancy of these locks so the inner put/update/delete
    // calls do not deadlock after the outer transaction already took each participant's lock.
    private final DynamoDbItemLocks itemLocks = new DynamoDbItemLocks();
    // Held from an account quota check until the capacity it allowed is stored.
    private final Object capacityLock = new Object();
    // ClientRequestToken idempotency for TransactWriteItems. AWS retains tokens for
    // ~10 minutes; floci uses the same window. The cache entry stores a fingerprint of
    // the transaction so a replay with the same token but different parameters can be
    // rejected with IdempotentParameterMismatchException.
    private final ConcurrentHashMap<String, IdempotencyEntry> txIdempotency = new ConcurrentHashMap<>();
    private static final long TX_IDEMPOTENCY_TTL_NANOS = Duration.ofMinutes(10).toNanos();

    private static final int MAX_MULTI_ATTRIBUTE_KEY_PART_SIZE = 4;

    private static final int MAX_VECTOR_INDEXES_PER_TABLE = 5;
    private static final int MAX_VECTOR_DIMENSIONS = 4096;
    private static final int MIN_VECTOR_INDEX_NAME_LENGTH = 3;
    // The order AWS prints the enum constraint in.
    static final List<String> BILLING_MODES = List.of("PROVISIONED", "PAY_PER_REQUEST");
    // The order AWS prints the enum constraint in, which is neither alphabetical nor the order
    // the API reference lists.
    private static final List<String> VECTOR_DISTANCE_FUNCTIONS = List.of(
            DynamoDbVectorScoring.DOT_PRODUCT,
            DynamoDbVectorScoring.COSINE,
            DynamoDbVectorScoring.EUCLIDEAN);

    /**
     * A vector index a request adds, with the request-model path AWS reports its per-member
     * constraints under.
     *
     * <p>CreateTable and UpdateTable name different members, and an UpdateTable create shares the
     * {@code VectorIndexUpdates} array with the deletes beside it, so only the caller that read
     * the request can build the path.
     */
    public record VectorIndexCreate(VectorIndex index, String memberPath) {}

    private record IdempotencyEntry(String requestHash, long insertedAtNanos,
                                    CompletableFuture<Map<String, DynamoDbWriteCapacity.Cost>> replayCapacity) {}
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private DynamoDbStreamService streamService;
    private KinesisStreamingForwarder kinesisForwarder;
    private S3Service s3Service;
    private DynamoDbTransactionConflicts transactionConflicts = DynamoDbTransactionConflicts.OFF;
    private boolean unknownRegionsAllowed;
    private final long ttlChangeIntervalMs;
    private final int vectorIndexAllocationSeconds;
    private final int vectorIndexBackfillSeconds;
    private final Map<String, PendingWindow> pendingWindows = new ConcurrentHashMap<>();
    // Guarded by the pendingWindows monitor.
    private final List<PendingWindow> suspendedWindows = new ArrayList<>();
    // Guarded by the pendingWindows monitor.
    private boolean windowsSuspended;
    private final TableStateWindows tableStateWindows;

    /**
     * The milliseconds the API keeps a table CREATING, DELETING and UPDATING, keeps an index it adds in
     * allocation and then backfilling, and the timer that ends them.
     */
    record TableStateWindows(long creatingMs, long deletingMs, long updatingMs, long gsiAllocationMs,
                             long gsiBackfillMs, WindowTimer timer) {
        static final TableStateWindows NONE = new TableStateWindows(0, 0, 0);

        TableStateWindows(long creatingMs, long deletingMs, long updatingMs) {
            this(creatingMs, deletingMs, updatingMs, WindowTimer.DELAYED);
        }

        TableStateWindows(long creatingMs, long deletingMs, long updatingMs, WindowTimer timer) {
            this(creatingMs, deletingMs, updatingMs, 0, 0, timer);
        }
    }

    /** Runs a table state transition once its window is over. */
    @FunctionalInterface
    interface WindowTimer {
        WindowTimer DELAYED = (delayMs, task) -> CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS,
                command -> Thread.ofVirtual().start(command)).execute(task);

        void schedule(long delayMs, Runnable task);
    }

    static final long MAX_DYNAMODB_LIST_INDEX = 4_294_967_294L;

    @Inject
    public DynamoDbService(StorageFactory storageFactory, RegionResolver regionResolver,
                           DynamoDbStreamService streamService,
                           KinesisStreamingForwarder kinesisForwarder,
                           S3Service s3Service,
                           ObjectMapper objectMapper,
                           EmulatorConfig config) {
        this(storageFactory.create("dynamodb", "dynamodb-tables.json",
                new TypeReference<Map<String, TableDefinition>>() {}),
             itemStore(storageFactory, config),
             storageFactory.create("dynamodb", "dynamodb-exports.json",
                new TypeReference<Map<String, ExportDescription>>() {}),
             storageFactory.create("dynamodb", "dynamodb-imports.json",
                new TypeReference<Map<String, ImportTableDescription>>() {}),
             storageFactory.create("dynamodb", "dynamodb-backups.json",
                new TypeReference<Map<String, TableBackup>>() {}),
             storageFactory.create("dynamodb", "dynamodb-point-in-time.json",
                new TypeReference<Map<String, PointInTimeChange>>() {}),
             regionResolver, streamService, kinesisForwarder, s3Service, objectMapper,
             config.services().dynamodb().vectorIndexAllocationSeconds(),
             config.services().dynamodb().vectorIndexBackfillSeconds(),
             config.services().dynamodb().latestRestorableLagSeconds(), Clock.systemUTC(),
             command -> Thread.ofVirtual().start(command),
             new TableStateWindows(config.services().dynamodb().tableCreatingMs(),
                config.services().dynamodb().tableDeletingMs(),
                config.services().dynamodb().tableUpdatingMs(),
                config.services().dynamodb().gsiAllocationMs(),
                config.services().dynamodb().gsiBackfillMs(),
                WindowTimer.DELAYED),
             config.services().dynamodb().ttlChangeIntervalMs());
        this.transactionConflicts = DynamoDbTransactionConflicts.of(
                config.services().dynamodb().transactionConflictsEnabled());
        this.unknownRegionsAllowed = config.partitions().allowUnknownRegions();
    }

    /** Package-private for tests: the transaction conflict emulation this service applies. */
    void useTransactionConflicts(DynamoDbTransactionConflicts transactionConflicts) {
        this.transactionConflicts = transactionConflicts;
    }

    void allowUnknownRegions(boolean allowed) {
        this.unknownRegionsAllowed = allowed;
    }

    /** The item store the configured {@code item-layout} selects; package-private for tests. */
    static StorageBackend<String, Map<String, JsonNode>> itemStore(StorageFactory storageFactory,
                                                                  EmulatorConfig config) {
        TypeReference<Map<String, Map<String, JsonNode>>> type = new TypeReference<>() {};
        String layout = Objects.requireNonNullElse(config.storage().services().dynamodb().itemLayout(), "single-file");
        return switch (layout) {
            case "single-file" -> storageFactory.create("dynamodb", "dynamodb-items.json", type);
            case "per-table" -> storageFactory.createPartitioned("dynamodb", "dynamodb-items.json", type,
                    JsonNode.class, config.storage().services().dynamodb().itemShards());
            default -> throw new IllegalArgumentException(
                    "Unknown floci.storage.services.dynamodb.item-layout: " + layout);
        };
    }

    /** Package-private constructor for testing. */
    DynamoDbService(StorageBackend<String, TableDefinition> tableStore) {
        this(tableStore, null, null, null, new RegionResolver("us-east-1", "000000000000"), null, null, null, null); // partition-literal: test-shaped constructor default
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore, RegionResolver regionResolver) {
        this(tableStore, null, null, null, regionResolver, null, null, null, null);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    RegionResolver regionResolver) {
        this(tableStore, itemStore, null, null, regionResolver, null, null, null, null);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder) {
        this(tableStore, itemStore, null, null, regionResolver, streamService, kinesisForwarder, null, null);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    TableStateWindows tableStateWindows) {
        this(tableStore, itemStore, null, null, new InMemoryStorage<>(), new InMemoryStorage<>(), regionResolver,
             streamService, kinesisForwarder, null, null, 0, 0, 0, Clock.systemUTC(),
             command -> Thread.ofVirtual().start(command), tableStateWindows, 0);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    StorageBackend<String, ExportDescription> exportStore,
                    StorageBackend<String, ImportTableDescription> importStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    S3Service s3Service,
                    ObjectMapper objectMapper) {
        this(tableStore, itemStore, exportStore, importStore, regionResolver, streamService,
             kinesisForwarder, s3Service, objectMapper, 0, 0);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    StorageBackend<String, ExportDescription> exportStore,
                    StorageBackend<String, ImportTableDescription> importStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    S3Service s3Service,
                    ObjectMapper objectMapper,
                    int vectorIndexAllocationSeconds,
                    int vectorIndexBackfillSeconds) {
        this(tableStore, itemStore, exportStore, importStore, new InMemoryStorage<>(), regionResolver,
             streamService, kinesisForwarder, s3Service, objectMapper,
             vectorIndexAllocationSeconds, vectorIndexBackfillSeconds);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    StorageBackend<String, ExportDescription> exportStore,
                    StorageBackend<String, ImportTableDescription> importStore,
                    StorageBackend<String, TableBackup> backupStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    S3Service s3Service,
                    ObjectMapper objectMapper,
                    int vectorIndexAllocationSeconds,
                    int vectorIndexBackfillSeconds) {
        this(tableStore, itemStore, exportStore, importStore, backupStore, new InMemoryStorage<>(), regionResolver,
             streamService, kinesisForwarder, s3Service, objectMapper,
             vectorIndexAllocationSeconds, vectorIndexBackfillSeconds, 0, Clock.systemUTC());
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    StorageBackend<String, ExportDescription> exportStore,
                    StorageBackend<String, ImportTableDescription> importStore,
                    StorageBackend<String, TableBackup> backupStore,
                    StorageBackend<String, PointInTimeChange> pointInTimeStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    S3Service s3Service,
                    ObjectMapper objectMapper,
                    int vectorIndexAllocationSeconds,
                    int vectorIndexBackfillSeconds,
                    int latestRestorableLagSeconds,
                    Clock clock) {
        this(tableStore, itemStore, exportStore, importStore, backupStore, pointInTimeStore, regionResolver,
             streamService, kinesisForwarder, s3Service, objectMapper, vectorIndexAllocationSeconds,
             vectorIndexBackfillSeconds, latestRestorableLagSeconds, clock, command -> Thread.ofVirtual().start(command),
             TableStateWindows.NONE, 0);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    StorageBackend<String, ExportDescription> exportStore,
                    StorageBackend<String, ImportTableDescription> importStore,
                    StorageBackend<String, TableBackup> backupStore,
                    StorageBackend<String, PointInTimeChange> pointInTimeStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    S3Service s3Service,
                    ObjectMapper objectMapper,
                    int vectorIndexAllocationSeconds,
                    int vectorIndexBackfillSeconds,
                    int latestRestorableLagSeconds,
                    Clock clock,
                    Executor exportExecutor) {
        this(tableStore, itemStore, exportStore, importStore, backupStore, pointInTimeStore, regionResolver,
             streamService, kinesisForwarder, s3Service, objectMapper, vectorIndexAllocationSeconds,
             vectorIndexBackfillSeconds, latestRestorableLagSeconds, clock, exportExecutor, TableStateWindows.NONE, 0);
    }

    DynamoDbService(StorageBackend<String, TableDefinition> tableStore,
                    StorageBackend<String, Map<String, JsonNode>> itemStore,
                    StorageBackend<String, ExportDescription> exportStore,
                    StorageBackend<String, ImportTableDescription> importStore,
                    StorageBackend<String, TableBackup> backupStore,
                    StorageBackend<String, PointInTimeChange> pointInTimeStore,
                    RegionResolver regionResolver,
                    DynamoDbStreamService streamService,
                    KinesisStreamingForwarder kinesisForwarder,
                    S3Service s3Service,
                    ObjectMapper objectMapper,
                    int vectorIndexAllocationSeconds,
                    int vectorIndexBackfillSeconds,
                    int latestRestorableLagSeconds,
                    Clock clock,
                    Executor exportExecutor,
                    TableStateWindows tableStateWindows,
                    long ttlChangeIntervalMs) {
        this.tableStateWindows = tableStateWindows;
        this.ttlChangeIntervalMs = ttlChangeIntervalMs;
        this.tableStore = tableStore;
        this.itemStore = itemStore;
        this.exportStore = exportStore;
        this.importStore = importStore;
        this.backupStore = backupStore;
        this.pointInTimeRecovery = new DynamoDbPointInTimeRecovery(pointInTimeStore, regionResolver.getAccountId(),
                Duration.ofSeconds(latestRestorableLagSeconds), clock);
        this.clock = clock;
        this.exportExecutor = exportExecutor;
        this.regionResolver = regionResolver;
        this.streamService = streamService;
        this.kinesisForwarder = kinesisForwarder;
        this.s3Service = s3Service;
        this.objectMapper = objectMapper != null ? objectMapper : JacksonConfig.jsonMapper();
        this.vectorIndexAllocationSeconds = vectorIndexAllocationSeconds;
        this.vectorIndexBackfillSeconds = vectorIndexBackfillSeconds;
        Map<String, TableDefinition> persistedTables = persistedTablesByScopedKey();
        loadPersistedItems(persistedTables);
        rekeyPointInTimeChanges(persistedTables);
        recoverInterruptedJobs();
    }

    /** For tests: the token the pending window of a table holds, or null. */
    Object pendingWindowToken(String tableName, String region) {
        return pendingWindows.get(scopedItemsKey(regionKey(region, canonicalTableName(region, tableName))));
    }

    /** For tests: the number of pending windows. */
    int pendingWindowCount() {
        return pendingWindows.size();
    }

    /** Emulator reset: drops the in-process item cache and idempotency tokens, and stream state. */
    public void clearProcessState() {
        pendingWindows.clear();
        itemsByTable.clear();
        transactionConflicts.clear();
        txIdempotency.clear();
        pointInTimeRecovery.clear();
        if (streamService != null) {
            streamService.clear();
        }
        if (kinesisForwarder != null) {
            kinesisForwarder.clear();
        }
    }

    /** Shutdown: ends Kinesis forwarding drains so none writes to Kinesis during the final storage flush. */
    public void stopKinesisForwarding() {
        if (kinesisForwarder != null) {
            kinesisForwarder.clear();
        }
    }

    private void rekeyPointInTimeChanges(Map<String, TableDefinition> persistedTables) {
        persistedTables.forEach((scopedKey, table) -> {
            ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(scopedKey);
            pointInTimeRecovery.rekey(scopedKey, items == null ? List.of() : items.values(),
                    item -> buildItemKeyFromNode(item, table.getPartitionKeyName(), table.getSortKeyName()),
                    item -> olderItemKey(item, table.getPartitionKeyName(), table.getSortKeyName()));
        });
    }

    private void loadPersistedItems(Map<String, TableDefinition> persistedTables) {
        if (itemStore == null) return;
        // No request scope at startup, so itemStore.keys() would only see the default account.
        // scanAllAccountsRaw() returns every account's items already in the "accountId/
        // region::tableName" key format itemsByTable expects.
        if (itemStore instanceof AccountAwareStorageBackend<Map<String, JsonNode>> aware) {
            aware.scanAllAccountsRaw().forEach((rawKey, items) -> {
                ConcurrentSkipListMap<String, JsonNode> rekeyed = rekeyPersistedItems(persistedTables.get(rawKey), items);
                itemsByTable.put(rawKey, rekeyed);
                int slash = rawKey.indexOf('/');
                if (aware.writesEntries() && slash > 0 && !rekeyed.keySet().equals(items.keySet())) {
                    // Entry writes address items by their current key, so a store still holding
                    // older keys would keep an item that is later deleted under its new one.
                    aware.putForAccount(rawKey.substring(0, slash), rawKey.substring(slash + 1),
                            new HashMap<>(rekeyed));
                }
            });
            return;
        }
        for (String key : itemStore.keys()) {
            String scopedKey = scopedItemsKey(key);
            itemStore.get(key).ifPresent(items -> itemsByTable.put(
                    scopedKey, rekeyPersistedItems(persistedTables.get(scopedKey), items)));
        }
    }

    private Map<String, TableDefinition> persistedTablesByScopedKey() {
        if (tableStore instanceof AccountAwareStorageBackend<TableDefinition> aware) {
            return aware.scanAllAccountsRaw();
        }
        Map<String, TableDefinition> persistedTables = new HashMap<>();
        for (String key : tableStore.keys()) {
            tableStore.get(key).ifPresent(table -> persistedTables.put(scopedItemsKey(key), table));
        }
        return persistedTables;
    }

    private ConcurrentSkipListMap<String, JsonNode> rekeyPersistedItems(
            TableDefinition table, Map<String, JsonNode> persistedItems) {
        if (table == null) {
            return new ConcurrentSkipListMap<>(persistedItems);
        }
        ConcurrentSkipListMap<String, JsonNode> rekeyedItems = new ConcurrentSkipListMap<>();
        for (JsonNode item : persistedItems.values()) {
            rekeyedItems.put(buildItemKeyFromNode(
                    item, table.getPartitionKeyName(), table.getSortKeyName()), item);
        }
        return rekeyedItems;
    }

    private Map<String, JsonNode> itemsForStorage(Map<String, JsonNode> items) {
        // Memory storage can retain the live concurrent map; durable stores still need a snapshot.
        if (itemStore instanceof InMemoryStorage<?, ?>
                || itemStore instanceof AccountAwareStorageBackend<?> aware && aware.isInMemory()) {
            return items;
        }
        return new HashMap<>(items);
    }

    private void persistItems(String storageKey) {
        if (itemStore == null) return;
        ConcurrentSkipListMap<String, JsonNode> items = currentItems(storageKey, false);
        if (items != null) {
            itemStore.put(storageKey, itemsForStorage(items));
        } else {
            itemStore.delete(storageKey);
        }
    }

    /**
     * Persists the current state of the given items of one table. A store that writes single map
     * entries gets only those items; any other store gets the whole table, as before.
     */
    private void persistItems(String storageKey, Collection<String> itemKeys) {
        AccountAwareStorageBackend<Map<String, JsonNode>> entryStore = entryWritingItemStore();
        if (entryStore == null) {
            persistItems(storageKey);
            return;
        }
        ConcurrentSkipListMap<String, JsonNode> items = currentItems(storageKey, false);
        if (items == null) {
            itemStore.delete(storageKey);
            return;
        }
        for (String itemKey : itemKeys) {
            JsonNode item = items.get(itemKey);
            if (item == null) {
                entryStore.removeEntry(storageKey, itemKey);
            } else {
                entryStore.putEntry(storageKey, itemKey, item);
            }
        }
    }

    private void persistItem(String storageKey, String itemKey) {
        persistItems(storageKey, List.of(itemKey));
    }

    /** Persists the given items of every table a multi-item write touched. */
    private void persistItems(Collection<String> storageKeys, Map<String, Set<String>> itemKeysByTable) {
        for (String storageKey : storageKeys) {
            persistItems(storageKey, itemKeysByTable.getOrDefault(storageKey, Set.of()));
        }
    }

    /** The item store when it persists one item at a time, otherwise {@code null}. */
    private AccountAwareStorageBackend<Map<String, JsonNode>> entryWritingItemStore() {
        if (itemStore instanceof AccountAwareStorageBackend<Map<String, JsonNode>> aware && aware.writesEntries()) {
            return aware;
        }
        return null;
    }

    public TableDefinition createTable(String tableName,
                                        List<KeySchemaElement> keySchema,
                                        List<AttributeDefinition> attributeDefinitions,
                                        Long readCapacity, Long writeCapacity, String region) {
        return createTable(tableName, keySchema, attributeDefinitions, readCapacity, writeCapacity,
                           List.of(), List.of(), region);
    }

    public TableDefinition createTable(String tableName,
                                        List<KeySchemaElement> keySchema,
                                        List<AttributeDefinition> attributeDefinitions,
                                        Long readCapacity, Long writeCapacity,
                                        List<GlobalSecondaryIndex> gsis, String region) {
        return createTable(tableName, keySchema, attributeDefinitions, readCapacity, writeCapacity,
                           gsis, List.of(), region);
    }

    public TableDefinition createTable(String tableName,
                                        List<KeySchemaElement> keySchema,
                                        List<AttributeDefinition> attributeDefinitions,
                                        Long readCapacity, Long writeCapacity,
                                        List<GlobalSecondaryIndex> gsis,
                                        List<LocalSecondaryIndex> lsis,
                                        String region) {
        return createTable(tableName, keySchema, attributeDefinitions, readCapacity, writeCapacity,
                           gsis, lsis, List.of(), null, region);
    }

    public TableDefinition createTable(String tableName,
                                        List<KeySchemaElement> keySchema,
                                        List<AttributeDefinition> attributeDefinitions,
                                        Long readCapacity, Long writeCapacity,
                                        List<GlobalSecondaryIndex> gsis,
                                        List<LocalSecondaryIndex> lsis,
                                        List<VectorIndexCreate> vectorIndexes,
                                        String billingMode,
                                        String region) {
        return createTable(tableName, keySchema, attributeDefinitions, readCapacity, writeCapacity,
                           gsis, lsis, vectorIndexes, billingMode, region, () -> { });
    }

    /** @param lastCheck runs after every other check, just before the table is stored */
    TableDefinition createTable(String tableName,
                                List<KeySchemaElement> keySchema,
                                List<AttributeDefinition> attributeDefinitions,
                                Long readCapacity, Long writeCapacity,
                                List<GlobalSecondaryIndex> gsis,
                                List<LocalSecondaryIndex> lsis,
                                List<VectorIndexCreate> vectorIndexes,
                                String billingMode,
                                String region,
                                Runnable lastCheck) {
        return createTable(tableName, keySchema, attributeDefinitions, readCapacity, writeCapacity,
                           gsis, lsis, vectorIndexes, billingMode, region, "ACTIVE", lastCheck);
    }

    /**
     * @param initialStatus the status the table is first stored with
     * @param lastCheck     runs after every other check, just before the table is stored
     */
    TableDefinition createTable(String tableName,
                                List<KeySchemaElement> keySchema,
                                List<AttributeDefinition> attributeDefinitions,
                                Long readCapacity, Long writeCapacity,
                                List<GlobalSecondaryIndex> gsis,
                                List<LocalSecondaryIndex> lsis,
                                List<VectorIndexCreate> vectorIndexes,
                                String billingMode,
                                String region,
                                String initialStatus,
                                Runnable lastCheck) {
        // Enforce at the service boundary: CreateTable persists its input as the
        // canonical table name and derives TableArn from it. An ARN-form input
        // would produce ARN-on-ARN TableArn values. Handler-layer rejection alone
        // would leave non-HTTP callers able to bypass the guard.
        DynamoDbTableNames.requireShortName(tableName);
        String storageKey = regionKey(region, tableName);
        if (tableStore.get(storageKey).isPresent()) {
            throw new AwsException("ResourceInUseException",
                    "Table already exists: " + tableName, 400);
        }

        if (keySchema == null || keySchema.isEmpty()) {
            throw new AwsException("ValidationException",
                    "No defined attribute for index key schema: hash or range", 400);
        }

        // Validate KeyType values
        for (int i = 0; i < keySchema.size(); i++) {
            String keyType = keySchema.get(i).getKeyType();
            if (!"HASH".equals(keyType) && !"RANGE".equals(keyType)) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + keyType
                        + "' at 'keySchema." + (i + 1) + ".member.keyType' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [HASH, RANGE]");
            }
        }

        // Validate keySchema size <= 2
        if (keySchema.size() > 2) {
            String repr = "[" + keySchema.stream()
                    .map(k -> "KeySchemaElement(attributeName=" + k.getAttributeName() + ", keyType=" + k.getKeyType() + ")")
                    .collect(Collectors.joining(", ")) + "]";
            throw SmithyValidationErrors.validationException(
                    "Value '" + repr + "' at 'keySchema' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 2");
        }

        // Validate no duplicate attribute names in keySchema
        Set<String> keySchemaAttrNames = new HashSet<>();
        for (KeySchemaElement k : keySchema) {
            if (!keySchemaAttrNames.add(k.getAttributeName())) {
                throw new AwsException("ValidationException",
                        "Invalid KeySchema: Some index key attribute have no definition", 400);
            }
        }

        // Validate AttributeType values
        if (attributeDefinitions != null) {
            for (int i = 0; i < attributeDefinitions.size(); i++) {
                String attrType = attributeDefinitions.get(i).getAttributeType();
                if (!"B".equals(attrType) && !"N".equals(attrType) && !"S".equals(attrType)) {
                    throw SmithyValidationErrors.validationException(
                            "Value '" + attrType
                            + "' at 'attributeDefinitions." + (i + 1) + ".member.attributeType' failed to satisfy constraint: "
                            + "Member must satisfy enum value set: [B, N, S]");
                }
            }
        }

        List<VectorIndexCreate> vectorIndexCreates = vectorIndexes != null ? vectorIndexes : List.of();
        validateVectorIndexMembers(vectorIndexCreates);
        validateVectorIndexes(vectorIndexCreates, List.of(), attributeDefinitions, billingMode);

        Set<String> referencedAttrs = new HashSet<>();
        keySchema.forEach(k -> referencedAttrs.add(k.getAttributeName()));
        if (gsis != null) {
            gsis.forEach(g -> g.getKeySchema().forEach(k -> referencedAttrs.add(k.getAttributeName())));
        }
        if (lsis != null) {
            lsis.forEach(l -> l.getKeySchema().forEach(k -> referencedAttrs.add(k.getAttributeName())));
        }
        // A SearchSchema attribute counts as used, so the unused-definition rejection below does
        // not fire for one that only a vector index reads.
        vectorIndexCreates.forEach(v -> referencedAttrs.addAll(v.index().getSearchSchemaAttributeNames()));
        Set<String> definedAttrs = attributeDefinitions == null
                ? Set.of()
                : attributeDefinitions.stream()
                        .map(AttributeDefinition::getAttributeName)
                        .collect(Collectors.toSet());
        if (!definedAttrs.containsAll(referencedAttrs)) {
            throw new AwsException("ValidationException",
                    "Invalid KeySchema: Some index key attribute have no definition", 400);
        }
        if (attributeDefinitions != null) {
            for (AttributeDefinition ad : attributeDefinitions) {
                if (!referencedAttrs.contains(ad.getAttributeName())) {
                    throw new AwsException("ValidationException",
                            "Invalid attribute: " + ad.getAttributeName()
                            + " is defined in AttributeDefinitions but is not used in any key schema", 400);
                }
            }
        }

        boolean tableHasSortKey = keySchema.stream().anyMatch(k -> "RANGE".equals(k.getKeyType()));
        if (lsis != null && !lsis.isEmpty() && !tableHasSortKey) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Table KeySchema does not have a range key, "
                    + "which is required when specifying a LocalSecondaryIndex", 400);
        }

        // Validate no duplicate index names
        Set<String> indexNames = new HashSet<>();
        if (gsis != null) {
            for (GlobalSecondaryIndex gsi : gsis) {
                if (!indexNames.add(gsi.getIndexName())) {
                    throw new AwsException("ValidationException",
                            "One or more parameter values were invalid: Duplicate index name: " + gsi.getIndexName(), 400);
                }
            }
        }
        if (lsis != null) {
            for (LocalSecondaryIndex lsi : lsis) {
                if (!indexNames.add(lsi.getIndexName())) {
                    throw new AwsException("ValidationException",
                            "One or more parameter values were invalid: Duplicate index name: " + lsi.getIndexName(), 400);
                }
            }
        }
        for (VectorIndexCreate create : vectorIndexCreates) {
            if (!indexNames.add(create.index().getIndexName())) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Duplicate index name: "
                        + create.index().getIndexName(), 400);
            }
        }

        TableDefinition table = new TableDefinition(tableName, keySchema, attributeDefinitions,
                regionResolver.buildArn("dynamodb", region, regionResolver.getAccountId(), "table/" + tableName));
        if ("PAY_PER_REQUEST".equals(billingMode)) {
            table.setBillingMode(billingMode);
            table.getProvisionedThroughput().setReadCapacityUnits(0L);
            table.getProvisionedThroughput().setWriteCapacityUnits(0L);
        } else if (readCapacity != null && writeCapacity != null) {
            table.getProvisionedThroughput().setReadCapacityUnits(readCapacity);
            table.getProvisionedThroughput().setWriteCapacityUnits(writeCapacity);
        }
        // Track warm throughput: on-demand uses fixed values, provisioned uses the capacity.
        ProvisionedThroughput tp = readCapacity != null && writeCapacity != null
                ? new ProvisionedThroughput(readCapacity, writeCapacity) : null;
        table.setWarmReadUnitsPerSecond(TableDefinition.defaultWarmReadUnits(billingMode, tp));
        table.setWarmWriteUnitsPerSecond(TableDefinition.defaultWarmWriteUnits(billingMode, tp));

        if (gsis != null && !gsis.isEmpty()) {
            for (GlobalSecondaryIndex gsi : gsis) {
                validateGsiKeySchemaArity(gsi);
                gsi.setIndexArn(table.getTableArn() + "/index/" + gsi.getIndexName());
            }
            table.setGlobalSecondaryIndexes(new ArrayList<>(gsis));
        }

        if (lsis != null && !lsis.isEmpty()) {
            String tablePk = table.getPartitionKeyName();
            for (LocalSecondaryIndex lsi : lsis) {
                String lsiPk = lsi.getPartitionKeyName();
                if (!tablePk.equals(lsiPk)) {
                    throw new AwsException("ValidationException",
                            "LocalSecondaryIndex partition key must match table partition key", 400);
                }
                if (lsi.getSortKeyNames().size() != 1) {
                    throw new AwsException("ValidationException",
                            "One or more parameter values were invalid: Local Secondary Index "
                            + lsi.getIndexName() + " must have a sort key consisting of exactly "
                            + "one scalar attribute", 400);
                }
                lsi.setIndexArn(table.getTableArn() + "/index/" + lsi.getIndexName());
            }
            table.setLocalSecondaryIndexes(new ArrayList<>(lsis));
        }

        // A new VectorIndex is already ACTIVE with no creation timestamp, which is what AWS
        // reports for one created with the table: Backfilling is never reported for it, and
        // only the UpdateTable path runs the two timed phases.
        if (!vectorIndexCreates.isEmpty()) {
            List<VectorIndex> created = new ArrayList<>();
            for (VectorIndexCreate create : vectorIndexCreates) {
                VectorIndex vectorIndex = create.index();
                vectorIndex.setIndexArn(table.getTableArn() + "/index/" + vectorIndex.getIndexName());
                created.add(vectorIndex);
            }
            table.setVectorIndexes(created);
        }

        lastCheck.run();

        synchronized (capacityLock) {
            // The check above is only a fast path: a creator that ran its whole validation while
            // this one was still in it can have stored the table by now, so the name is decided
            // here, next to the write that makes it visible.
            if (tableStore.get(storageKey).isPresent()) {
                throw new AwsException("ResourceInUseException",
                        "Table already exists: " + tableName, 400);
            }
            if (!"PAY_PER_REQUEST".equals(billingMode)) {
                DynamoDbCapacityQuotas.requireNewTableWithinQuotas(table, reservedCapacity(region), region);
            }
            // The items go in before the table is visible, so a write another caller acknowledges
            // against it can never be dropped by this call replacing the map afterwards.
            itemsByTable.put(scopedItemsKey(storageKey), new ConcurrentSkipListMap<>());
            table.setTableStatus(initialStatus);
            tableStore.put(storageKey, table);
        }
        LOG.infov("Created table: {0} in region {1}", tableName, region);
        return table;
    }

    private void validateGsiKeySchemaArity(GlobalSecondaryIndex gsi) {
        long hashCount = gsi.getKeySchema().stream().filter(k -> "HASH".equals(k.getKeyType())).count();
        long rangeCount = gsi.getKeySchema().stream().filter(k -> "RANGE".equals(k.getKeyType())).count();
        if (hashCount > MAX_MULTI_ATTRIBUTE_KEY_PART_SIZE) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Global secondary index "
                    + gsi.getIndexName() + " must not have more than "
                    + MAX_MULTI_ATTRIBUTE_KEY_PART_SIZE + " partition key (HASH) attributes", 400);
        }
        if (rangeCount > MAX_MULTI_ATTRIBUTE_KEY_PART_SIZE) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Global secondary index "
                    + gsi.getIndexName() + " must not have more than "
                    + MAX_MULTI_ATTRIBUTE_KEY_PART_SIZE + " sort key (RANGE) attributes", 400);
        }
    }

    /**
     * Validates each vector index a request adds against its own request model, the
     * "N validation errors detected" family. AWS answers these before every other check on the
     * request, including the online index limit an UpdateTable is held to.
     *
     * @param newIndexes the indexes the request adds, each with its request-model member path
     */
    private static void validateVectorIndexMembers(List<VectorIndexCreate> newIndexes) {
        // The required members are reported before the length and range constraints.
        for (VectorIndexCreate create : newIndexes) {
            VectorIndex index = create.index();
            String memberPath = create.memberPath();
            requireVectorIndexMember(index.getDimensions(), memberPath + ".dimensions");
            requireVectorIndexMember(index.getVectorAttributeName(), memberPath + ".vectorAttribute");
            requireVectorIndexMember(index.getProjectionType(), memberPath + ".projection");
            requireVectorIndexMember(index.getDistanceFunction(), memberPath + ".distanceFunction");
            String indexName = index.getIndexName();
            String nameViolation = indexName == null
                    ? SmithyValidationErrors.lengthTooShort(
                            memberPath + ".indexName", null, MIN_VECTOR_INDEX_NAME_LENGTH)
                    : SmithyValidationErrors.lengthOutOfRange(
                            memberPath + ".indexName", indexName, MIN_VECTOR_INDEX_NAME_LENGTH, Integer.MAX_VALUE);
            if (nameViolation != null) {
                throw SmithyValidationErrors.validationException(nameViolation);
            }
            String distanceFunction = index.getDistanceFunction();
            if (!VECTOR_DISTANCE_FUNCTIONS.contains(distanceFunction)) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + distanceFunction + "' at '"
                        + memberPath + ".distanceFunction' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: " + VECTOR_DISTANCE_FUNCTIONS);
            }
            Long dimensions = index.getDimensions();
            if (dimensions < 1) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + dimensions + "' at '"
                        + memberPath + ".dimensions' failed to satisfy constraint: "
                        + "Member must have value greater than or equal to 1");
            }
        }
    }

    /**
     * Validates the vector indexes a request adds against the table they join, the
     * "One or more parameter values were invalid" family. Runs after
     * {@link #validateVectorIndexMembers}, so every index here carries its required members.
     *
     * @param newIndexes           the indexes the request adds
     * @param existingIndexes      the indexes already on the table, empty on CreateTable
     * @param attributeDefinitions every definition a SearchSchema element may resolve against
     * @param billingMode          the billing mode the table will have, null when the request
     *                             leaves it at the PROVISIONED default
     */
    private static void validateVectorIndexes(List<VectorIndexCreate> newIndexes,
                                              List<VectorIndex> existingIndexes,
                                              List<AttributeDefinition> attributeDefinitions,
                                              String billingMode) {
        if (newIndexes.isEmpty()) {
            return;
        }

        if (existingIndexes.size() + newIndexes.size() > MAX_VECTOR_INDEXES_PER_TABLE) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: VectorIndex count exceeds "
                    + "the per-table limit of " + MAX_VECTOR_INDEXES_PER_TABLE, 400);
        }

        if (!"PAY_PER_REQUEST".equals(billingMode)) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Vector indexes are only supported "
                    + "for PAY_PER_REQUEST tables", 400);
        }

        Set<String> definedAttrs = attributeDefinitions == null
                ? Set.of()
                : attributeDefinitions.stream()
                        .map(AttributeDefinition::getAttributeName)
                        .collect(Collectors.toSet());

        Map<String, Long> dimensionsByVectorAttribute = new HashMap<>();
        for (VectorIndex existing : existingIndexes) {
            dimensionsByVectorAttribute.put(existing.getVectorAttributeName(), existing.getDimensions());
        }

        for (VectorIndexCreate create : newIndexes) {
            VectorIndex index = create.index();
            Long dimensions = index.getDimensions();
            if (dimensions > MAX_VECTOR_DIMENSIONS) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Number of dimensions must be "
                        + "between 1 and " + MAX_VECTOR_DIMENSIONS + " inclusive.", 400);
            }
            for (String searchSchemaAttr : index.getSearchSchemaAttributeNames()) {
                if (!definedAttrs.contains(searchSchemaAttr)) {
                    throw new AwsException("ValidationException",
                            "One or more parameter values were invalid: One element in SearchSchema "
                            + "is not defined in attribute definitions", 400);
                }
            }
            String vectorAttribute = index.getVectorAttributeName();
            Long seen = dimensionsByVectorAttribute.putIfAbsent(vectorAttribute, dimensions);
            if (seen != null && !seen.equals(dimensions)) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Conflicting attribute definition "
                        + "for '" + vectorAttribute + "'. All VectorIndexes on the same vector "
                        + "attribute must use the same dimensions.", 400);
            }
        }
    }

    private static void requireVectorIndexMember(Object value, String memberPath) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull(memberPath));
        }
    }

    public TableDefinition describeTable(String tableName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        settleVectorIndexes(storageKey, table);

        // Update dynamic counts
        ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(scopedItemsKey(storageKey));
        if (items != null) {
            table.setItemCount(items.size());
        }
        return table;
    }

    /**
     * Advances a vector index added by UpdateTable through its two phases on read, the way
     * {@code AcmService} settles a pending certificate. Nothing else moves the index along, so
     * a caller polling DescribeTable is what makes it progress.
     *
     * <p>The table leaves UPDATING at the allocation/backfill boundary, together with the switch
     * from {@code Backfilling: false} to {@code Backfilling: true}, which is what AWS reports.
     */
    private void settleVectorIndexes(String storageKey, TableDefinition table) {
        Instant now = Instant.now();
        if (settleVectorIndexes(storageKey, table, now)) {
            storeAgain(storageKey, table, stored -> settleVectorIndexes(storageKey, stored, now));
        }
    }

    private boolean settleVectorIndexes(String storageKey, TableDefinition table, Instant now) {
        List<VectorIndex> indexes = table.getVectorIndexes();
        if (indexes.isEmpty()) {
            return false;
        }
        boolean changed = false;
        boolean anySettling = false;
        boolean anyAllocating = false;
        for (VectorIndex index : indexes) {
            if (index.getCreationStartedAt() == null || !"CREATING".equals(index.getIndexStatus())) {
                continue;
            }
            anySettling = true;
            Instant backfillStart = index.getCreationStartedAt().plusSeconds(vectorIndexAllocationSeconds);
            Instant activeAt = backfillStart.plusSeconds(vectorIndexBackfillSeconds);
            if (!now.isBefore(activeAt)) {
                index.setIndexStatus("ACTIVE");
                index.setCreationStartedAt(null);
                changed = true;
            } else if (isAllocating(index, now)) {
                anyAllocating = true;
            }
        }
        // Only a table this method is driving may leave UPDATING here: another caller's
        // UPDATING is not this method's to clear.
        if (anySettling && !anyAllocating && "UPDATING".equals(table.getTableStatus())
                && !pendingWindows.containsKey(scopedItemsKey(storageKey))) {
            table.setTableStatus("ACTIVE");
            changed = true;
        }
        return changed;
    }

    /**
     * Makes {@code change} to the record stored now for the same table, under the table's lock, and stores it, so a
     * change another call stored since {@code table} was read stays.
     */
    private void storeAgain(String storageKey, TableDefinition table, Consumer<TableDefinition> change) {
        synchronized (tableLock(storageKey)) {
            tableStore.get(storageKey)
                    .filter(stored -> Objects.equals(stored.getTableId(), table.getTableId()))
                    .ifPresent(stored -> {
                        change.accept(stored);
                        tableStore.put(storageKey, stored);
                    });
        }
    }

    /**
     * Whether the index is past resource allocation and still building, which is the only state
     * where AWS reports {@code Backfilling} at all. A settle must have run first.
     */
    public boolean isVectorIndexBackfilling(VectorIndex index) {
        return reportsVectorIndexBackfilling(index) && !isAllocating(index, Instant.now());
    }

    /** Whether an index added by UpdateTable is still in resource allocation, before its backfill. */
    private boolean isAllocating(VectorIndex index, Instant now) {
        return reportsVectorIndexBackfilling(index)
                && now.isBefore(index.getCreationStartedAt().plusSeconds(vectorIndexAllocationSeconds));
    }

    /**
     * Whether {@code Backfilling} is reported for this index at all. A vector index created with
     * the table never reports it; one added by UpdateTable does until it reaches ACTIVE.
     */
    public boolean reportsVectorIndexBackfilling(VectorIndex index) {
        return index.getCreationStartedAt() != null && "CREATING".equals(index.getIndexStatus());
    }

    /**
     * The table a SearchVectors runs against, with its vector indexes settled. Skips the
     * {@link #describeTable} item-count refresh, which is {@code O(items)} and which the
     * SearchVectors response never reports.
     */
    public TableDefinition settledTable(String tableName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        // SearchVectors still serves a DELETING table.
        if ("CREATING".equals(table.getTableStatus())) {
            throw itemCallResourceNotFound();
        }
        settleVectorIndexes(storageKey, table);
        return table;
    }

    /**
     * Every stored item of the table, including expired items pending TTL deletion. SearchVectors reads the whole table:
     * it has no page boundary and no cursor, so it cannot go through {@link #scan}, which stops
     * at the 1 MB response cap.
     */
    public List<JsonNode> liveItems(TableDefinition table, String region) {
        String storageKey = regionKey(region, table.getTableName());
        ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(scopedItemsKey(storageKey));
        if (items == null) {
            return List.of();
        }
        return List.copyOf(items.values());
    }

    /**
     * The stored table definition without the {@link #describeTable} item-count refresh,
     * which is {@code O(items)} on the item map. For callers that only need static metadata
     * such as the key schema — notably IAM condition-key resolution, which runs on the
     * request hot path before the request is even authorized.
     *
     * @return the definition, or empty when no such table exists in the region
     */
    public Optional<TableDefinition> findTable(String tableName, String region) {
        String storageKey = regionKey(region, canonicalTableName(region, tableName));
        return tableStore.get(storageKey);
    }

    public void persistTable(String tableName, TableDefinition table, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        tableStore.put(regionKey(region, canonicalTableName), table);
    }

    /**
     * Turns on the table's stream and persists the result, so DescribeTable reports
     * StreamSpecification / LatestStreamArn and event source mappings can find the stream.
     *
     * <p>Callers that reach DynamoDB through this service directly, notably CloudFormation
     * provisioning, need this: {@link NativeDynamoDbTableService} enables the stream inline on
     * CreateTable/UpdateTable, and without an equivalent entry point a table created by any other
     * path is left streamless. A null {@code viewType} falls back to
     * {@link #DEFAULT_STREAM_VIEW_TYPE}, matching the leniency CreateTable/UpdateTable already apply
     * rather than any documented AWS default.
     *
     * @return the updated table, or the unchanged table when no stream service is wired.
     */
    public TableDefinition enableStream(String tableName, String viewType, String region) {
        synchronized (tableControlLock(tableName, region)) {
            return enableStreamLocked(tableName, viewType, region);
        }
    }

    private TableDefinition enableStreamLocked(String tableName, String viewType, String region) {
        TableDefinition table = describeTable(tableName, region);
        if (streamService == null) {
            return table;
        }
        String effectiveViewType = (viewType == null || viewType.isBlank())
                ? DEFAULT_STREAM_VIEW_TYPE
                : viewType;
        StreamDescription sd = streamService.enableStream(table, effectiveViewType, region);
        table.setStreamEnabled(true);
        table.setStreamArn(sd.getStreamArn());
        table.setStreamViewType(effectiveViewType);
        persistTable(tableName, table, region);
        return table;
    }

    /**
     * Turns the table's stream off and persists the result, so it stops producing records.
     *
     * <p>The counterpart to {@link #enableStream}, for the same service-layer callers. The stream
     * ARN is retained on the table, matching what UpdateTable does through the JSON handler: AWS
     * keeps reporting {@code LatestStreamArn} for a disabled stream.
     *
     * @return the updated table, or the unchanged table when no stream service is wired.
     */
    public TableDefinition disableStream(String tableName, String region) {
        synchronized (tableControlLock(tableName, region)) {
            return disableStreamLocked(tableName, region);
        }
    }

    private TableDefinition disableStreamLocked(String tableName, String region) {
        TableDefinition table = describeTable(tableName, region);
        if (streamService == null) {
            return table;
        }
        table.setStreamDisabledAt(streamService.disableStream(table.getTableArn()));
        table.setStreamEnabled(false);
        persistTable(tableName, table, region);
        return table;
    }

    /** Held around every change to the stored record of the same account, Region and table, and its deletion. */
    Object tableControlLock(String tableName, String region) {
        return tableLock(regionKey(region, canonicalTableName(region, tableName)));
    }

    private Object tableLock(String storageKey) {
        return tableControlLocks.lockFor(scopedItemsKey(storageKey));
    }

    /** Serializes the ClientToken lookup and the export start for the same account, Region and token. */
    Object exportTokenLock(String clientToken, String region) {
        return exportTokenLocks.lockFor(scopedItemsKey(regionKey(region, clientToken)));
    }

    public void deleteTable(String tableName, String region) {
        synchronized (tableControlLock(tableName, region)) {
            deleteTableLocked(tableName, region, false);
        }
    }

    /** DeleteTable of the API, which keeps the table DELETING for the configured window. */
    public void deleteTableFromApi(String tableName, String region) {
        synchronized (tableControlLock(tableName, region)) {
            deleteTableLocked(tableName, region, true);
        }
    }

    private void deleteTableLocked(String tableName, String region, boolean fromApi) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        if ("DELETING".equals(table.getTableStatus()) && !pendingWindows.containsKey(scopedItemsKey(storageKey))) {
            removeStoredTable(storageKey, table, region);
            return;
        }
        requireNotCreatingOrDeleting(table);
        settleVectorIndexes(storageKey, table);
        if (table.getGlobalSecondaryIndexes().stream().anyMatch(GlobalSecondaryIndex::creating)) {
            throw indexesInFlux();
        }
        if (fromApi && "UPDATING".equals(table.getTableStatus())
                && pendingWindows.containsKey(scopedItemsKey(storageKey))) {
            throw new AwsException("ResourceInUseException",
                    RESOURCE_IN_USE + "Table: " + table.getTableName()
                    + " is in the process of being updated.", 400);
        }
        if (table.getVectorIndexes().stream().anyMatch(v -> "CREATING".equals(v.getIndexStatus()))) {
            throw indexesInFlux();
        }
        if (table.isPointInTimeRecoveryEnabled()) {
            createSystemBackup(storageKey, table, region);
        }
        // A write still in flight on this table object stops recording once the flag is off.
        table.setPointInTimeRecoveryEnabled(false);
        if (fromApi && tableStateWindows.deletingMs() > 0) {
            table.setTableStatus("DELETING");
            tableStore.put(storageKey, table);
            startWindow(canonicalTableName, region, table.getTableId(), tableStateWindows.deletingMs(),
                    () -> removeStoredTable(storageKey, tableStore.get(storageKey).orElse(table), region));
            return;
        }
        removeStoredTable(storageKey, table, region);
    }

    private static AwsException indexesInFlux() {
        return new AwsException("ResourceInUseException",
                RESOURCE_IN_USE + "Cannot delete table while "
                + "indexes are being created, updated, or deleted.", 400);
    }

    private void removeStoredTable(String storageKey, TableDefinition table, String region) {
        String canonicalTableName = table.getTableName();
        // A DELETING table already refuses writes, so it keeps its name until the rest of it is gone.
        boolean keepsName = "DELETING".equals(table.getTableStatus());
        pendingWindows.remove(scopedItemsKey(storageKey));
        table.getGlobalSecondaryIndexes().forEach(gsi ->
                pendingWindows.remove(indexWindowKey(storageKey, gsi.getIndexName())));
        pointInTimeRecovery.drop(regionResolver.getAccountId(), storageKey);
        if (!keepsName) {
            deleteDefinition(storageKey);
        }
        itemsByTable.remove(scopedItemsKey(storageKey));
        if (itemStore != null) {
            itemStore.delete(storageKey);
        }
        if (streamService != null) {
            streamService.disableStream(table.getTableArn());
        }
        if (kinesisForwarder != null) {
            // Discard any buffered CDC records and stop draining: the destination stream is gone.
            kinesisForwarder.onTableDeleted(regionResolver.getAccountId(), region, canonicalTableName);
        }
        if (keepsName) {
            deleteDefinition(storageKey);
        }
        LOG.infov("Deleted table: {0}", canonicalTableName);
    }

    /** Under the table's lock, which every call that reads its record and stores it back takes. */
    private void deleteDefinition(String storageKey) {
        synchronized (tableLock(storageKey)) {
            tableStore.delete(storageKey);
        }
    }

    /** The status CreateTable gives a new table: CREATING while its window is on. */
    String apiCreateStatus() {
        return tableStateWindows.creatingMs() > 0 ? "CREATING" : "ACTIVE";
    }

    /** Starts the CREATING window of a table CreateTable stored as CREATING. */
    void startCreatingWindow(TableDefinition table, String region) {
        if (tableStateWindows.creatingMs() > 0 && "CREATING".equals(table.getTableStatus())) {
            String tableName = table.getTableName();
            startWindow(tableName, region, table.getTableId(), tableStateWindows.creatingMs(),
                    () -> activateTable(tableName, region));
        }
    }

    /**
     * Puts the table UPDATING for the configured window after an UpdateTable that changes
     * throughput, billing mode, stream or table class, and restarts a window already running.
     *
     * @return the table as stored
     */
    TableDefinition startUpdatingWindow(TableDefinition updated, String region) {
        String canonicalTableName = updated.getTableName();
        synchronized (tableControlLock(canonicalTableName, region)) {
            String storageKey = regionKey(region, canonicalTableName);
            TableDefinition table = tableStore.get(storageKey).orElse(null);
            // A DeleteTable may have run since the update returned, outside this lock.
            if (table == null || !Objects.equals(table.getTableId(), updated.getTableId())) {
                return updated;
            }
            if (tableStateWindows.updatingMs() > 0
                    && ("ACTIVE".equals(table.getTableStatus()) || "UPDATING".equals(table.getTableStatus()))) {
                table.setTableStatus("UPDATING");
                tableStore.put(storageKey, table);
                startWindow(canonicalTableName, region, table.getTableId(), tableStateWindows.updatingMs(),
                        () -> finishUpdating(storageKey));
            }
            return table;
        }
    }

    private static boolean applyPendingThroughput(TableDefinition table) {
        ProvisionedThroughput throughput = table.getProvisionedThroughput();
        boolean changed = table.isIopsUpdating() || throughput.getPendingReadCapacityUnits() != null
                || throughput.getPendingWriteCapacityUnits() != null;
        if (!changed) {
            return false;
        }
        takePendingCapacity(throughput);
        long warmRead;
        long warmWrite;
        if ("PAY_PER_REQUEST".equals(table.getBillingMode())) {
            warmRead = TableDefinition.defaultWarmReadUnits("PAY_PER_REQUEST", null);
            warmWrite = TableDefinition.defaultWarmWriteUnits("PAY_PER_REQUEST", null);
        } else {
            warmRead = throughput.getReadCapacityUnits();
            warmWrite = throughput.getWriteCapacityUnits();
        }
        if (warmRead > table.getWarmReadUnitsPerSecond()) {
            table.setWarmReadUnitsPerSecond(warmRead);
        }
        if (warmWrite > table.getWarmWriteUnitsPerSecond()) {
            table.setWarmWriteUnitsPerSecond(warmWrite);
        }
        table.setIopsUpdating(false);
        return true;
    }

    private static void takePendingCapacity(ProvisionedThroughput throughput) {
        if (throughput.getPendingReadCapacityUnits() != null) {
            throughput.setReadCapacityUnits(throughput.getPendingReadCapacityUnits());
            throughput.setPendingReadCapacityUnits(null);
        }
        if (throughput.getPendingWriteCapacityUnits() != null) {
            throughput.setWriteCapacityUnits(throughput.getPendingWriteCapacityUnits());
            throughput.setPendingWriteCapacityUnits(null);
        }
    }

    private void finishUpdating(String storageKey) {
        tableStore.get(storageKey).ifPresent(table -> {
            boolean applied = applyPendingThroughput(table);
            boolean activated = "UPDATING".equals(table.getTableStatus()) && !holdsIndexInAllocation(table);
            if (activated) {
                table.setTableStatus("ACTIVE");
            }
            if (applied || activated) {
                tableStore.put(storageKey, table);
            }
        });
    }

    private String indexWindowKey(String storageKey, String indexName) {
        return scopedItemsKey(storageKey) + "/index/" + indexName;
    }

    void startIopsWindow(TableDefinition updated, String region) {
        String canonicalTableName = updated.getTableName();
        synchronized (tableControlLock(canonicalTableName, region)) {
            String storageKey = regionKey(region, canonicalTableName);
            boolean stored = tableStore.get(storageKey)
                    .filter(table -> Objects.equals(table.getTableId(), updated.getTableId()))
                    .filter(TableDefinition::isIopsUpdating)
                    .isPresent();
            if (stored && !pendingWindows.containsKey(scopedItemsKey(storageKey))) {
                startUpdatingWindow(updated, region);
            }
        }
    }

    /** Starts the window of each index UpdateTable stored as CREATING that has none yet. */
    void startIndexWindows(TableDefinition updated, String region) {
        String canonicalTableName = updated.getTableName();
        synchronized (tableControlLock(canonicalTableName, region)) {
            String storageKey = regionKey(region, canonicalTableName);
            TableDefinition table = tableStore.get(storageKey).orElse(null);
            if (table == null || !Objects.equals(table.getTableId(), updated.getTableId())) {
                return;
            }
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                if (gsi.creating() && !pendingWindows.containsKey(indexWindowKey(storageKey, gsi.getIndexName()))) {
                    startIndexWindow(storageKey, table, gsi);
                }
            }
        }
    }

    private void startIndexWindow(String storageKey, TableDefinition table, GlobalSecondaryIndex gsi) {
        String indexName = gsi.getIndexName();
        String tableId = table.getTableId();
        String region = storageKey.substring(0, storageKey.indexOf("::"));
        boolean allocation = gsi.inAllocation();
        startWindow(indexWindowKey(storageKey, indexName), table.getTableName(), region, tableId,
                allocation ? tableStateWindows.gsiAllocationMs() : tableStateWindows.gsiBackfillMs(),
                () -> advanceIndex(storageKey, tableId, indexName, allocation));
    }

    private void advanceIndex(String storageKey, String tableId, String indexName, boolean fromAllocation) {
        TableDefinition table = tableStore.get(storageKey)
                .filter(stored -> Objects.equals(stored.getTableId(), tableId)).orElse(null);
        GlobalSecondaryIndex gsi = table == null ? null : table.findGsi(indexName)
                .filter(index -> fromAllocation ? index.inAllocation() : index.inBackfill()).orElse(null);
        if (gsi == null) {
            return;
        }
        if (fromAllocation && tableStateWindows.gsiBackfillMs() > 0) {
            gsi.setBackfilling(true);
            startIndexWindow(storageKey, table, gsi);
        } else {
            gsi.setIndexStatus(null);
            gsi.setBackfilling(null);
        }
        if ("UPDATING".equals(table.getTableStatus()) && !holdsTableUpdating(storageKey, table)) {
            table.setTableStatus("ACTIVE");
        }
        tableStore.put(storageKey, table);
    }

    private boolean holdsTableUpdating(String storageKey, TableDefinition table) {
        return pendingWindows.containsKey(scopedItemsKey(storageKey)) || holdsIndexInAllocation(table);
    }

    private boolean holdsIndexInAllocation(TableDefinition table) {
        Instant now = Instant.now();
        return table.getGlobalSecondaryIndexes().stream().anyMatch(GlobalSecondaryIndex::inAllocation)
                || table.getVectorIndexes().stream().anyMatch(index -> isAllocating(index, now));
    }

    /** A table state transition waiting for the end of its window. Equal only to itself. */
    private static final class PendingWindow {
        private final String key;
        private final String accountId;
        private final String canonicalTableName;
        private final String region;
        private final String tableId;
        private final Runnable transition;

        PendingWindow(String key, String accountId, String canonicalTableName, String region, String tableId,
                      Runnable transition) {
            this.key = key;
            this.accountId = accountId;
            this.canonicalTableName = canonicalTableName;
            this.region = region;
            this.tableId = tableId;
            this.transition = transition;
        }
    }

    /**
     * Runs {@code transition} once after {@code delayMs}, unless a newer window, a reset or a
     * removal of the table has replaced this one.
     */
    private void startWindow(String canonicalTableName, String region, String tableId, long delayMs,
                             Runnable transition) {
        startWindow(scopedItemsKey(regionKey(region, canonicalTableName)), canonicalTableName, region, tableId,
                delayMs, transition);
    }

    private void startWindow(String key, String canonicalTableName, String region, String tableId, long delayMs,
                             Runnable transition) {
        PendingWindow window = new PendingWindow(key, regionResolver.getAccountId(), canonicalTableName, region,
                tableId, transition);
        pendingWindows.put(key, window);
        tableStateWindows.timer().schedule(delayMs, () ->
                RequestScopes.runAs(window.accountId, () -> {
                    synchronized (tableControlLock(canonicalTableName, region)) {
                        synchronized (pendingWindows) {
                            if (!pendingWindows.remove(key, window)) {
                                return;
                            }
                            if (windowsSuspended) {
                                suspendedWindows.add(window);
                            } else {
                                runTransition(window);
                            }
                        }
                    }
                }));
    }

    private void runTransition(PendingWindow window) {
        try {
            window.transition.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Table state window of {0} failed", window.canonicalTableName);
        }
    }

    /**
     * Before a reset wipes the storage: holds back every window, after one that is still running, and each
     * window that ends before the reset does.
     */
    public void suspendTableStateWindows() {
        synchronized (pendingWindows) {
            windowsSuspended = true;
            suspendedWindows.addAll(pendingWindows.values());
            pendingWindows.clear();
        }
    }

    /**
     * After a reset, failed or not: ends the windows it held back for the tables that are still there, so a
     * table left by a failed wipe does not stay CREATING, UPDATING or DELETING.
     */
    public void finishSuspendedTableStateWindows() {
        List<PendingWindow> windows;
        synchronized (pendingWindows) {
            windowsSuspended = false;
            windows = List.copyOf(suspendedWindows);
            suspendedWindows.clear();
        }
        for (PendingWindow window : windows) {
            RequestScopes.runAs(window.accountId, () -> {
                synchronized (tableControlLock(window.canonicalTableName, window.region)) {
                    String storageKey = regionKey(window.region, window.canonicalTableName);
                    boolean sameTable = tableStore.get(storageKey)
                            .filter(table -> Objects.equals(table.getTableId(), window.tableId))
                            .isPresent();
                    if (sameTable && !pendingWindows.containsKey(window.key)) {
                        runTransition(window);
                    }
                }
            });
        }
    }

    /**
     * Notify the CDC forwarder that a Kinesis streaming destination was disabled so it discards any
     * buffered records for it and stops draining. {@code tableName} must be the resolved (canonical)
     * table name, the same value the forward path keys destination state on. No-op without a forwarder.
     */
    public void onKinesisStreamingDestinationDisabled(String tableName, String streamArn, String region) {
        if (kinesisForwarder != null) {
            kinesisForwarder.onDestinationDisabled(regionResolver.getAccountId(), region, tableName, streamArn);
        }
    }

    Object capacityLock() {
        return capacityLock;
    }

    private Capacity reservedCapacity(String region) {
        String prefix = region + "::";
        Capacity reserved = Capacity.NONE;
        for (TableDefinition table : tableStore.scan(k -> k.startsWith(prefix))) {
            reserved = reserved.plus(Capacity.of(table));
        }
        return reserved;
    }

    public List<String> listTables(String region) {
        String prefix = region + "::";
        return tableStore.scan(k -> k.startsWith(prefix)).stream()
                .map(TableDefinition::getTableName)
                .sorted()
                .toList();
    }

    public ListTablesResult listTables(String region, Integer limit, String exclusiveStartTableName) {
        List<String> all = listTables(region);

        int startIdx = 0;
        if (exclusiveStartTableName != null && !exclusiveStartTableName.isBlank()) {
            int pos = Collections.binarySearch(all, exclusiveStartTableName);
            if (pos >= 0) {
                startIdx = pos + 1;
            } else {
                startIdx = -(pos + 1);
            }
        }

        List<String> page = all.subList(startIdx, all.size());
        String lastEvaluatedTableName = null;
        if (limit != null && limit > 0 && page.size() > limit) {
            lastEvaluatedTableName = page.get(limit - 1);
            page = page.subList(0, limit);
        }
        return new ListTablesResult(List.copyOf(page), lastEvaluatedTableName);
    }

    public record ListTablesResult(List<String> tableNames, String lastEvaluatedTableName) {}

    public void putItem(String tableName, JsonNode item, String region) {
        putItem(tableName, item, null, null, null, region, "NONE");
    }

    /** Returns the previous item stored under the same key, or null when the put inserted. */
    public JsonNode putItem(String tableName, JsonNode item,
                         String conditionExpression,
                         JsonNode exprAttrNames, JsonNode exprAttrValues,
                         String region, String returnValuesOnConditionCheckFailure) {
        return putItem(tableName, item, conditionExpression, exprAttrNames, exprAttrValues,
                region, returnValuesOnConditionCheckFailure, null);
    }

    /**
     * As above, and {@code existingItemCheck}, when present, receives the stored item (null when
     * absent) under the item's lock and rejects the put by throwing. A check made against an item
     * read before the lock is taken can be invalidated by a concurrent write.
     */
    public JsonNode putItem(String tableName, JsonNode item,
                         String conditionExpression,
                         JsonNode exprAttrNames, JsonNode exprAttrValues,
                         String region, String returnValuesOnConditionCheckFailure,
                         Consumer<JsonNode> existingItemCheck) {
        String canonicalTableName = canonicalTableName(region, tableName);
        requireActiveTable(regionKey(region, canonicalTableName));
        return putItemInternal(tableName, item, conditionExpression, exprAttrNames, exprAttrValues,
                region, returnValuesOnConditionCheckFailure, true, null, null, existingItemCheck, true);
    }

    private JsonNode putItemInternal(String tableName, JsonNode item,
                                  String conditionExpression,
                                  JsonNode exprAttrNames, JsonNode exprAttrValues,
                                  String region, String returnValuesOnConditionCheckFailure,
                                  boolean shouldPersist) {
        return putItemInternal(tableName, item, conditionExpression, exprAttrNames, exprAttrValues,
                               region, returnValuesOnConditionCheckFailure, shouldPersist, null);
    }

    private JsonNode putItemInternal(String tableName, JsonNode item,
                                  String conditionExpression,
                                  JsonNode exprAttrNames, JsonNode exprAttrValues,
                                  String region, String returnValuesOnConditionCheckFailure,
                                  boolean shouldPersist,
                                  Consumer<Runnable> deferredStreamEvents) {
        return putItemInternal(tableName, item, conditionExpression, exprAttrNames, exprAttrValues,
                region, returnValuesOnConditionCheckFailure, shouldPersist, deferredStreamEvents, null, null, false);
    }

    private JsonNode putItemInternal(String tableName, JsonNode item,
                                  String conditionExpression,
                                  JsonNode exprAttrNames, JsonNode exprAttrValues,
                                  String region, String returnValuesOnConditionCheckFailure,
                                  boolean shouldPersist,
                                  Consumer<Runnable> deferredStreamEvents,
                                  Map<String, ConcurrentSkipListMap<String, JsonNode>> stagedItems,
                                  Consumer<JsonNode> existingItemCheck,
                                  boolean singleItemWrite) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(DynamoDbService::itemCallResourceNotFound);

        // Validate and normalize all number attributes before storage
        final JsonNode normalizedItem = DynamoDbNumberUtils.normalizeNumbersInItem(item);
        DynamoDbItemSize.validateSize(normalizedItem);
        String itemKey = buildItemKey(table, normalizedItem);
        validateIndexKeyTypes(table, normalizedItem, IndexKeyWrite.PUT);

        return withItemLock(storageKey, itemKey, () -> {
            if (singleItemWrite) {
                transactionConflicts.rejectSingleItemWrite(scopedItemsKey(storageKey), itemKey);
            }
            ConcurrentSkipListMap<String, JsonNode> tableItems = itemsFor(storageKey, stagedItems, true);

            JsonNode existing = tableItems.get(itemKey);

            if (conditionExpression != null) {
                evaluateCondition(existing, conditionExpression, exprAttrNames, exprAttrValues, returnValuesOnConditionCheckFailure);
            }
            if (existingItemCheck != null) {
                existingItemCheck.accept(existing);
            }
            requireItemNestingWithinLimit(normalizedItem);

            if (stagedItems == null) {
                pointInTimeRecovery.recordItem(regionResolver.getAccountId(), storageKey, table, itemKey, existing);
            }
            tableItems.put(itemKey, normalizedItem);
            if (shouldPersist) {
                persistItem(storageKey, itemKey);
            }
            LOG.debugv("Put item in {0}: key={1}", canonicalTableName, itemKey);
            LOG.tracev("Put item in {0}: key={1} item={2}", canonicalTableName, itemKey, item);

            String eventName = existing == null ? "INSERT" : "MODIFY";
            // Captured in request scope on purpose: this event may be deferred to the batch drain,
            // and resolving the account inside the lambda would fall back to the default account,
            // which is the ambient-account bug this commit exists to remove.
            String ownerAccountId = regionResolver.getAccountId();
            Runnable streamEvent = () -> {
                if (streamService != null) {
                    streamService.captureEvent(eventName, existing, item, table, region);
                }
                if (kinesisForwarder != null) {
                    kinesisForwarder.forward(eventName, existing, item, table, region, ownerAccountId);
                }
            };
            if (deferredStreamEvents != null) {
                deferredStreamEvents.accept(streamEvent);
            } else {
                streamEvent.run();
            }
            return existing;
        });
    }

    public JsonNode getItem(String tableName, JsonNode key, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireActiveTable(storageKey);

        String itemKey = buildItemKey(table, key, true);
        ConcurrentSkipListMap<String, JsonNode> items = currentItems(storageKey, false);
        if (items == null) {
            LOG.tracev("Got item from {0}: key={1} item=<not found>", canonicalTableName, itemKey);
            return null;
        }
        JsonNode item = items.get(itemKey);
        LOG.tracev("Got item from {0}: key={1} item={2}", canonicalTableName, itemKey, item);
        return item;
    }

    public JsonNode deleteItem(String tableName, JsonNode key, String region) {
        return deleteItem(tableName, key, null, null, null, region, "NONE");
    }

    public JsonNode deleteItem(String tableName, JsonNode key,
                                String conditionExpression,
                                JsonNode exprAttrNames, JsonNode exprAttrValues,
                                String region, String returnValuesOnConditionCheckFailure) {
        return deleteItem(tableName, key, conditionExpression, exprAttrNames, exprAttrValues,
                region, returnValuesOnConditionCheckFailure, null);
    }

    /**
     * As above, and {@code existingItemCheck}, when present, receives the stored item (null when
     * absent) under the item's lock and rejects the delete by throwing.
     */
    public JsonNode deleteItem(String tableName, JsonNode key,
                                String conditionExpression,
                                JsonNode exprAttrNames, JsonNode exprAttrValues,
                                String region, String returnValuesOnConditionCheckFailure,
                                Consumer<JsonNode> existingItemCheck) {
        return deleteItemInternal(tableName, key, conditionExpression, exprAttrNames, exprAttrValues,
                region, returnValuesOnConditionCheckFailure, true, null, null, existingItemCheck, true);
    }

    private JsonNode deleteItemInternal(String tableName, JsonNode key,
                                         String conditionExpression,
                                         JsonNode exprAttrNames, JsonNode exprAttrValues,
                                         String region, String returnValuesOnConditionCheckFailure,
                                         boolean shouldPersist) {
        return deleteItemInternal(tableName, key, conditionExpression, exprAttrNames, exprAttrValues,
                                  region, returnValuesOnConditionCheckFailure, shouldPersist, null);
    }

    private JsonNode deleteItemInternal(String tableName, JsonNode key,
                                         String conditionExpression,
                                         JsonNode exprAttrNames, JsonNode exprAttrValues,
                                         String region, String returnValuesOnConditionCheckFailure,
                                         boolean shouldPersist,
                                         Consumer<Runnable> deferredStreamEvents) {
        return deleteItemInternal(tableName, key, conditionExpression, exprAttrNames, exprAttrValues,
                region, returnValuesOnConditionCheckFailure, shouldPersist, deferredStreamEvents, null, null, false);
    }

    private JsonNode deleteItemInternal(String tableName, JsonNode key,
                                         String conditionExpression,
                                         JsonNode exprAttrNames, JsonNode exprAttrValues,
                                         String region, String returnValuesOnConditionCheckFailure,
                                         boolean shouldPersist,
                                         Consumer<Runnable> deferredStreamEvents,
                                         Map<String, ConcurrentSkipListMap<String, JsonNode>> stagedItems,
                                         Consumer<JsonNode> existingItemCheck,
                                         boolean singleItemWrite) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireActiveTable(storageKey);

        String itemKey = buildItemKey(table, key, true);

        return withItemLock(storageKey, itemKey, () -> {
            if (singleItemWrite) {
                transactionConflicts.rejectSingleItemWrite(scopedItemsKey(storageKey), itemKey);
            }
            ConcurrentSkipListMap<String, JsonNode> items = itemsFor(storageKey, stagedItems, false);
            if (existingItemCheck != null) {
                existingItemCheck.accept(items == null ? null : items.get(itemKey));
            }
            if (items == null) return null;

            if (conditionExpression != null) {
                JsonNode existing = items.get(itemKey);
                evaluateCondition(existing, conditionExpression, exprAttrNames, exprAttrValues, returnValuesOnConditionCheckFailure);
            }

            JsonNode current = items.get(itemKey);
            if (stagedItems == null && current != null) {
                pointInTimeRecovery.recordItem(regionResolver.getAccountId(), storageKey, table, itemKey, current);
            }
            JsonNode removed = items.remove(itemKey);
            if (shouldPersist) {
                persistItem(storageKey, itemKey);
            }
            LOG.debugv("Deleted item from {0}: key={1}", canonicalTableName, itemKey);
            LOG.tracev("Deleted item from {0}: key={1} removed={2}", canonicalTableName, itemKey, removed);

            if (removed != null) {
                // Captured in request scope on purpose: this event may be deferred to the batch drain,
                // and resolving the account inside the lambda would fall back to the default account,
                // which is the ambient-account bug this commit exists to remove.
                String ownerAccountId = regionResolver.getAccountId();
                Runnable streamEvent = () -> {
                    if (streamService != null) {
                        streamService.captureEvent("REMOVE", removed, null, table, region);
                    }
                    if (kinesisForwarder != null) {
                        kinesisForwarder.forward("REMOVE", removed, null, table, region, ownerAccountId);
                    }
                };
                if (deferredStreamEvents != null) {
                    deferredStreamEvents.accept(streamEvent);
                } else {
                    streamEvent.run();
                }
            }

            return removed;
        });
    }

    public UpdateResult updateItem(String tableName, JsonNode key, JsonNode attributeUpdates,
                                    String updateExpression,
                                    JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                    String returnValues, String region) {
        return updateItem(tableName, key, attributeUpdates, updateExpression, expressionAttrNames,
                          expressionAttrValues, returnValues, null, region, "NONE");
    }

    public UpdateResult updateItem(String tableName, JsonNode key, JsonNode attributeUpdates,
                                    String updateExpression,
                                    JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                    String returnValues, String conditionExpression, String region,
                                    String returnValuesOnConditionCheckFailure) {
        return updateItem(tableName, key, attributeUpdates, updateExpression, expressionAttrNames,
                expressionAttrValues, returnValues, conditionExpression, region,
                returnValuesOnConditionCheckFailure, UpdateSizeRule.UPDATE_ITEM);
    }

    /**
     * As above, and {@code existingItemCheck}, when present, receives the stored item (null when
     * absent) under the item's lock and rejects the update by throwing.
     */
    public UpdateResult updateItem(String tableName, JsonNode key, JsonNode attributeUpdates,
                                    String updateExpression,
                                    JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                    String returnValues, String conditionExpression, String region,
                                    String returnValuesOnConditionCheckFailure,
                                    Consumer<JsonNode> existingItemCheck) {
        return updateItemInternal(tableName, key, attributeUpdates, updateExpression,
                expressionAttrNames, expressionAttrValues, returnValues,
                conditionExpression, region, returnValuesOnConditionCheckFailure, true, null, null,
                UpdateSizeRule.UPDATE_ITEM, existingItemCheck, true);
    }

    UpdateResult updateItem(String tableName, JsonNode key, JsonNode attributeUpdates,
                                    String updateExpression,
                                    JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                    String returnValues, String conditionExpression, String region,
                                    String returnValuesOnConditionCheckFailure,
                                    UpdateSizeRule sizeRule) {
        return updateItemInternal(tableName, key, attributeUpdates, updateExpression,
                expressionAttrNames, expressionAttrValues, returnValues,
                conditionExpression, region, returnValuesOnConditionCheckFailure, true, null, null, sizeRule,
                null, true);
    }

    private UpdateResult updateItemInternal(String tableName, JsonNode key, JsonNode attributeUpdates,
                                             String updateExpression,
                                             JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                             String returnValues, String conditionExpression, String region,
                                             String returnValuesOnConditionCheckFailure,
                                             boolean shouldPersist,
                                             UpdateSizeRule sizeRule) {
        return updateItemInternal(tableName, key, attributeUpdates, updateExpression,
                expressionAttrNames, expressionAttrValues, returnValues,
                conditionExpression, region, returnValuesOnConditionCheckFailure, shouldPersist, null,
                sizeRule);
    }

    private UpdateResult updateItemInternal(String tableName, JsonNode key, JsonNode attributeUpdates,
                                             String updateExpression,
                                             JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                             String returnValues, String conditionExpression, String region,
                                             String returnValuesOnConditionCheckFailure,
                                             boolean shouldPersist,
                                             Consumer<Runnable> deferredStreamEvents,
                                             UpdateSizeRule sizeRule) {
        return updateItemInternal(tableName, key, attributeUpdates, updateExpression,
                expressionAttrNames, expressionAttrValues, returnValues,
                conditionExpression, region, returnValuesOnConditionCheckFailure, shouldPersist,
                deferredStreamEvents, null, sizeRule, null, false);
    }

    private UpdateResult updateItemInternal(String tableName, JsonNode key, JsonNode attributeUpdates,
                                             String updateExpression,
                                             JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                                             String returnValues, String conditionExpression, String region,
                                             String returnValuesOnConditionCheckFailure,
                                             boolean shouldPersist,
                                             Consumer<Runnable> deferredStreamEvents,
                                             Map<String, ConcurrentSkipListMap<String, JsonNode>> stagedItems,
                                             UpdateSizeRule sizeRule,
                                             Consumer<JsonNode> existingItemCheck,
                                             boolean singleItemWrite) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireActiveTable(storageKey);

        String itemKey = buildItemKey(table, key, true);

        if (updateExpression != null && !updateExpression.isEmpty()) {
            DynamoDbUpdateExpressionSyntax.checkPaths(updateExpression, expressionAttrNames);
        }

        // AWS refuses an over-limit statement before it evaluates the condition.
        if (sizeRule == UpdateSizeRule.UPDATE_ITEM && updateExpression != null) {
            DynamoDbItemSize.updateStatementSize(updateExpression, path -> parsePath(path, expressionAttrNames),
                    expressionAttrValues).ifPresent(DynamoDbService::requireUpdateStatementWithinSizeLimit);
        }

        if (updateExpression != null) {
            requireKnownIndexKeyTypes(table, updateExpression, expressionAttrNames, expressionAttrValues);
        }

        return withItemLock(storageKey, itemKey, () -> {
            if (singleItemWrite) {
                transactionConflicts.rejectSingleItemWrite(scopedItemsKey(storageKey), itemKey);
            }
            ConcurrentSkipListMap<String, JsonNode> items = itemsFor(storageKey, stagedItems, true);

            // Get existing item or create new one from key
            JsonNode existing = items.get(itemKey);

            if (conditionExpression != null) {
                evaluateCondition(existing, conditionExpression, expressionAttrNames, expressionAttrValues, returnValuesOnConditionCheckFailure);
            }
            if (existingItemCheck != null) {
                existingItemCheck.accept(existing);
            }

            ObjectNode item;
            if (existing != null) {
                item = (ObjectNode) existing.deepCopy();
            } else {
                item = (ObjectNode) key.deepCopy();
            }

            ArrayList<String> touchedPaths = new ArrayList<String>();
            // Apply UpdateExpression (modern format: "SET #n = :val, age = :age REMOVE attr")
            if (updateExpression != null) {
                applyUpdateExpression(item, updateExpression, expressionAttrNames, expressionAttrValues, touchedPaths);
            }
            // Apply attribute updates (legacy format: AttributeUpdates)
            else if (attributeUpdates != null && attributeUpdates.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = attributeUpdates.properties().iterator();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    String attrName = entry.getKey();
                    touchedPaths.add(attrName);
                    JsonNode update = entry.getValue();
                    String action = update.has("Action") ? JsonNodes.asText(update.get("Action")) : "PUT";
                    JsonNode value = update.get("Value");

                    switch (action) {
                        case "PUT" -> { if (value != null) item.set(attrName, value); }
                        case "DELETE" -> {
                            if (value == null) {
                                item.remove(attrName);
                            } else {
                                // Remove elements from a set
                                JsonNode curAttr = item.get(attrName);
                                if (curAttr != null) {
                                    for (String setType : new String[]{"SS", "NS", "BS"}) {
                                        if (curAttr.has(setType) && value.has(setType)) {
                                            Set<String> removeSet = new HashSet<>();
                                            for (JsonNode v : value.get(setType)) {
                                                removeSet.add(setMemberKey(setType, v));
                                            }
                                            ArrayNode newArr = objectMapper.createArrayNode();
                                            for (JsonNode v : curAttr.get(setType)) {
                                                if (!removeSet.contains(setMemberKey(setType, v))) {
                                                    newArr.add(v);
                                                }
                                            }
                                            if (newArr.isEmpty()) {
                                                item.remove(attrName);
                                            } else {
                                                ((ObjectNode) curAttr).set(setType, newArr);
                                            }
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                        case "ADD" -> {
                            if (value != null) {
                                JsonNode curAttr = item.get(attrName);
                                if (value.has("N")) {
                                    BigDecimal delta = new BigDecimal(JsonNodes.asText(value.get("N")));
                                    BigDecimal current = curAttr != null && curAttr.has("N")
                                            ? new BigDecimal(JsonNodes.asText(curAttr.get("N"))) : BigDecimal.ZERO;
                                    BigDecimal sum = current.add(delta);
                                    DynamoDbNumberUtils.checkArithmeticResult(sum);
                                    ObjectNode numNode = objectMapper.createObjectNode();
                                    numNode.put("N", sum.stripTrailingZeros().toPlainString());
                                    item.set(attrName, numNode);
                                } else {
                                    // Add elements to a set
                                    for (String setType : new String[]{"SS", "NS", "BS"}) {
                                        if (value.has(setType)) {
                                            if (curAttr == null || !curAttr.has(setType)) {
                                                item.set(attrName, value);
                                            } else {
                                                Set<String> existingSet = new LinkedHashSet<>();
                                                for (JsonNode v : curAttr.get(setType)) {
                                                    existingSet.add(setMemberKey(setType, v));
                                                }
                                                for (JsonNode v : value.get(setType)) {
                                                    existingSet.add(setMemberKey(setType, v));
                                                }
                                                ArrayNode newArr = objectMapper.createArrayNode();
                                                for (String s : existingSet) newArr.add(s);
                                                ((ObjectNode) curAttr).set(setType, newArr);
                                            }
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item.setAll(DynamoDbNumberUtils.normalizeNumbersInItem(item));

            // Reject any attempt to modify a key attribute
            validateKeyNotModified(table, key, item);
            requireItemNestingWithinLimit(item);

            // AWS validates index key values against the item the update produces.
            validateIndexKeyTypes(table, item, updateExpression != null
                    ? IndexKeyWrite.UPDATE_EXPRESSION : IndexKeyWrite.ATTRIBUTE_UPDATES);

            requireUpdatedItemWithinSizeLimit(item);

            // AWS stores nothing for an update that only removes from a key with no item.
            boolean storesNothing = existing == null
                    && (updateExpression != null || (attributeUpdates != null && attributeUpdates.isObject()
                            && !attributeUpdates.isEmpty()))
                    && item.size() == key.size();
            if (storesNothing) {
                return new UpdateResult(null, existing, touchedOf(touchedPaths, existing, item, updateExpression,
                        expressionAttrNames));
            }

            if (stagedItems == null) {
                pointInTimeRecovery.recordItem(regionResolver.getAccountId(), storageKey, table, itemKey, existing);
            }
            items.put(itemKey, item);
            if (shouldPersist) {
                persistItem(storageKey, itemKey);
            }
            LOG.tracev("Updated item in {0}: key={1} updateExpression={2} item={3}",
                    canonicalTableName, itemKey, updateExpression, item);

            // Captured in request scope on purpose: this event may be deferred to the batch drain,
            // and resolving the account inside the lambda would fall back to the default account,
            // which is the ambient-account bug this commit exists to remove.
            String ownerAccountId = regionResolver.getAccountId();
            String eventName = existing == null ? "INSERT" : "MODIFY";
            Runnable streamEvent = () -> {
                if (streamService != null) {
                    streamService.captureEvent(eventName, existing, item, table, region);
                }
                if (kinesisForwarder != null) {
                    kinesisForwarder.forward(eventName, existing, item, table, region, ownerAccountId);
                }
            };
            if (deferredStreamEvents != null) {
                deferredStreamEvents.accept(streamEvent);
            } else {
                streamEvent.run();
            }

            return new UpdateResult(item, existing, touchedOf(touchedPaths, existing, item, updateExpression,
                    expressionAttrNames));
        });
    }

    private List<TouchedPath> touchedOf(List<String> touchedPaths, JsonNode existing, JsonNode item,
                                        String updateExpression, JsonNode expressionAttrNames) {
        List<TouchedPath> touched = new ArrayList<>();
        for (String path : touchedPaths) {
            List<Object> tokens = pathTokens(path, updateExpression, expressionAttrNames);
            touched.add(new TouchedPath(tokens,
                    existing == null ? null : valueAtTokens(existing, tokens), valueAtTokens(item, tokens)));
        }
        return touched;
    }

    private List<Object> pathTokens(String path, String updateExpression, JsonNode expressionAttrNames) {
        return updateExpression != null ? parsePath(path, expressionAttrNames) : List.<Object>of(path);
    }

    static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    public QueryResult query(String tableName, JsonNode keyConditions,
                              JsonNode expressionAttrValues, String keyConditionExpression,
                              String filterExpression, Integer limit, String region) {
        return query(tableName, keyConditions, expressionAttrValues, keyConditionExpression,
                     filterExpression, limit, null, null, null, null, region);
    }

    public QueryResult query(String tableName, JsonNode keyConditions,
                              JsonNode expressionAttrValues, String keyConditionExpression,
                              String filterExpression, Integer limit, Boolean scanIndexForward, String indexName,
                              JsonNode exclusiveStartKey, JsonNode exprAttrNames, String region) {
        return query(tableName, keyConditions, expressionAttrValues, keyConditionExpression, filterExpression,
                limit, scanIndexForward, indexName, exclusiveStartKey, exprAttrNames, region, MAX_RESPONSE_BYTES,
                false);
    }

    QueryResult query(String tableName, JsonNode keyConditions,
                      JsonNode expressionAttrValues, String keyConditionExpression,
                      String filterExpression, Integer limit, Boolean scanIndexForward, String indexName,
                      JsonNode exclusiveStartKey, JsonNode exprAttrNames, String region, int maxBytes,
                      boolean fetchItems) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireActiveTable(storageKey);

        DynamoDbAccessPath accessPath = DynamoDbAccessPath.resolve(table, indexName);
        String partitionKeyValuePlaceholder = DynamoDbAccessPathValidator.validateQuery(
                table, accessPath, keyConditions, keyConditionExpression, filterExpression,
                null, exprAttrNames, expressionAttrValues);
        validateExclusiveStartKeyWithinQuery(exclusiveStartKey, table, accessPath, keyConditions,
                keyConditionExpression, expressionAttrValues, exprAttrNames);
        String pkName = accessPath.partitionKeyName();
        List<String> pkNames = accessPath.partitionKeyNames();
        String skName = accessPath.sortKeyName();
        List<String> sortKeyNames = accessPath.sortKeyNames();

        ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(scopedItemsKey(storageKey));
        if (items == null) {
            return new QueryResult(List.of(), 0, 0, null, 0, fetchItems ? List.of(0L) : List.of());
        }

        List<JsonNode> results = new ArrayList<>();
        List<JsonNode> partition = new ArrayList<>();

        if (keyConditions != null) {
            for (JsonNode item : queryCandidates(items, accessPath, comparisonAttribute(keyConditions.get(pkName)))) {
                boolean partitionKeyMatches = pkNames.stream().allMatch(name -> item.has(name)
                        && matchesAttributeValue(item.get(name), extractComparisonValue(keyConditions.get(name))));
                if (!partitionKeyMatches) continue;
                partition.add(item);
                if (skName != null && keyConditions.has(skName)) {
                    JsonNode skCondition = keyConditions.get(skName);
                    if (matchesKeyCondition(item.get(skName), skCondition)) {
                        results.add(item);
                    }
                } else {
                    results.add(item);
                }
            }
        } else if (keyConditionExpression != null) {
            results = queryWithExpression(items, accessPath, partitionKeyValuePlaceholder,
                    keyConditionExpression, expressionAttrValues, exprAttrNames, partition);
        }

        // Filter out items without GSI key attributes (sparse index behavior).
        // DynamoDB excludes items from a GSI if any key attribute is null/missing.
        if (accessPath.isIndex()) {
            results = results.stream().filter(accessPath::contains).toList();
        }

        Comparator<JsonNode> keyOrder = itemOrder(table, accessPath);
        int direction = Boolean.FALSE.equals(scanIndexForward) ? -1 : 1;
        if (accessPath.isIndex() || !sortKeyNames.isEmpty()) {
            results = new ArrayList<>(results);
            results.sort((a, b) -> direction * keyOrder.compare(a, b));
        }

        // ExclusiveStartKey is a position in key order, not a pointer to an item, so the
        // query resumes after it even when no item has that key any more.
        if (exclusiveStartKey != null) {
            results = results.stream()
                    .filter(item -> direction * keyOrder.compare(item, exclusiveStartKey) > 0)
                    .toList();
        }

        List<JsonNode> evaluatedItems = results;
        JsonNode lastEvaluatedKey = null;

        // DynamoDB returns the item that takes the page to 1 MB and ends the page after it.
        // With a fetch, it counts the index entries per storage page, which no client can see.
        // Floci counts each entry with its row.
        int accSize = 0;
        long billedBytes = 0;
        List<Long> fetchedBytes = new ArrayList<>();
        int included = -1;
        for (int i = 0; i < evaluatedItems.size(); i++) {
            JsonNode read = evaluatedItems.get(i);
            int sz = readItemSize(read, accessPath, table);
            accSize += sz;
            billedBytes += billedReadSize(read, accessPath, table, sz);
            if (fetchItems) {
                accSize += addFetch(fetchedBytes, table, read);
            }
            if ((limit != null && limit > 0 && i + 1 >= limit) || maxBytes <= accSize) {
                included = i + 1;
                break;
            }
        }
        if (included > 0) {
            JsonNode last = evaluatedItems.get(included - 1);
            boolean rangeEnded = included == evaluatedItems.size()
                    && endsKeyRange(partition, accessPath, last, (a, b) -> direction * keyOrder.compare(a, b),
                            () -> keyRangeInclusiveEnd(accessPath, keyConditions, keyConditionExpression,
                                    exprAttrNames, expressionAttrValues, direction > 0));
            if (!rangeEnded) {
                lastEvaluatedKey = buildKeyNode(table, last, accessPath);
            }
            evaluatedItems = new ArrayList<>(evaluatedItems.subList(0, included));
        }

        if (fetchItems && fetchedBytes.isEmpty()) {
            fetchedBytes.add(0L);
        }
        int scannedCount = evaluatedItems.size();

        // Parse only when there is an item to evaluate: an expression is still only read when an item reaches it.
        if (filterExpression != null && !evaluatedItems.isEmpty()) {
            ExpressionEvaluator.Expr filter = ExpressionEvaluator.parse(filterExpression);
            evaluatedItems = evaluatedItems.stream()
                    .filter(item -> ExpressionEvaluator.evaluate(filter, item, exprAttrNames, expressionAttrValues))
                    .toList();
        }

        LOG.tracev("Query on {0}: returned={1} scanned={2}",
                canonicalTableName, evaluatedItems.size(), scannedCount);
        return new QueryResult(evaluatedItems, scannedCount, billedBytes, lastEvaluatedKey, accSize, fetchedBytes);
    }

    // Order by the full (possibly composite) sort key, comparing each attribute in key-schema
    // order (floci-io/floci#1675). On an index, items whose index keys tie follow the hash of
    // their table key, and the table key itself settles a tie of that hash.
    private static Comparator<JsonNode> itemOrder(TableDefinition table, DynamoDbAccessPath accessPath) {
        List<String> sortKeyNames = accessPath.sortKeyNames();
        Comparator<JsonNode> sortKeyOrder = (a, b) -> compareKeyAttributes(a, b, sortKeyNames);
        if (!accessPath.isIndex()) {
            return sortKeyOrder;
        }
        List<String> orderKeyNames = new ArrayList<>(sortKeyNames);
        orderKeyNames.add(table.getPartitionKeyName());
        if (table.getSortKeyName() != null) {
            orderKeyNames.add(table.getSortKeyName());
        }
        return sortKeyOrder.thenComparing(DynamoDbKeyHash.indexTieOrder(table, accessPath))
                .thenComparing((a, b) -> compareKeyAttributes(a, b, orderKeyNames));
    }

    public ScanResult scan(String tableName, String filterExpression,
                            JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                            JsonNode scanFilter, Integer limit, JsonNode exclusiveStartKey, String region) {
        return scan(tableName, filterExpression, expressionAttrNames, expressionAttrValues,
                scanFilter, limit, exclusiveStartKey, null, region);
    }

    public ScanResult scan(String tableName, String filterExpression,
                            JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                            JsonNode scanFilter, Integer limit, JsonNode exclusiveStartKey,
                            String indexName, String region) {
        return scan(tableName, filterExpression, expressionAttrNames, expressionAttrValues,
                scanFilter, limit, exclusiveStartKey, indexName, null, null, region);
    }

    public ScanResult scan(String tableName, String filterExpression,
                            JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                            JsonNode scanFilter, Integer limit, JsonNode exclusiveStartKey,
                            String indexName, Integer segment, Integer totalSegments, String region) {
        return scan(tableName, filterExpression, expressionAttrNames, expressionAttrValues,
                scanFilter, limit, exclusiveStartKey, indexName, segment, totalSegments, "AND", region);
    }

    public ScanResult scan(String tableName, String filterExpression,
                            JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                            JsonNode scanFilter, Integer limit, JsonNode exclusiveStartKey,
                            String indexName, Integer segment, Integer totalSegments,
                            String conditionalOperator, String region) {
        return scan(tableName, filterExpression, expressionAttrNames, expressionAttrValues,
                scanFilter, limit, exclusiveStartKey, indexName, segment, totalSegments, conditionalOperator,
                region, false);
    }

    ScanResult scan(String tableName, String filterExpression,
                    JsonNode expressionAttrNames, JsonNode expressionAttrValues,
                    JsonNode scanFilter, Integer limit, JsonNode exclusiveStartKey,
                    String indexName, Integer segment, Integer totalSegments,
                    String conditionalOperator, String region, boolean fetchItems) {
        DynamoDbReservedWords.check(filterExpression, "FilterExpression");
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireActiveTable(storageKey);

        DynamoDbAccessPath accessPath = DynamoDbAccessPath.resolve(table, indexName);
        int partitions = DynamoDbKeyHash.partitionCount(table);
        boolean segmented = segment != null && totalSegments != null && totalSegments > 1;
        int segmentIndex = segmented ? segment : 0;
        int segmentCount = segmented ? totalSegments : 1;
        String segmentStart = DynamoDbKeyHash.rangeStart(segmentIndex, segmentCount);
        String segmentEnd = DynamoDbKeyHash.rangeEnd(segmentIndex, segmentCount);
        String startHash = exclusiveStartKey == null
                ? segmentStart : DynamoDbKeyHash.hex(exclusiveStartKey, accessPath.partitionKeyNames());
        if (startHash.compareTo(segmentStart) < 0 || segmentEnd.compareTo(startHash) < 0) {
            throw new AwsException("ValidationException",
                    "The provided starting key is invalid: Invalid ExclusiveStartKey. "
                    + "Please use ExclusiveStartKey with correct Segment. TotalSegments: "
                    + segmentCount + " Segment: " + segmentIndex, 400);
        }

        ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(scopedItemsKey(storageKey));
        if (items == null) {
            items = new ConcurrentSkipListMap<>();
        }

        Comparator<JsonNode> order = itemOrder(table, accessPath);
        Iterator<DynamoDbScanRows.Row> rows = DynamoDbScanRows.of(items, accessPath, order, segmentStart, segmentEnd,
                exclusiveStartKey, exclusiveStartKey == null ? null
                        : buildItemKeyFromNode(exclusiveStartKey, table.getPartitionKeyName(), table.getSortKeyName()));
        Map<Integer, Long> bytesByPartition = new HashMap<>();

        // Parsed when the first item is evaluated, so a scan that evaluates no item doesn't read it.
        ExpressionEvaluator.Expr filter = null;
        int totalScanned = 0;
        int accSize = 0;
        List<JsonNode> results = new ArrayList<>();
        List<Long> fetchedBytes = new ArrayList<>();
        JsonNode lastEvaluatedKey = null;
        String stoppedHash = null;
        int firstPartition = DynamoDbKeyHash.rangeOf(startHash, partitions);
        int currentPartition = firstPartition;
        String currentPartitionEnd = DynamoDbKeyHash.rangeEnd(currentPartition, partitions);
        // The rows of a secondary index are the items that hold every index key attribute, so
        // an item without one is never read, never counted, and can never anchor a cursor.
        while (rows.hasNext()) {
            DynamoDbScanRows.Row row = rows.next();
            JsonNode item = row.item();
            // Without a fetch, Scan reads and filters only what the index holds, so non-projected attributes never match.
            JsonNode entry = indexItem(item, accessPath, table);
            JsonNode filtered = fetchItems ? item : entry;
            int sz = DynamoDbItemSize.calculateItemSize(entry);
            accSize += sz;
            while (currentPartitionEnd.compareTo(row.hash()) < 0) {
                currentPartition++;
                currentPartitionEnd = DynamoDbKeyHash.rangeEnd(currentPartition, partitions);
            }
            bytesByPartition.merge(currentPartition,
                    billedReadSize(item, accessPath, table, sz), Long::sum);
            totalScanned++;
            if (fetchItems) {
                accSize += addFetch(fetchedBytes, table, item);
            }
            if (filterExpression != null && filter == null) {
                filter = ExpressionEvaluator.parse(filterExpression);
            }
            boolean matched = (filter == null
                    || ExpressionEvaluator.evaluate(filter, filtered, expressionAttrNames, expressionAttrValues))
                    && (scanFilter == null || matchesScanFilterPublic(filtered, scanFilter, conditionalOperator));
            if (matched) {
                results.add(item);
            }
            // Limit caps SCANNED items (those read), not matched items. DynamoDB does
            // not look ahead when it stops at a boundary: it surfaces a cursor even when
            // the boundary happens to be the last item of the result set. The client only
            // learns it reached the end when a follow-up request comes back without a
            // LastEvaluatedKey. The exception is the last item of a segment while the same
            // physical partition holds an item past the segment: AWS then returns no cursor.
            if ((limit != null && limit > 0 && totalScanned >= limit) || MAX_RESPONSE_BYTES <= accSize) {
                stoppedHash = row.hash();
                boolean segmentEnded = !rows.hasNext() && segmentIndex < segmentCount - 1
                        && DynamoDbScanRows.of(items, accessPath, order,
                                DynamoDbKeyHash.rangeStart(segmentIndex + 1, segmentCount),
                                DynamoDbKeyHash.rangeEnd(DynamoDbKeyHash.rangeOf(stoppedHash, partitions), partitions),
                                null, null).hasNext();
                if (!segmentEnded) {
                    lastEvaluatedKey = buildKeyNode(table, item, accessPath);
                }
                break;
            }
        }

        LOG.tracev("Scan on {0}: returned={1} scanned={2}",
                canonicalTableName, results.size(), totalScanned);
        // DynamoDB charges a page for every physical partition from the one that holds its start to the
        // one that holds its last item, or the last hash of the segment when the page ends it. A
        // partition without items read costs like 0 bytes.
        int lastPartition = DynamoDbKeyHash.rangeOf(stoppedHash == null ? segmentEnd : stoppedHash, partitions);
        List<Long> readBytes = IntStream.rangeClosed(firstPartition, lastPartition)
                .mapToObj(partition -> bytesByPartition.getOrDefault(partition, 0L)).toList();
        if (fetchItems) {
            IntStream.rangeClosed(firstPartition, lastPartition)
                    .filter(partition -> !bytesByPartition.containsKey(partition))
                    .forEach(partition -> fetchedBytes.add(0L));
        }
        return new ScanResult(results, totalScanned, readBytes, lastEvaluatedKey, fetchedBytes);
    }

    // A read served by a KEYS_ONLY or INCLUDE index is sized on the projection the
    // index stores, not on the full base item. Characterised on real AWS (us-east-1,
    // 2026-09-05): querying a 20KB item through a KEYS_ONLY GSI costs 0.5 units.
    private int readItemSize(JsonNode item, DynamoDbAccessPath accessPath, TableDefinition table) {
        return DynamoDbItemSize.calculateItemSize(indexItem(item, accessPath, table));
    }

    private static int addFetch(List<Long> fetchedBytes, TableDefinition table, JsonNode item) {
        int size = DynamoDbItemSize.calculateItemSize(item);
        fetchedBytes.add((long) DynamoDbItemSize.billedItemSize(table, item, size));
        return size;
    }

    private static JsonNode indexItem(JsonNode item, DynamoDbAccessPath accessPath, TableDefinition table) {
        if (!accessPath.isIndex() || "ALL".equals(accessPath.projectionType())) {
            return item;
        }
        return ProjectionEvaluator.trimToAttributes(
                (ObjectNode) item, accessPath.projectedAttributeNames(table));
    }

    // The 1 MB page counts the size above. The bill of a base table read counts a vector
    // attribute at its billed size, while an index read is billed on the copy the index holds.
    private static long billedReadSize(JsonNode item, DynamoDbAccessPath accessPath, TableDefinition table,
                                       int readSize) {
        return accessPath.isIndex() ? readSize : DynamoDbItemSize.billedItemSize(table, item, readSize);
    }

    public boolean matchesScanFilterPublic(JsonNode item, JsonNode scanFilter) {
        return matchesScanFilterPublic(item, scanFilter, "AND");
    }

    public boolean matchesKeyConditionPublic(JsonNode attrValue, JsonNode condition) {
        return matchesKeyCondition(attrValue, condition);
    }

    public boolean matchesScanFilterPublic(JsonNode item, JsonNode scanFilter, String conditionalOperator) {
        boolean useOr = "OR".equals(conditionalOperator);
        Iterator<Map.Entry<String, JsonNode>> fields = scanFilter.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String attrName = entry.getKey();
            JsonNode condition = entry.getValue();
            JsonNode attrValue = item.get(attrName);
            boolean matched = matchesKeyCondition(attrValue, condition);
            if (matched == useOr) {
                return useOr;
            }
        }
        return !useOr;
    }

    // --- Batch Operations ---

    public record BatchWriteResult(Map<String, List<JsonNode>> unprocessedItems) {}

    public BatchWriteResult batchWriteItem(Map<String, List<JsonNode>> requestItems, String region) {
        requireBatchWriteCount(requestItems);
        // Pre-validate all write requests before applying any mutation to memory or streams
        Map<String, Set<String>> requestedItemKeys = new HashMap<>();
        for (Map.Entry<String, List<JsonNode>> entry : requestItems.entrySet()) {
            String tableName = canonicalTableName(region, entry.getKey());
            String storageKey = regionKey(region, tableName);
            TableDefinition table = requireActiveTable(storageKey);
            Set<String> seenKeys = new HashSet<>();
            for (JsonNode writeRequest : entry.getValue()) {
                String itemKey;
                if (writeRequest.hasNonNull("PutRequest")) {
                    JsonNode item = writeRequest.get("PutRequest").get("Item");
                    if (item == null) {
                        throw new AwsException("ValidationException", "Item is required for PutRequest", 400);
                    }
                    JsonNode normalizedItem = DynamoDbNumberUtils.normalizeNumbersInItem(item);
                    DynamoDbItemSize.validateSize(normalizedItem);
                    itemKey = buildItemKey(table, normalizedItem, KeySurface.BATCH_WRITE);
                    validateIndexKeyTypes(table, normalizedItem, IndexKeyWrite.PUT);
                } else if (writeRequest.hasNonNull("DeleteRequest")) {
                    JsonNode key = writeRequest.get("DeleteRequest").get("Key");
                    if (key == null) {
                        throw new AwsException("ValidationException", "Key is required for DeleteRequest", 400);
                    }
                    itemKey = buildItemKey(table, key, KeySurface.BATCH_DELETE);
                } else {
                    continue;
                }
                if (!seenKeys.add(itemKey)) {
                    throw new AwsException("ValidationException",
                            "Provided list of item keys contains duplicates", 400);
                }
                requestedItemKeys.computeIfAbsent(storageKey, ignored -> new HashSet<>()).add(itemKey);
            }
        }

        // A store that writes single items saves each one inside its item lock, as PutItem does: a
        // pass after the locks are released could read an item, lose the race to a concurrent
        // write of the same key, and then save the stale copy over it. A whole-table store is
        // saved once at the end, as a copy of the live table.
        boolean persistEachItem = entryWritingItemStore() != null;
        Set<String> affectedStorageKeys = new LinkedHashSet<>();
        try {
            for (Map.Entry<String, List<JsonNode>> entry : requestItems.entrySet()) {
                String tableName = canonicalTableName(region, entry.getKey());
                String storageKey = regionKey(region, tableName);
                for (JsonNode writeRequest : entry.getValue()) {
                    if (writeRequest.hasNonNull("PutRequest")) {
                        JsonNode item = writeRequest.get("PutRequest").get("Item");
                        putItemInternal(tableName, item, null, null, null, region, "NONE", persistEachItem);
                        affectedStorageKeys.add(storageKey);
                    } else if (writeRequest.hasNonNull("DeleteRequest")) {
                        JsonNode key = writeRequest.get("DeleteRequest").get("Key");
                        deleteItemInternal(tableName, key, null, null, null, region, "NONE", persistEachItem);
                        affectedStorageKeys.add(storageKey);
                    }
                }
            }
        } finally {
            if (!persistEachItem) {
                persistItems(affectedStorageKeys, requestedItemKeys);
            }
        }
        return new BatchWriteResult(Map.of());
    }

    static void requireBatchWriteCount(Map<String, List<JsonNode>> requestItems) {
        DynamoDbBatchRequestItems.requireCount(requestItems.values().stream().mapToInt(List::size).sum(), 25,
                "BatchWriteItem");
    }

    public record BatchGetResult(Map<String, List<JsonNode>> responses, Map<String, JsonNode> unprocessedKeys) {}

    public BatchGetResult batchGetItem(Map<String, JsonNode> requestItems, String region) {
        Map<String, List<JsonNode>> responses = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : requestItems.entrySet()) {
            String tableNameOrArn = entry.getKey();
            String tableName = canonicalTableName(region, tableNameOrArn);
            JsonNode tableRequest = entry.getValue();
            JsonNode keys = tableRequest.get("Keys");
            List<JsonNode> tableItems = new ArrayList<>();
            if (keys != null && keys.isArray()) {
                for (JsonNode key : keys) {
                    JsonNode item = getItem(tableName, key, region);
                    if (item != null) {
                        tableItems.add(item);
                    }
                }
            }
            responses.put(tableNameOrArn, tableItems);
        }
        return new BatchGetResult(responses, Map.of());
    }

    // --- Transact Operations ---

    /**
     * Backward-compatible overload for callers that do not pass a ClientRequestToken.
     * The 4-arg variant is what {@link NativeDynamoDbJsonHandler#handleTransactWriteItems}
     * uses so the caller's ClientRequestToken is honoured.
     */
    public void transactWriteItems(List<JsonNode> transactItems, String region) {
        transactWriteItems(transactItems, region, null, null);
    }

    public TransactWriteResult transactWriteItems(List<JsonNode> transactItems, String region,
                                                  String clientRequestToken, JsonNode rawRequest) {
        // Idempotency check via ClientRequestToken — AWS contract:
        //   * Same token + same transaction        → no-op success (silently dedupe).
        //   * Same token + different transaction   → IdempotentParameterMismatchException.
        //   * No token, or expired token           → proceed normally.
        if (clientRequestToken == null || clientRequestToken.isEmpty() || rawRequest == null) {
            return new TransactWriteResult(applyTransactWrite(transactItems, region).writeCapacity(), false);
        }
        String cacheKey = regionResolver.getAccountId() + "::" + region + "::" + clientRequestToken;
        String requestHash = DynamoDbTransactionFingerprint.of(transactItems, rawRequest,
                name -> canonicalTableName(region, name));
        for (;;) {
            long nowNanos = System.nanoTime();
            IdempotencyEntry fresh = new IdempotencyEntry(requestHash, nowNanos, new CompletableFuture<>());
            // compute() is used so a concurrent replay of the same transaction collapses onto the
            // same entry without double-applying writes.
            IdempotencyEntry registered = txIdempotency.compute(cacheKey, (k, v) ->
                    v != null && nowNanos - v.insertedAtNanos() <= TX_IDEMPOTENCY_TTL_NANOS ? v : fresh);
            if (!registered.requestHash().equals(requestHash)) {
                throw new AwsException("IdempotentParameterMismatchException",
                        "Specified idempotent token was used with different request parameters within the idempotency window",
                        400);
            }
            if (registered == fresh) {
                // Best-effort eviction of stale entries.
                txIdempotency.entrySet().removeIf(e -> nowNanos - e.getValue().insertedAtNanos() > TX_IDEMPOTENCY_TTL_NANOS);
                try {
                    AppliedTransactWrite applied = applyTransactWrite(transactItems, region);
                    fresh.replayCapacity().complete(applied.replayCapacity());
                    return new TransactWriteResult(applied.writeCapacity(), false);
                } catch (RuntimeException e) {
                    // AWS keeps no token for a call that fails, so a retry runs the transaction again.
                    txIdempotency.remove(cacheKey, fresh);
                    fresh.replayCapacity().completeExceptionally(e);
                    throw e;
                }
            }
            // A replay that arrives while the first call is still running waits for its result.
            LOG.debugv("transactWriteItems: idempotent replay for token={0}", clientRequestToken);
            try {
                return new TransactWriteResult(registered.replayCapacity().join(), true);
            } catch (CompletionException e) {
                LOG.debugv("transactWriteItems: first call for token={0} failed, running it again", clientRequestToken);
            }
        }
    }

    private record AppliedTransactWrite(Map<String, DynamoDbWriteCapacity.Cost> writeCapacity,
                                        Map<String, DynamoDbWriteCapacity.Cost> replayCapacity) {}

    private AppliedTransactWrite applyTransactWrite(List<JsonNode> transactItems, String region) {
        requireKnownTransactIndexKeyTypes(transactItems, region);
        // Acquire every participant's item lock in a deterministic (storageKey, itemKey)
        // order before evaluating conditions or applying writes. Total-ordered acquisition
        // prevents deadlock across concurrent transactions; re-entrant locks let the inner
        // putItem/updateItem/deleteItem calls re-enter the same lock for free.
        //
        // Ordering compares storageKey and itemKey as separate tuple fields. The item key's
        // PK/SK segments are escaped before they are joined, so delimiter bytes inside a
        // user-supplied key cannot collapse distinct transaction participants.
        TreeMap<TransactParticipant, DynamoDbTransactionConflicts.Item> toAcquire = new TreeMap<>(PARTICIPANT_ORDER);
        Set<TransactParticipant> seenParticipants = new HashSet<>();
        List<TransactParticipant> memberParticipants = new ArrayList<>();
        for (JsonNode transactItem : transactItems) {
            TransactParticipant p = resolveParticipant(transactItem, region);
            memberParticipants.add(p);
            if (p == null) continue;
            if (!seenParticipants.add(p)) {
                throw new AwsException("ValidationException",
                        "Transaction request cannot include multiple operations on one item", 400);
            }
            toAcquire.putIfAbsent(p, scopedItem(p.storageKey, p.itemKey));
        }

        List<DynamoDbTransactionConflicts.Item> acquired = new ArrayList<>(toAcquire.size());
        List<DynamoDbTransactionConflicts.Item> held = List.of();
        long holdDeadline = 0;
        boolean committed = false;
        try {
            lockAll(toAcquire.values(), acquired);
            rejectHeldParticipants(memberParticipants);

            List<Runnable> pendingStreamEvents = new ArrayList<>();
            Set<String> affectedStorageKeys = new LinkedHashSet<>();
            Map<String, ConcurrentSkipListMap<String, JsonNode>> staged = new HashMap<>();
            for (TransactParticipant participant : toAcquire.keySet()) {
                ConcurrentSkipListMap<String, JsonNode> stagedTable =
                        staged.computeIfAbsent(participant.storageKey(), ignored -> new ConcurrentSkipListMap<>());
                ConcurrentSkipListMap<String, JsonNode> live = itemsByTable.get(scopedItemsKey(participant.storageKey()));
                if (live != null) {
                    JsonNode existing = live.get(participant.itemKey());
                    if (existing != null) {
                        stagedTable.put(participant.itemKey(), existing);
                    }
                }
            }

            List<TransactionCanceledException.CancellationReason> cancellationReasons = new ArrayList<>();
            boolean hasFailed = false;
            for (JsonNode transactItem : transactItems) {
                TransactionCanceledException.CancellationReason failReason =
                        evaluateTransactCondition(transactItem, region, staged);
                if (failReason == null) {
                    failReason = transactItemValidationFailure(transactItem, region, staged);
                }
                if (failReason != null) {
                    hasFailed = true;
                    cancellationReasons.add(failReason);
                } else {
                    cancellationReasons.add(new TransactionCanceledException.CancellationReason("", null));
                }
            }
            if (hasFailed) {
                throw new TransactionCanceledException(cancellationReasons);
            }
            held = List.copyOf(toAcquire.values());
            holdDeadline = transactionConflicts.hold(held);
            List<JsonNode> oldImages = stagedImages(memberParticipants, staged);
            for (JsonNode transactItem : transactItems) {
                if (transactItem.has("Put")) {
                    JsonNode put = transactItem.get("Put");
                    String tableName = JsonNodes.asText(put.path("TableName"));
                    String storageKey = regionKey(region, canonicalTableName(region, tableName));
                    putItemInternal(tableName, put.get("Item"), null, null, null, region, "NONE", false,
                            pendingStreamEvents::add, staged, null, false);
                    affectedStorageKeys.add(storageKey);
                } else if (transactItem.has("Delete")) {
                    JsonNode del = transactItem.get("Delete");
                    String tableName = JsonNodes.asText(del.path("TableName"));
                    String storageKey = regionKey(region, canonicalTableName(region, tableName));
                    deleteItemInternal(tableName, del.get("Key"), null, null, null, region, "NONE", false,
                            pendingStreamEvents::add, staged, null, false);
                    affectedStorageKeys.add(storageKey);
                } else if (transactItem.has("Update")) {
                    JsonNode upd = transactItem.get("Update");
                    String tableName = JsonNodes.asText(upd.path("TableName"));
                    String storageKey = regionKey(region, canonicalTableName(region, tableName));
                    updateItemInternal(tableName, upd.get("Key"), null,
                            upd.has("UpdateExpression") ? JsonNodes.asText(upd.get("UpdateExpression")) : null,
                            upd.has("ExpressionAttributeNames") ? upd.get("ExpressionAttributeNames") : null,
                            upd.has("ExpressionAttributeValues") ? upd.get("ExpressionAttributeValues") : null,
                            "NONE", null, region, "NONE", false, pendingStreamEvents::add, staged,
                            UpdateSizeRule.FINISHED_ITEM, null, false);
                    affectedStorageKeys.add(storageKey);
                }
            }
            List<JsonNode> newImages = stagedImages(memberParticipants, staged);
            Map<String, DynamoDbWriteCapacity.Cost> writeCapacity =
                    transactCapacity(transactItems, memberParticipants, oldImages, newImages, false);
            Map<String, DynamoDbWriteCapacity.Cost> replayCapacity =
                    transactCapacity(transactItems, memberParticipants, oldImages, newImages, true);

            // Each participant remains protected by the locks acquired above. Only participant
            // entries are committed, so concurrent writes to other items are never overwritten.
            for (TransactParticipant participant : toAcquire.keySet()) {
                ConcurrentSkipListMap<String, JsonNode> live = itemsByTable.computeIfAbsent(
                        scopedItemsKey(participant.storageKey()), ignored -> new ConcurrentSkipListMap<>());
                ConcurrentSkipListMap<String, JsonNode> stagedTable = staged.get(participant.storageKey());
                JsonNode value = stagedTable.get(participant.itemKey());
                JsonNode before = live.get(participant.itemKey());
                if (value != before) {
                    tableStore.get(participant.storageKey()).ifPresent(participantTable -> pointInTimeRecovery.recordItem(
                            regionResolver.getAccountId(), participant.storageKey(), participantTable,
                            participant.itemKey(), before));
                }
                if (value == null) {
                    live.remove(participant.itemKey());
                } else {
                    live.put(participant.itemKey(), value);
                }
            }
            Map<String, Set<String>> participantKeys = new HashMap<>();
            for (TransactParticipant participant : toAcquire.keySet()) {
                participantKeys.computeIfAbsent(participant.storageKey(), ignored -> new HashSet<>())
                        .add(participant.itemKey());
            }
            persistItems(affectedStorageKeys, participantKeys);
            for (Runnable streamEvent : pendingStreamEvents) {
                streamEvent.run();
            }
            holdDeadline = transactionConflicts.settle(held, holdDeadline);
            committed = true;
            return new AppliedTransactWrite(writeCapacity, replayCapacity);
        } finally {
            unlockAll(acquired);
            transactionConflicts.release(held, holdDeadline, committed);
        }
    }

    private void lockAll(Collection<DynamoDbTransactionConflicts.Item> inParticipantOrder,
                         List<DynamoDbTransactionConflicts.Item> acquired) {
        for (DynamoDbTransactionConflicts.Item item : inParticipantOrder) {
            itemLocks.lock(item);
            acquired.add(item);
        }
    }

    private void unlockAll(List<DynamoDbTransactionConflicts.Item> acquired) {
        acquired.reversed().forEach(itemLocks::unlock);
    }

    /**
     * With transaction conflicts emulated, cancels a write transaction one of whose items another write
     * transaction holds, with {@code TransactionConflict} at that item, before any condition is evaluated.
     */
    private void rejectHeldParticipants(List<TransactParticipant> memberParticipants) {
        if (!transactionConflicts.enabled()) {
            return;
        }
        List<TransactionCanceledException.CancellationReason> reasons = new ArrayList<>();
        boolean conflicted = false;
        for (TransactParticipant participant : memberParticipants) {
            if (participant != null
                    && transactionConflicts.busy(scopedItemsKey(participant.storageKey()), participant.itemKey())) {
                conflicted = true;
                reasons.add(new TransactionCanceledException.CancellationReason(
                        DynamoDbTransactionConflicts.REASON, null, DynamoDbTransactionConflicts.MESSAGE));
            } else {
                reasons.add(new TransactionCanceledException.CancellationReason("", null));
            }
        }
        if (conflicted) {
            throw new TransactionCanceledException(reasons);
        }
    }

    private static List<JsonNode> stagedImages(List<TransactParticipant> participants,
                                               Map<String, ConcurrentSkipListMap<String, JsonNode>> staged) {
        List<JsonNode> images = new ArrayList<>();
        for (TransactParticipant participant : participants) {
            images.add(participant == null ? null : staged.get(participant.storageKey()).get(participant.itemKey()));
        }
        return images;
    }

    private Map<String, DynamoDbWriteCapacity.Cost> transactCapacity(List<JsonNode> transactItems,
            List<TransactParticipant> participants, List<JsonNode> oldImages, List<JsonNode> newImages,
            boolean replay) {
        Map<String, DynamoDbWriteCapacity.Cost> byTable = new LinkedHashMap<>();
        for (int i = 0; i < transactItems.size(); i++) {
            TransactParticipant participant = participants.get(i);
            if (participant == null) {
                continue;
            }
            JsonNode oldItem = oldImages.get(i);
            JsonNode newItem = newImages.get(i);
            TableDefinition table = requireActiveTable(participant.storageKey());
            DynamoDbWriteCapacity.Cost cost;
            if (replay) {
                cost = DynamoDbTransactCapacity.read(table, oldItem, newItem);
            } else if (transactItems.get(i).has("ConditionCheck")) {
                cost = DynamoDbTransactCapacity.conditionCheck(table, oldItem);
            } else {
                cost = DynamoDbTransactCapacity.write(table, oldItem, newItem);
            }
            byTable.merge(participant.tableName(), cost, DynamoDbWriteCapacity.Cost::plus);
        }
        return byTable;
    }

    private record TransactParticipant(String storageKey, String itemKey, String tableName) {}

    private static final Comparator<TransactParticipant> PARTICIPANT_ORDER =
            Comparator.comparing(TransactParticipant::storageKey)
                    .thenComparing(TransactParticipant::itemKey);

    private TransactParticipant resolveParticipant(JsonNode transactItem, String region) {
        JsonNode target;
        boolean isPut = false;
        if (transactItem.has("Put")) {
            target = transactItem.get("Put");
            isPut = true;
        } else if (transactItem.has("Delete")) {
            target = transactItem.get("Delete");
        } else if (transactItem.has("Update")) {
            target = transactItem.get("Update");
        } else if (transactItem.has("ConditionCheck")) {
            target = transactItem.get("ConditionCheck");
        } else if (transactItem.has("Get")) {
            target = transactItem.get("Get");
        } else {
            return null;
        }

        String tableName = canonicalTableName(region, JsonNodes.asText(target.path("TableName")));
        JsonNode keyOrItem = isPut ? target.get("Item") : target.get("Key");
        if (keyOrItem == null) {
            return null;
        }

        String storageKey = regionKey(region, tableName);
        TableDefinition table = requireActiveTable(storageKey);
        String itemKey = buildItemKey(table, keyOrItem);
        return new TransactParticipant(storageKey, itemKey, tableName);
    }

    // AWS looks up every member's table first, in order. Then it walks the members in order.
    // A Put checks its item size, then its key. Any other member checks its key, then an Update
    // checks its statement size. A key mismatch cancels with that member's reason alone. An
    // oversized item or statement fails the whole request. All of this runs before the duplicate
    // item check and before any condition. An empty key value still fails the whole request.
    void validateTransactMemberKeysAndSizes(List<JsonNode> transactItems, String region) {
        for (JsonNode transactItem : transactItems) {
            JsonNode target = transactTarget(transactItem);
            if (target != null) {
                requireActiveTable(regionKey(region, canonicalTableName(region, JsonNodes.asText(target.path("TableName")))));
            }
        }
        for (int i = 0; i < transactItems.size(); i++) {
            try {
                validateTransactMember(transactItems.get(i), region);
            } catch (KeySchemaMismatchException e) {
                throw cancelledByMember(transactItems.size(), i, e.getMessage());
            }
        }
    }

    // ExecuteTransaction has no member stage of its own, and these come before every condition.
    private void requireKnownTransactIndexKeyTypes(List<JsonNode> transactItems, String region) {
        for (int i = 0; i < transactItems.size(); i++) {
            JsonNode update = transactItems.get(i).get("Update");
            if (update == null || !update.has("UpdateExpression")) {
                continue;
            }
            TableDefinition table = requireActiveTable(
                    regionKey(region, canonicalTableName(region, JsonNodes.asText(update.path("TableName")))));
            try {
                requireKnownIndexKeyTypes(table, JsonNodes.asText(update.get("UpdateExpression")),
                        update.get("ExpressionAttributeNames"), update.get("ExpressionAttributeValues"));
            } catch (KeySchemaMismatchException e) {
                throw cancelledByMember(transactItems.size(), i, e.getMessage());
            }
        }
    }

    private static JsonNode transactTarget(JsonNode transactItem) {
        return transactItem.has("Put") ? transactItem.get("Put")
                : transactItem.has("Update") ? transactItem.get("Update")
                : transactItem.has("Delete") ? transactItem.get("Delete")
                : transactItem.get("ConditionCheck");
    }

    private void validateTransactMember(JsonNode transactItem, String region) {
        boolean isPut = transactItem.has("Put");
        JsonNode target = transactTarget(transactItem);
        JsonNode key = target == null ? null : target.get(isPut ? "Item" : "Key");
        if (key == null) {
            return;
        }
        if (isPut) {
            DynamoDbItemSize.validateSize(DynamoDbNumberUtils.normalizeNumbersInItem(key));
        }
        String tableName = canonicalTableName(region, JsonNodes.asText(target.path("TableName")));
        TableDefinition table = requireActiveTable(regionKey(region, tableName));
        List<String> keyNames = table.getSortKeyName() == null
                ? List.of(table.getPartitionKeyName())
                : List.of(table.getPartitionKeyName(), table.getSortKeyName());
        for (String keyName : keyNames) {
            if (!key.has(keyName)) {
                throw new KeySchemaMismatchException(isPut
                        ? "One or more parameter values were invalid: Missing the key " + keyName + " in the item"
                        : "The provided key element does not match the schema");
            }
        }
        buildItemKey(table, key, isPut ? KeySurface.ITEM_BODY : KeySurface.KEY_ARGUMENT);
        if (isPut) {
            validateIndexKeyTypes(table, key, IndexKeyWrite.PUT);
        } else if (transactItem.has("Update") && target.has("UpdateExpression")) {
            JsonNode names = target.get("ExpressionAttributeNames");
            DynamoDbItemSize.updateStatementSize(JsonNodes.asText(target.get("UpdateExpression")),
                    path -> parsePath(path, names), target.get("ExpressionAttributeValues"))
                    .ifPresent(DynamoDbService::requireUpdateStatementWithinSizeLimit);
            requireKnownIndexKeyTypes(table, JsonNodes.asText(target.get("UpdateExpression")), names,
                    target.get("ExpressionAttributeValues"));
        }
    }

    private static void requireItemNestingWithinLimit(JsonNode item) {
        if (!DynamoDbAttributeValueValidator.nestingWithinLimit(item)) {
            throw new ItemNestingExceededException();
        }
    }

    private static TransactionCanceledException cancelledByMember(int memberCount, int failedMember,
                                                                   String message) {
        List<TransactionCanceledException.CancellationReason> reasons = new ArrayList<>();
        for (int i = 0; i < memberCount; i++) {
            reasons.add(i == failedMember
                    ? new TransactionCanceledException.CancellationReason("ValidationError", null, message)
                    : new TransactionCanceledException.CancellationReason("", null));
        }
        return new TransactionCanceledException(reasons);
    }

    private TransactionCanceledException.CancellationReason transactItemValidationFailure(
            JsonNode transactItem, String region,
            Map<String, ConcurrentSkipListMap<String, JsonNode>> staged) {
        try {
            validateTransactItem(transactItem, region, staged);
            return null;
        } catch (KeySchemaMismatchException | ItemNestingExceededException | UpdatedItemTooLargeException
                 | UpdateOperandException e) {
            return new TransactionCanceledException.CancellationReason("ValidationError", null, e.getMessage());
        }
    }

    private TransactionCanceledException.CancellationReason evaluateTransactCondition(JsonNode transactItem, String region) {
        return evaluateTransactCondition(transactItem, region, null);
    }

    private TransactionCanceledException.CancellationReason evaluateTransactCondition(
            JsonNode transactItem, String region,
            Map<String, ConcurrentSkipListMap<String, JsonNode>> stagedItems) {
        JsonNode target;
        if (transactItem.has("Put")) {
            target = transactItem.get("Put");
        } else if (transactItem.has("Delete")) {
            target = transactItem.get("Delete");
        } else if (transactItem.has("Update")) {
            target = transactItem.get("Update");
        } else if (transactItem.has("ConditionCheck")) {
            target = transactItem.get("ConditionCheck");
        } else {
            return null;
        }

        String conditionExpression = target.has("ConditionExpression")
                ? JsonNodes.asText(target.get("ConditionExpression")) : null;
        if (conditionExpression == null) {
            return null;
        }
        String returnValuesOnConditionCheckFailure = target.has("ReturnValuesOnConditionCheckFailure")
                ? JsonNodes.asText(target.get("ReturnValuesOnConditionCheckFailure")) : null;

        String tableName = JsonNodes.asText(target.path("TableName"));
        String canonicalTableName = canonicalTableName(region, tableName);
        JsonNode key = transactItem.has("Put") ? target.get("Item") : target.get("Key");
        JsonNode exprAttrNames = target.has("ExpressionAttributeNames") ? target.get("ExpressionAttributeNames") : null;
        JsonNode exprAttrValues = target.has("ExpressionAttributeValues") ? target.get("ExpressionAttributeValues") : null;

        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireActiveTable(storageKey);

        String itemKey = buildItemKey(table, key);
        ConcurrentSkipListMap<String, JsonNode> tableItems = itemsFor(storageKey, stagedItems, false);
        JsonNode existing = tableItems != null ? tableItems.get(itemKey) : null;

        try {
            evaluateCondition(existing, conditionExpression, exprAttrNames, exprAttrValues, returnValuesOnConditionCheckFailure);
            return null;
        } catch (ConditionalCheckFailedException e) {
            return new TransactionCanceledException.CancellationReason("ConditionalCheckFailed", e.getItem());
        } catch (AwsException e) {
            return new TransactionCanceledException.CancellationReason(e.getMessage(), null);
        }
    }

    private void validateKeyNotModified(TableDefinition table, JsonNode key, JsonNode item) {
        String pkName = table.getPartitionKeyName();
        JsonNode origPk = key.get(pkName);
        JsonNode newPk = item.get(pkName);
        if (newPk != null) {
            validateAttributeValueShape(newPk);
        }
        if (origPk != null && (newPk == null || !attributeValuesEqual(origPk, newPk))) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Cannot update attribute " + pkName
                    + ". This attribute is part of the key", 400);
        }
        String skName = table.getSortKeyName();
        if (skName != null) {
            JsonNode origSk = key.get(skName);
            JsonNode newSk = item.get(skName);
            if (newSk != null) {
                validateAttributeValueShape(newSk);
            }
            if (origSk != null && (newSk == null || !attributeValuesEqual(origSk, newSk))) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Cannot update attribute " + skName
                        + ". This attribute is part of the key", 400);
            }
        }
    }

    private void validateTransactItem(JsonNode transactItem, String region) {
        validateTransactItem(transactItem, region, null);
    }

    private void validateTransactItem(JsonNode transactItem, String region,
                                      Map<String, ConcurrentSkipListMap<String, JsonNode>> stagedItems) {
        if (transactItem.has("Put")) {
            JsonNode put = transactItem.get("Put");
            String tableName = canonicalTableName(region, JsonNodes.asText(put.path("TableName")));
            String storageKey = regionKey(region, tableName);
            TableDefinition table = requireActiveTable(storageKey);
            JsonNode item = put.get("Item");
            if (item == null) {
                throw new AwsException("ValidationException", "Item is required for Put", 400);
            }
            JsonNode normalizedItem = DynamoDbNumberUtils.normalizeNumbersInItem(item);
            DynamoDbItemSize.validateSize(normalizedItem);
            buildItemKey(table, normalizedItem);
            validateIndexKeyTypes(table, normalizedItem, IndexKeyWrite.PUT);
            requireItemNestingWithinLimit(normalizedItem);
        } else if (transactItem.has("Delete")) {
            JsonNode del = transactItem.get("Delete");
            String tableName = canonicalTableName(region, JsonNodes.asText(del.path("TableName")));
            String storageKey = regionKey(region, tableName);
            TableDefinition table = requireActiveTable(storageKey);
            JsonNode key = del.get("Key");
            if (key == null) {
                throw new AwsException("ValidationException", "Key is required for Delete", 400);
            }
            buildItemKey(table, key, true);
        } else if (transactItem.has("Update")) {
            JsonNode upd = transactItem.get("Update");
            String tableName = canonicalTableName(region, JsonNodes.asText(upd.path("TableName")));
            String storageKey = regionKey(region, tableName);
            TableDefinition table = requireActiveTable(storageKey);
            JsonNode key = upd.get("Key");
            if (key == null) {
                throw new AwsException("ValidationException", "Key is required for Update", 400);
            }
            String itemKey = buildItemKey(table, key, true);
            ConcurrentSkipListMap<String, JsonNode> items = itemsFor(storageKey, stagedItems, false);
            JsonNode existing = items != null ? items.get(itemKey) : null;
            ObjectNode item = existing != null ? (ObjectNode) existing.deepCopy() : (ObjectNode) key.deepCopy();

            String updateExpression = upd.has("UpdateExpression") ? JsonNodes.asText(upd.get("UpdateExpression")) : null;
            JsonNode exprAttrNames = upd.has("ExpressionAttributeNames") ? upd.get("ExpressionAttributeNames") : null;
            JsonNode exprAttrValues = upd.has("ExpressionAttributeValues") ? upd.get("ExpressionAttributeValues") : null;
            if (updateExpression != null) {
                if (!updateExpression.isEmpty()) {
                    DynamoDbUpdateExpressionSyntax.checkPaths(updateExpression, exprAttrNames);
                }
                applyUpdateExpression(item, updateExpression, exprAttrNames, exprAttrValues);
            }
            validateKeyNotModified(table, key, item);
            requireItemNestingWithinLimit(item);
            validateIndexKeyTypes(table, item, IndexKeyWrite.UPDATE_EXPRESSION);
            requireUpdatedItemWithinSizeLimit(item);
        }
    }

    private static void requireUpdatedItemWithinSizeLimit(JsonNode item) {
        if (!DynamoDbItemSize.updatedItemWithinLimit(item)) {
            throw new UpdatedItemTooLargeException();
        }
    }

    private static void requireUpdateStatementWithinSizeLimit(int statementSize) {
        if (!DynamoDbItemSize.updateStatementWithinLimit(statementSize)) {
            throw new UpdatedItemTooLargeException();
        }
    }

    public TransactGetResult transactGetItems(List<JsonNode> transactItems, String region) {
        TreeMap<TransactParticipant, DynamoDbTransactionConflicts.Item> toAcquire = new TreeMap<>(PARTICIPANT_ORDER);
        for (JsonNode transactItem : transactItems) {
            try {
                TransactParticipant participant = resolveParticipant(transactItem, region);
                if (participant != null) {
                    toAcquire.putIfAbsent(participant, scopedItem(participant.storageKey(), participant.itemKey()));
                }
            } catch (AwsException ignored) {
                // readTransactItems meets the same error and reports it.
            }
        }
        List<DynamoDbTransactionConflicts.Item> acquired = new ArrayList<>(toAcquire.size());
        try {
            lockAll(toAcquire.values(), acquired);
            return readTransactItems(transactItems, region);
        } finally {
            unlockAll(acquired);
        }
    }

    private TransactGetResult readTransactItems(List<JsonNode> transactItems, String region) {
        List<JsonNode> results = new ArrayList<>();
        Map<String, DynamoDbWriteCapacity.Cost> capacity = new LinkedHashMap<>();
        List<TransactionCanceledException.CancellationReason> cancelReasons = new ArrayList<>();
        boolean hasCancelled = false;

        for (JsonNode transactItem : transactItems) {
            if (transactItem.has("Get")) {
                JsonNode get = transactItem.get("Get");
                String tableName = JsonNodes.asText(get.path("TableName"));
                JsonNode key = get.get("Key");
                try {
                    JsonNode item = getItem(tableName, key, region);
                    TableDefinition table = requireTableForItemCall(tableName, region);
                    String itemsKey = scopedItemsKey(regionKey(region, canonicalTableName(region, tableName)));
                    if (transactionConflicts.busy(itemsKey, buildItemKey(table, key, true))) {
                        hasCancelled = true;
                        results.add(null);
                        cancelReasons.add(new TransactionCanceledException.CancellationReason(
                                DynamoDbTransactionConflicts.REASON, null, DynamoDbTransactionConflicts.MESSAGE));
                        continue;
                    }
                    results.add(projectTransactGet(item, get));
                    capacity.merge(canonicalTableName(region, tableName),
                            DynamoDbTransactCapacity.read(table, item, null),
                            DynamoDbWriteCapacity.Cost::plus);
                    cancelReasons.add(new TransactionCanceledException.CancellationReason("", null));
                } catch (AwsException e) {
                    if ("ValidationException".equals(e.getErrorCode())) {
                        hasCancelled = true;
                        results.add(null);
                        cancelReasons.add(new TransactionCanceledException.CancellationReason("ValidationError", null));
                    } else {
                        throw e;
                    }
                }
            } else {
                results.add(null);
                cancelReasons.add(new TransactionCanceledException.CancellationReason("", null));
            }
        }

        if (hasCancelled) {
            throw new TransactionCanceledException(cancelReasons);
        }

        return new TransactGetResult(results, capacity);
    }

    /**
     * GetItem and BatchGetItem keep an empty Item when the projection matches nothing.
     * TransactGetItems omits it.
     */
    private JsonNode projectTransactGet(JsonNode item, JsonNode get) {
        String projectionExpression = get.path("ProjectionExpression").stringValue(null);
        if (item == null || projectionExpression == null) {
            return item;
        }
        ObjectNode projected = ProjectionEvaluator.project(item, projectionExpression,
                get.has("ExpressionAttributeNames") ? get.get("ExpressionAttributeNames") : null);
        return projected.isEmpty() ? null : projected;
    }

    // --- UpdateTable ---

    public TableDefinition updateTable(String tableName, Long readCapacity, Long writeCapacity, String region) {
        return updateTable(tableName, readCapacity, writeCapacity, List.of(), List.of(), List.of(), region);
    }

    public TableDefinition updateTable(String tableName, Long readCapacity, Long writeCapacity,
                                        List<GlobalSecondaryIndex> gsiCreates, List<String> gsiDeletes,
                                        List<AttributeDefinition> newAttrDefs, String region) {
        return updateTable(tableName, readCapacity, writeCapacity, gsiCreates, gsiDeletes,
                           newAttrDefs, List.of(), List.of(), null, region);
    }

    public TableDefinition updateTable(String tableName, Long readCapacity, Long writeCapacity,
                                        List<GlobalSecondaryIndex> gsiCreates, List<String> gsiDeletes,
                                        List<AttributeDefinition> newAttrDefs,
                                        List<VectorIndexCreate> vectorCreates, List<String> vectorDeletes,
                                        String billingMode, String region) {
        return updateTable(tableName, readCapacity, writeCapacity, gsiCreates, gsiDeletes, List.of(),
                           newAttrDefs, vectorCreates, vectorDeletes, billingMode, region, false);
    }

    /** @param gsiUpdates the index throughput changes, which the caller applies after this returns */
    public TableDefinition updateTable(String tableName, Long readCapacity, Long writeCapacity,
                                        List<GlobalSecondaryIndex> gsiCreates, List<String> gsiDeletes,
                                        List<GsiThroughputUpdate> gsiUpdates,
                                        List<AttributeDefinition> newAttrDefs,
                                        List<VectorIndexCreate> vectorCreates, List<String> vectorDeletes,
                                        String billingMode, String region, boolean fromApi) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        requireNotCreatingOrDeleting(table);
        settleVectorIndexes(storageKey, table);
        List<VectorIndexCreate> vectorIndexCreates = vectorCreates != null ? vectorCreates : List.of();
        List<String> vectorIndexDeletes = vectorDeletes != null ? vectorDeletes : List.of();
        validateVectorIndexMembers(vectorIndexCreates);
        requireOnlineIndexOperations(table, gsiCreates, gsiDeletes, vectorIndexCreates, vectorIndexDeletes);

        if (readCapacity != null && readCapacity <= 0) {
            throw new AwsException("ValidationException",
                    "The parameter 'ProvisionedThroughput.ReadCapacityUnits' must be greater than 0", 400);
        }
        if (writeCapacity != null && writeCapacity <= 0) {
            throw new AwsException("ValidationException",
                    "The parameter 'ProvisionedThroughput.WriteCapacityUnits' must be greater than 0", 400);
        }
        DynamoDbCapacityQuotas.requireWithinTableQuota(readCapacity, writeCapacity, region);
        if (readCapacity != null && writeCapacity != null
                && "PROVISIONED".equals(table.getBillingMode())
                && readCapacity.equals(table.getProvisionedThroughput().getReadCapacityUnits())
                && writeCapacity.equals(table.getProvisionedThroughput().getWriteCapacityUnits())) {
            throw new AwsException("ValidationException",
                    "The provisioned throughput for the table will not change. "
                    + "The requested value equals the current value.", 400);
        }

        for (GlobalSecondaryIndex newGsi : gsiCreates) {
            if (table.findGsi(newGsi.getIndexName()).isPresent()) {
                throw new AwsException("ValidationException",
                        "GSI " + newGsi.getIndexName() + " already exists", 400);
            }
        }

        // A new index's key attributes must all appear in the request's own AttributeDefinitions.
        // The definitions already stored on the table do not satisfy this, even for an attribute
        // the table key uses.
        Set<String> requestAttrs = new HashSet<>();
        if (newAttrDefs != null) {
            newAttrDefs.forEach(ad -> requestAttrs.add(ad.getAttributeName()));
        }
        for (GlobalSecondaryIndex newGsi : gsiCreates) {
            for (KeySchemaElement k : newGsi.getKeySchema()) {
                if (!requestAttrs.contains(k.getAttributeName())) {
                    throw new AwsException("ValidationException",
                            "Attribute: " + k.getAttributeName() + " is not defined in AttributeDefinitions", 400);
                }
            }
            validateGsiKeySchemaArity(newGsi);
        }

        for (String gsiName : gsiDeletes) {
            if (table.findGsi(gsiName).isEmpty()) {
                throw missingGsi(gsiName, table.getTableName());
            }
        }

        List<AttributeDefinition> knownAttrDefs = new ArrayList<>(table.getAttributeDefinitions());
        if (newAttrDefs != null) {
            knownAttrDefs.addAll(newAttrDefs);
        }
        String newBillingMode = billingMode != null ? billingMode : table.getBillingMode();
        validateVectorIndexUpdates(table, vectorIndexCreates, vectorIndexDeletes, knownAttrDefs, newBillingMode);
        if (!"PAY_PER_REQUEST".equals(newBillingMode)) {
            DynamoDbCapacityQuotas.requireUpdateWithinQuotas(table, readCapacity, writeCapacity, gsiCreates,
                    gsiDeletes, gsiUpdates, reservedCapacity(region), region);
        }

        String currentBilling = table.getBillingMode() != null ? table.getBillingMode() : "PROVISIONED";
        boolean billingSwitch = billingMode != null && !billingMode.equals(currentBilling);
        boolean iopsChange = readCapacity != null || writeCapacity != null || billingSwitch;
        if (iopsChange) {
            // A table stored without warm throughput derives it from the capacity this change replaces.
            table.setWarmReadUnitsPerSecond(table.getWarmReadUnitsPerSecond());
            table.setWarmWriteUnitsPerSecond(table.getWarmWriteUnitsPerSecond());
        }
        ProvisionedThroughput throughput = table.getProvisionedThroughput();
        if (readCapacity != null) {
            throughput.setPendingReadCapacityUnits(readCapacity);
        }
        if (writeCapacity != null) {
            throughput.setPendingWriteCapacityUnits(writeCapacity);
        }
        if (billingSwitch) {
            table.setBillingMode(billingMode);
            if ("PAY_PER_REQUEST".equals(billingMode)) {
                throughput.setPendingReadCapacityUnits(0L);
                throughput.setPendingWriteCapacityUnits(0L);
            }
            // A billing switch shows its capacity at once. Only its warm throughput waits for the window.
            takePendingCapacity(throughput);
        }
        if (iopsChange) {
            table.setIopsUpdating(true);
            if (!fromApi || tableStateWindows.updatingMs() == 0) {
                applyPendingThroughput(table);
            }
        }

        for (String indexName : gsiDeletes) {
            table.getGlobalSecondaryIndexes().removeIf(g -> indexName.equals(g.getIndexName()));
            pendingWindows.remove(indexWindowKey(storageKey, indexName));
        }

        boolean allocation = fromApi && tableStateWindows.gsiAllocationMs() > 0;
        boolean backfill = fromApi && tableStateWindows.gsiBackfillMs() > 0;
        for (GlobalSecondaryIndex gsi : gsiCreates) {
            gsi.setIndexArn(table.getTableArn() + "/index/" + gsi.getIndexName());
            if (allocation || backfill) {
                gsi.setIndexStatus("CREATING");
                gsi.setBackfilling(!allocation);
            }
            table.getGlobalSecondaryIndexes().add(gsi);
        }
        if (allocation && !gsiCreates.isEmpty()) {
            table.setTableStatus("UPDATING");
        }

        for (String indexName : vectorIndexDeletes) {
            table.getVectorIndexes().removeIf(v -> indexName.equals(v.getIndexName()));
        }

        for (VectorIndexCreate create : vectorIndexCreates) {
            VectorIndex vectorIndex = create.index();
            vectorIndex.setIndexArn(table.getTableArn() + "/index/" + vectorIndex.getIndexName());
            vectorIndex.setIndexStatus("CREATING");
            vectorIndex.setCreationStartedAt(Instant.now());
            table.getVectorIndexes().add(vectorIndex);
        }
        if (!vectorIndexCreates.isEmpty()) {
            table.setTableStatus("UPDATING");
        }

        if (newAttrDefs != null && !newAttrDefs.isEmpty()) {
            List<AttributeDefinition> existing = table.getAttributeDefinitions();
            for (AttributeDefinition newDef : newAttrDefs) {
                boolean found = existing.stream()
                        .anyMatch(e -> e.getAttributeName().equals(newDef.getAttributeName()));
                if (!found) {
                    existing.add(newDef);
                }
            }
        }
        pruneUnusedAttributeDefinitions(table);

        tableStore.put(storageKey, table);
        LOG.infov("Updated table: {0} in region {1}", canonicalTableName, region);
        return table;
    }

    /**
     * Validates the {@code VectorIndexUpdates} of an UpdateTable request against the table's
     * current lifecycle state. The members and the online index limit are checked before, in
     * {@link #validateVectorIndexMembers} and {@link #requireOnlineIndexOperations}.
     */
    private void validateVectorIndexUpdates(TableDefinition table, List<VectorIndexCreate> creates,
                                            List<String> deletes,
                                            List<AttributeDefinition> attributeDefinitions,
                                            String billingMode) {
        // A table that holds a vector index may not leave PAY_PER_REQUEST, whether or not the
        // request touches its indexes.
        if (!table.getVectorIndexes().isEmpty() && !"PAY_PER_REQUEST".equals(billingMode)) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Vector indexes are only supported "
                    + "for PAY_PER_REQUEST tables", 400);
        }
        if (creates.isEmpty() && deletes.isEmpty()) {
            return;
        }
        for (VectorIndexCreate create : creates) {
            if (table.findVectorIndex(create.index().getIndexName()).isPresent()) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Duplicate index name: "
                        + create.index().getIndexName(), 400);
            }
        }
        for (String indexName : deletes) {
            table.findVectorIndex(indexName)
                    .orElseThrow(() -> new AwsException("ValidationException",
                            "The table does not have the specified index: " + indexName, 400));
        }
        validateVectorIndexes(creates, table.getVectorIndexes(), attributeDefinitions, billingMode);
    }

    /** Refuses the table changes AWS holds back while an index is in resource allocation. */
    void requireNoChangeDuringIndexAllocation(String tableName, boolean provisionedThroughput, String billingMode,
                                              boolean onDemandThroughput, boolean streamSpecification,
                                              String tableClass, String region) {
        TableDefinition table = findTable(tableName, region).orElse(null);
        if (table == null) {
            return;
        }
        List<String> allocating = table.getGlobalSecondaryIndexes().stream()
                .filter(GlobalSecondaryIndex::inAllocation).map(GlobalSecondaryIndex::getIndexName).toList();
        if (allocating.isEmpty()) {
            return;
        }
        String indexes = "[" + String.join(", ", allocating) + "]";
        String suffix = " Table: " + table.getTableName() + " Indexes: " + indexes;
        String prefix = RESOURCE_IN_USE;
        String currentBilling = table.getBillingMode() != null ? table.getBillingMode() : "PROVISIONED";
        String currentClass = table.getTableClass() != null ? table.getTableClass() : "STANDARD";
        String message;
        if (provisionedThroughput || (billingMode != null && !billingMode.equals(currentBilling))) {
            message = prefix + "Can't change table IOPS when an index is being created." + suffix;
        } else if (onDemandThroughput) {
            message = prefix + "OnDemandThroughput cannot be updated while index creation is in progress "
                    + "for indexes: " + indexes;
        } else if (streamSpecification) {
            message = prefix + "Can't change stream status when an index is being created." + suffix;
        } else if (tableClass != null && !tableClass.equals(currentClass)) {
            message = prefix + "Can't update table class when an index is being created." + suffix;
        } else {
            return;
        }
        throw new AwsException("ResourceInUseException", message, 400);
    }

    void requireNoChangeDuringIopsUpdate(String tableName, boolean provisionedThroughput, String billingMode,
                                         boolean streamSpecification, boolean tableClass,
                                         boolean indexCreateOrDelete, String region) {
        TableDefinition table = findTable(tableName, region).orElse(null);
        if (table == null || !table.isIopsUpdating()) {
            return;
        }
        String prefix = RESOURCE_IN_USE;
        String suffix = " Table: " + table.getTableName();
        String currentBilling = table.getBillingMode() != null ? table.getBillingMode() : "PROVISIONED";
        String message;
        if (provisionedThroughput || (billingMode != null && !billingMode.equals(currentBilling))) {
            message = prefix + "Table IOPS are currently being updated." + suffix;
        } else if (streamSpecification) {
            message = prefix + "Can't enable or disable stream while table IOPS are being updated." + suffix;
        } else if (tableClass) {
            message = prefix + "Can't update table class while table IOPS are being updated." + suffix;
        } else if (indexCreateOrDelete) {
            message = prefix + "Can't create or delete indexes while table IOPS are being updated." + suffix;
        } else {
            return;
        }
        throw new AwsException("ResourceInUseException", message, 400);
    }

    private static AwsException indexInAllocation(TableDefinition table, String indexName) {
        return new AwsException("ResourceInUseException",
                RESOURCE_IN_USE + "Index creation is in "
                + "resource allocation phase. Retry deletion during backfilling phase or "
                + "when the index is active. Table: " + table.getTableName()
                + " Index: " + indexName, 400);
    }

    /**
     * AWS allows one online index operation per table at a time. That limit binds the table, not the
     * request: indexes still building, and every create and delete of the request, count against it.
     * The count runs before any named index is looked up. Deleting an index that is still
     * backfilling takes over the slot that index already holds, so it does not need one of its own.
     * Deleting an index that is still in its resource allocation phase is refused with a different
     * error, and the same delete is accepted once the index reaches backfilling.
     */
    private void requireOnlineIndexOperations(TableDefinition table, List<GlobalSecondaryIndex> gsiCreates,
                                              List<String> gsiDeletes, List<VectorIndexCreate> vectorCreates,
                                              List<String> vectorDeletes) {
        for (GlobalSecondaryIndex create : gsiCreates) {
            if (table.findGsi(create.getIndexName()).filter(GlobalSecondaryIndex::creating).isPresent()) {
                throw new AwsException("ResourceInUseException",
                        RESOURCE_IN_USE + "Index is being created.  Table: "
                        + table.getTableName() + " Index: " + create.getIndexName(), 400);
            }
        }
        for (String indexName : gsiDeletes) {
            if (table.findGsi(indexName).filter(GlobalSecondaryIndex::inAllocation).isPresent()) {
                throw indexInAllocation(table, indexName);
            }
        }
        for (String indexName : vectorDeletes) {
            if (table.findVectorIndex(indexName)
                    .filter(v -> "CREATING".equals(v.getIndexStatus()) && !isVectorIndexBackfilling(v))
                    .isPresent()) {
                throw indexInAllocation(table, indexName);
            }
        }
        long building = table.getGlobalSecondaryIndexes().stream().filter(GlobalSecondaryIndex::creating).count()
                + table.getVectorIndexes().stream().filter(v -> "CREATING".equals(v.getIndexStatus())).count();
        long takingOver = gsiDeletes.stream()
                .filter(name -> table.findGsi(name).filter(GlobalSecondaryIndex::inBackfill).isPresent()).count()
                + vectorDeletes.stream()
                .filter(name -> table.findVectorIndex(name)
                        .filter(v -> "CREATING".equals(v.getIndexStatus()) && isVectorIndexBackfilling(v))
                        .isPresent())
                .count();
        long onlineOperations = building + gsiCreates.size() + gsiDeletes.size() + vectorCreates.size()
                + vectorDeletes.size() - takingOver;
        if (onlineOperations > 1) {
            throw new AwsException("LimitExceededException",
                    "Subscriber limit exceeded: Only 1 online index can be created or deleted "
                    + "simultaneously per table", 400);
        }
    }

    /**
     * UpdateTable keeps only the attribute definitions a key schema still uses. A definition sent
     * with the request but used by no key is dropped in the same response, and deleting an index
     * drops the definitions only that index used. CreateTable rejects an unused definition instead.
     * AWS documents neither rule. Both are observed behaviour.
     */
    private void pruneUnusedAttributeDefinitions(TableDefinition table) {
        Set<String> used = new HashSet<>();
        for (KeySchemaElement k : table.getKeySchema()) {
            used.add(k.getAttributeName());
        }
        for (LocalSecondaryIndex lsi : table.getLocalSecondaryIndexes()) {
            for (KeySchemaElement k : lsi.getKeySchema()) {
                used.add(k.getAttributeName());
            }
        }
        for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
            for (KeySchemaElement k : gsi.getKeySchema()) {
                used.add(k.getAttributeName());
            }
        }
        for (VectorIndex vectorIndex : table.getVectorIndexes()) {
            used.addAll(vectorIndex.getSearchSchemaAttributeNames());
        }
        List<AttributeDefinition> kept = table.getAttributeDefinitions().stream()
                .filter(ad -> used.contains(ad.getAttributeName()))
                .collect(Collectors.toCollection(ArrayList::new));
        if (kept.size() != table.getAttributeDefinitions().size()) {
            table.setAttributeDefinitions(kept);
        }
    }

    // --- Global-table replicas ---

    /**
     * Applies global-table replica changes (the {@code ReplicaUpdates} of UpdateTable, and the
     * legacy {@code dynamodb.Table.replicationRegions} replica custom resource). This single-process
     * emulator serves every region from the same table, so a replica is tracked as metadata and
     * surfaced by DescribeTable as an ACTIVE Replica; no cross-region copy is performed. Regions are
     * de-duplicated and adding an existing / removing an absent one is a no-op, keeping
     * CloudFormation re-applies and cleanup idempotent. Update remains strict because it represents
     * a settings change and has no target when the replica is absent.
     */
    public TableDefinition applyReplicaUpdates(String tableName, List<String> addRegions,
                                               List<String> removeRegions, String region) {
        return applyReplicaUpdates(tableName, addRegions, removeRegions, Collections.emptyList(), region);
    }

    public TableDefinition applyReplicaUpdates(String tableName, List<String> addRegions,
                                               List<String> removeRegions, List<String> updateRegions, String region) {
        synchronized (tableControlLock(tableName, region)) {
            return applyReplicaUpdatesLocked(tableName, addRegions, removeRegions, updateRegions, region);
        }
    }

    private TableDefinition applyReplicaUpdatesLocked(String tableName, List<String> addRegions,
                                                      List<String> removeRegions, List<String> updateRegions,
                                                      String region) {
        TableDefinition table = validateReplicaUpdatesAndGetTable(
                tableName, addRegions, removeRegions, updateRegions, region);
        List<String> replicas = new ArrayList<>(table.getReplicaRegions());
        if (removeRegions != null) {
            replicas.removeAll(removeRegions);
        }
        if (addRegions != null) {
            for (String r : addRegions) {
                if (r != null && !r.isBlank() && !replicas.contains(r)) {
                    replicas.add(r);
                }
            }
        }
        table.setReplicaRegions(replicas);
        // Adding a replica turns the table into a global table, whose home region is the one the
        // update runs in. Once set it stays, matching AWS keeping the table a global table. This is
        // what lets DescribeTable list the home region as an ACTIVE replica alongside the others.
        if (table.getGlobalTableHomeRegion() == null && !replicas.isEmpty()) {
            table.setGlobalTableHomeRegion(region);
        }
        String canonicalTableName = canonicalTableName(region, tableName);
        tableStore.put(regionKey(region, canonicalTableName), table);
        LOG.infov("Updated replicas for table {0} in region {1}: {2}", canonicalTableName, region, replicas);
        return table;
    }

    /**
     * Marks a table as a global table homed in {@code region} even when it has no other replica yet,
     * so DescribeTable lists its home region as an ACTIVE replica. Used for a single-region
     * {@code AWS::DynamoDB::GlobalTable}, which AWS still reports as a global table. Idempotent.
     */
    public TableDefinition ensureGlobalTable(String tableName, String region) {
        synchronized (tableControlLock(tableName, region)) {
            return ensureGlobalTableLocked(tableName, region);
        }
    }

    private TableDefinition ensureGlobalTableLocked(String tableName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        if (table.getGlobalTableHomeRegion() == null) {
            table.setGlobalTableHomeRegion(region);
            tableStore.put(storageKey, table);
        }
        return table;
    }

    /**
     * CreateGlobalTable, the 2017.11.29 API. It builds a global table out of a table that already
     * exists, so the table is resolved first and an absent one is TableNotFoundException rather
     * than the ResourceNotFoundException the item operations raise.
     *
     * <p>The model states the conditions a replica must meet, and the one this emulator can check
     * is the stream: the table must have DynamoDB Streams enabled with both the new and the old
     * image. The rest concern tables in other regions, which a single-process emulator serves from
     * this same table, so there is nothing separate to compare.
     */
    public TableDefinition createGlobalTable(String globalTableName, List<String> replicaRegions,
                                             String region) {
        synchronized (tableControlLock(globalTableName, region)) {
            return createGlobalTableLocked(globalTableName, replicaRegions, region);
        }
    }

    private TableDefinition createGlobalTableLocked(String globalTableName, List<String> replicaRegions,
                                                    String region) {
        String canonicalTableName = canonicalTableName(region, globalTableName);
        TableDefinition table = tableStore.get(regionKey(region, canonicalTableName))
                .orElseThrow(() -> new AwsException("TableNotFoundException",
                        "Table not found: " + canonicalTableName, 400));
        if (table.getGlobalTableHomeRegion() != null) {
            throw new AwsException("GlobalTableAlreadyExistsException",
                    "Global table already exists: " + globalTableName, 400);
        }
        requireStreamWithBothImages(table, canonicalTableName);
        List<String> adds = replicaRegions == null ? List.of() : replicaRegions.stream()
                .filter(r -> r != null && !r.isBlank() && !r.equals(region))
                .toList();
        applyReplicaUpdates(globalTableName, adds, List.of(), region);
        return ensureGlobalTable(globalTableName, region);
    }

    /** DescribeGlobalTable. A table that is not a global table has no description to give. */
    public TableDefinition describeGlobalTable(String globalTableName, String region) {
        String canonicalTableName = canonicalTableName(region, globalTableName);
        TableDefinition table = tableStore.get(regionKey(region, canonicalTableName))
                .filter(t -> t.getGlobalTableHomeRegion() != null)
                .orElseThrow(() -> new AwsException("GlobalTableNotFoundException",
                        "Global table not found: " + globalTableName, 400));
        return table;
    }

    /**
     * UpdateGlobalTable's replica adds and removes, on a table that is already a global table.
     *
     * <p>The membership checks live here rather than in {@link #applyReplicaUpdates}, which stays
     * idempotent for the UpdateTable and CloudFormation paths that re-apply an unchanged set. The
     * model draws the same line: UpdateGlobalTable declares ReplicaAlreadyExistsException and
     * ReplicaNotFoundException, and UpdateTable declares neither, so delegating without checking
     * first is exactly what would drop them.
     */
    public TableDefinition updateGlobalTable(String globalTableName, List<String> addRegions,
                                             List<String> removeRegions, String region) {
        synchronized (tableControlLock(globalTableName, region)) {
            return updateGlobalTableLocked(globalTableName, addRegions, removeRegions, region);
        }
    }

    private TableDefinition updateGlobalTableLocked(String globalTableName, List<String> addRegions,
                                                    List<String> removeRegions, String region) {
        TableDefinition table = describeGlobalTable(globalTableName, region);
        Set<String> replicas = currentReplicaRegions(table);
        if (addRegions != null) {
            for (String add : addRegions) {
                if (replicas.contains(add)) {
                    throw new AwsException("ReplicaAlreadyExistsException",
                            "Replica already exists in region " + add + ".", 400);
                }
            }
        }
        if (removeRegions != null) {
            for (String remove : removeRegions) {
                if (!replicas.contains(remove)) {
                    throw new AwsException("ReplicaNotFoundException",
                            "Replica not found in region " + remove + ".", 400);
                }
            }
        }
        return applyReplicaUpdates(globalTableName, addRegions, removeRegions, region);
    }

    /** The tracked replicas plus the home region, which is a replica of its own global table. */
    private static Set<String> currentReplicaRegions(TableDefinition table) {
        Set<String> regions = new LinkedHashSet<>(
                table.getReplicaRegions() != null ? table.getReplicaRegions() : List.of());
        if (table.getGlobalTableHomeRegion() != null) {
            regions.add(table.getGlobalTableHomeRegion());
        }
        return regions;
    }

    /** ListGlobalTables, optionally narrowed to the tables replicated into one region. */
    public List<TableDefinition> listGlobalTables(String regionFilter, String region) {
        return tableStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(t -> t.getGlobalTableHomeRegion() != null)
                .filter(t -> regionFilter == null || regionFilter.isBlank()
                        || regionFilter.equals(t.getGlobalTableHomeRegion())
                        || t.getReplicaRegions().contains(regionFilter))
                .sorted(Comparator.comparing(TableDefinition::getTableName))
                .toList();
    }

    /**
     * The one replica precondition a single-process emulator can actually test. A global table
     * replicates by reading the stream, so a table without one, or with a view that omits either
     * image, cannot be a replica source.
     */
    private static void requireStreamWithBothImages(TableDefinition table, String tableName) {
        if (!table.isStreamEnabled() || !"NEW_AND_OLD_IMAGES".equals(table.getStreamViewType())) {
            throw new AwsException("ValidationException",
                    "Table " + tableName + " must have DynamoDB Streams enabled with "
                            + "StreamViewType NEW_AND_OLD_IMAGES to join a global table.", 400);
        }
    }

    public void validateReplicaUpdates(String tableName, List<String> addRegions,
                                       List<String> removeRegions, List<String> updateRegions, String region) {
        validateReplicaUpdatesAndGetTable(tableName, addRegions, removeRegions, updateRegions, region);
    }

    private TableDefinition validateReplicaUpdatesAndGetTable(
            String tableName, List<String> addRegions, List<String> removeRegions,
            List<String> updateRegions, String region) {
        validateReplicaRegions(addRegions, region);
        validateReplicaRegions(removeRegions, region);
        validateReplicaRegions(updateRegions, region);
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        if (updateRegions != null) {
            for (String replicaRegion : updateRegions) {
                if (!table.getReplicaRegions().contains(replicaRegion)) {
                    throw new AwsException("ValidationException",
                            "Replica " + replicaRegion + " does not exist", 400);
                }
            }
        }
        return table;
    }

    private static void validateReplicaRegions(List<String> replicaRegions, String localRegion) {
        if (replicaRegions == null) {
            return;
        }
        for (String replicaRegion : replicaRegions) {
            if (replicaRegion == null || replicaRegion.isBlank()) {
                throw new AwsException("ValidationException", "Replica RegionName must not be empty", 400);
            }
            if (replicaRegion.equals(localRegion)) {
                throw new AwsException("ValidationException", LOCAL_REPLICA_UPDATE_ERROR, 400);
            }
        }
    }

    // --- TTL ---

    public void updateTimeToLive(String tableName, String ttlAttributeName, boolean enabled, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        synchronized (tableLock(storageKey)) {
            TableDefinition table = tableStore.get(storageKey)
                    .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
            if ("DELETING".equals(table.getTableStatus())) {
                throw new AwsException("ResourceInUseException",
                        RESOURCE_IN_USE + "Table " + table.getTableName()
                        + " is being deleted", 400);
            }
            boolean ttlOn = table.isTtlActive();
            if (!ttlOn && !enabled) {
                throw new AwsException("ValidationException", "TimeToLive is already disabled", 400);
            }
            if (ttlOn && !table.getTtlAttributeName().equals(ttlAttributeName)) {
                throw new AwsException("ValidationException",
                        "TimeToLive is active on a different AttributeName: current AttributeName is "
                        + table.getTtlAttributeName(), 400);
            }
            if (ttlOn && enabled) {
                throw new AwsException("ValidationException", "TimeToLive is already enabled", 400);
            }
            Instant now = clock.instant();
            Instant lastChange = table.getTtlChangedAt();
            if (ttlChangeIntervalMs > 0 && lastChange != null && now.isBefore(lastChange.plusMillis(ttlChangeIntervalMs))) {
                throw new AwsException("ValidationException",
                        "Time to live has been modified multiple times within a fixed interval", 400);
            }
            table.setTtlAttributeName(ttlAttributeName);
            table.setTtlEnabled(enabled);
            table.setTtlChangedAt(now);
            tableStore.put(storageKey, table);
        }
        LOG.infov("Updated TTL for table {0}: enabled={1}, attr={2}", canonicalTableName, enabled, ttlAttributeName);
    }

    // --- Contributor Insights ---

    private static final String DEFAULT_CONTRIBUTOR_INSIGHTS_MODE = "ACCESSED_AND_THROTTLED_KEYS";
    private static final int MAX_CONTRIBUTOR_INSIGHTS_PAGE_SIZE = 100;

    /**
     * A table or global secondary index as the Contributor Insights operations see it. {@code arn}
     * orders and pages ListContributorInsights; {@code insights} is null until the first update.
     */
    public record ContributorInsightsTarget(String tableName, String indexName, String arn, boolean hasSortKey,
                                            ContributorInsights insights) {
        public boolean enabled() {
            return insights != null && insights.isEnabled();
        }
    }

    public record ContributorInsightsPage(List<ContributorInsightsTarget> summaries, String nextToken) {}

    public ContributorInsightsTarget describeContributorInsights(String tableName, String indexName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        TableDefinition table = tableStore.get(regionKey(region, canonicalTableName))
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        return contributorInsightsTarget(table, indexName);
    }

    /**
     * Enabling a disabled table or index creates its rules again. Enabling an enabled one keeps its
     * rules and switches the mode only when the request names one.
     */
    public ContributorInsightsTarget updateContributorInsights(String tableName, String indexName, boolean enable,
                                                               String mode, String region) {
        synchronized (tableControlLock(tableName, region)) {
            return updateContributorInsightsLocked(tableName, indexName, enable, mode, region);
        }
    }

    private ContributorInsightsTarget updateContributorInsightsLocked(String tableName, String indexName,
                                                                      boolean enable, String mode, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(canonicalTableName));
        ContributorInsightsTarget target = contributorInsightsTarget(table, indexName);
        ContributorInsights insights = target.insights();
        if (insights == null) {
            insights = new ContributorInsights();
            if (indexName == null) {
                table.setContributorInsights(insights);
            } else {
                table.findGsi(indexName).orElseThrow().setContributorInsights(insights);
            }
        }
        Instant now = clock.instant();
        if (enable && !insights.isEnabled()) {
            insights.setRulesCreatedAt(now);
            insights.setMode(mode != null ? mode : DEFAULT_CONTRIBUTOR_INSIGHTS_MODE);
        } else if (enable && mode != null) {
            insights.setMode(mode);
        }
        insights.setEnabled(enable);
        insights.setLastUpdateDateTime(now);
        tableStore.put(storageKey, table);
        LOG.infov("Updated Contributor Insights for table {0} index {1}: enabled={2}, mode={3}",
                canonicalTableName, indexName, enable, insights.getMode());
        return new ContributorInsightsTarget(target.tableName(), target.indexName(), target.arn(),
                target.hasSortKey(), insights);
    }

    /** The tables and global secondary indexes with Contributor Insights enabled, in ARN order. */
    public ContributorInsightsPage listContributorInsights(String tableName, Integer maxResults, String nextToken,
                                                           String region) {
        if (maxResults != null && MAX_CONTRIBUTOR_INSIGHTS_PAGE_SIZE < maxResults) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.valueTooLarge(
                    "maxResults", String.valueOf(maxResults), MAX_CONTRIBUTOR_INSIGHTS_PAGE_SIZE));
        }
        // A token is the ARN of the last table or index of the previous page.
        if (nextToken != null && !AwsArnUtils.isArnFor(nextToken, "dynamodb")) {
            throw new AwsException("ValidationException", "The provided next token is invalid", 400);
        }
        List<TableDefinition> tables;
        if (tableName != null) {
            String canonicalTableName = canonicalTableName(region, tableName);
            tables = List.of(tableStore.get(regionKey(region, canonicalTableName))
                    .orElseThrow(() -> resourceNotFoundException(canonicalTableName)));
        } else {
            tables = tableStore.scan(k -> k.startsWith(region + "::"));
        }
        List<ContributorInsightsTarget> enabled = new ArrayList<>();
        for (TableDefinition table : tables) {
            enabled.add(contributorInsightsTarget(table, null));
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                enabled.add(contributorInsightsTarget(table, gsi.getIndexName()));
            }
        }
        enabled.removeIf(target -> !target.enabled());
        enabled.sort(Comparator.comparing(ContributorInsightsTarget::arn));

        int start = 0;
        if (nextToken != null) {
            while (start < enabled.size() && enabled.get(start).arn().compareTo(nextToken) <= 0) {
                start++;
            }
        }
        int limit = maxResults != null && maxResults > 0 ? maxResults : MAX_CONTRIBUTOR_INSIGHTS_PAGE_SIZE;
        int end = Math.min(start + limit, enabled.size());
        List<ContributorInsightsTarget> page = List.copyOf(enabled.subList(start, end));
        return new ContributorInsightsPage(page, end < enabled.size() ? page.getLast().arn() : null);
    }

    /** Contributor Insights covers a table and its global secondary indexes, never a local one. */
    private static ContributorInsightsTarget contributorInsightsTarget(TableDefinition table, String indexName) {
        if (indexName == null) {
            return new ContributorInsightsTarget(table.getTableName(), null, table.getTableArn(),
                    table.getSortKeyName() != null, table.getContributorInsights());
        }
        GlobalSecondaryIndex gsi = table.findGsi(indexName)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Requested resource not found: Index: " + indexName + " not found for table: "
                        + table.getTableName(), 400));
        return new ContributorInsightsTarget(table.getTableName(), indexName, gsi.getIndexArn(),
                gsi.getSortKeyName() != null, gsi.getContributorInsights());
    }

    /** The restore window is null while point-in-time recovery is disabled. */
    public record ContinuousBackups(TableDefinition table, DynamoDbPointInTimeRecovery.RestoreWindow window) {}

    /** The items of a source table as they were at {@code restoreDateTime}, with its current settings, as on AWS. */
    public record PointInTimeState(TableDefinition table, List<JsonNode> items, Instant restoreDateTime) {}

    public ContinuousBackups describeContinuousBackups(String tableName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        return continuousBackups(storageKey, requireBackupSource(storageKey, canonicalTableName));
    }

    /** Enabling a disabled table starts the restore window over, as on AWS. */
    public ContinuousBackups updateContinuousBackups(String tableName, boolean enabled,
                                                     Integer recoveryPeriodInDays, String region) {
        synchronized (tableControlLock(tableName, region)) {
            return updateContinuousBackupsLocked(tableName, enabled, recoveryPeriodInDays, region);
        }
    }

    private ContinuousBackups updateContinuousBackupsLocked(String tableName, boolean enabled,
                                                            Integer recoveryPeriodInDays, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = requireBackupSource(storageKey, canonicalTableName);
        if (enabled && !table.isPointInTimeRecoveryEnabled()) {
            pointInTimeRecovery.drop(regionResolver.getAccountId(), storageKey);
            table.setPointInTimeRecoveryStartDateTime(clock.instant().truncatedTo(ChronoUnit.SECONDS));
            table.setPointInTimeRecoveryRecoveryPeriodInDays(DEFAULT_RECOVERY_PERIOD_DAYS);
        } else if (enabled && recoveryPeriodInDays != null) {
            // AWS keeps the earliest time when the period grows, until the longer period has passed.
            table.setPointInTimeRecoveryStartDateTime(
                    pointInTimeRecovery.window(withPointInTimeStart(storageKey, table)).earliest());
        }
        table.setPointInTimeRecoveryEnabled(enabled);
        if (!enabled) {
            table.setPointInTimeRecoveryStartDateTime(null);
            pointInTimeRecovery.drop(regionResolver.getAccountId(), storageKey);
        }
        if (recoveryPeriodInDays != null) {
            table.setPointInTimeRecoveryRecoveryPeriodInDays(recoveryPeriodInDays);
        }
        tableStore.put(storageKey, table);
        LOG.infov("Updated PITR for table {0}: enabled={1}, recoveryPeriodInDays={2}",
                canonicalTableName, enabled, table.getPointInTimeRecoveryRecoveryPeriodInDays());
        return continuousBackups(storageKey, table);
    }

    /**
     * The checks run in the AWS order: the source table, the presence of a restore time, point-in-time
     * recovery on the source, then the restore time. AWS restores any time up to now, although it
     * reports a LatestRestorableDateTime minutes earlier and names only that one in the error.
     */
    public PointInTimeState pointInTimeState(String sourceTableName, String sourceRegion, String region,
                                             boolean useLatestRestorableTime, Instant restoreDateTime) {
        String canonicalTableName = canonicalTableName(sourceRegion, sourceTableName);
        String storageKey = regionKey(sourceRegion, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> new AwsException("TableNotFoundException", sourceRegion.equals(region)
                        ? "Table not found: " + canonicalTableName : "Table not found", 400));
        if (isHiddenFromCalls(table)) {
            throw new AwsException("TableNotFoundException", "Table not found", 400);
        }
        if (!useLatestRestorableTime && restoreDateTime == null) {
            throw new AwsException("ValidationException", "Invalid Request: Either one of RestoreDateTime or "
                    + "UseLatestRestorableTime must be specified, but not both", 400);
        }
        if (!table.isPointInTimeRecoveryEnabled()) {
            throw new AwsException("PointInTimeRecoveryUnavailableException",
                    "Point in time recovery is not enabled for table '" + canonicalTableName + "'", 400);
        }
        String accountId = regionResolver.getAccountId();
        DynamoDbPointInTimeRecovery.RestoreWindow window =
                pointInTimeRecovery.window(withPointInTimeStart(storageKey, table));
        Instant time = useLatestRestorableTime ? window.latest() : restoreDateTime;
        if (time.isBefore(window.earliest()) || clock.instant().isBefore(time)) {
            throw new AwsException("InvalidRestoreTimeException", "RestoreDateTime '" + time
                    + "' must be within EarliestRestorableDateTime '" + window.earliest()
                    + "' and LatestRestorableDateTime '" + window.latest() + "' for table '"
                    + canonicalTableName + "'", 400);
        }
        ConcurrentSkipListMap<String, JsonNode> liveItems = itemsByTable.get(scopedItemsKey(storageKey));
        List<JsonNode> items = pointInTimeRecovery.itemsAt(accountId, storageKey,
                liveItems != null ? liveItems : Map.of(), time,
                (itemKey, read) -> withItemLock(storageKey, itemKey, read));
        return new PointInTimeState(snapshotOf(table), items, time);
    }

    /**
     * The table a SourceTableArn names. AWS restores across regions only with an
     * SSESpecificationOverride, and treats an unknown region as another region.
     */
    public DynamoDbTableNames.ResolvedTableRef pointInTimeSourceArn(String sourceTableArn, String region,
                                                                 boolean sseOverride) {
        if (!AwsArnUtils.looksLikeArn(sourceTableArn)) {
            throw invalidParameter("ARNs must start with 'arn:': " + sourceTableArn);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(sourceTableArn);
        } catch (IllegalArgumentException e) {
            throw invalidParameter("sourceTableArn is not a valid ARN");
        }
        if (arn.partition().isEmpty()) {
            throw invalidParameter("Partition must be non-empty: " + sourceTableArn);
        }
        if (!"dynamodb".equals(arn.service()) || !arn.partition().equals(regionResolver.partitionForRegion(region))) {
            throw invalidParameter("Invalid resource Arn: " + sourceTableArn);
        }
        if (!arn.resource().startsWith("table/")) {
            throw invalidParameter("sourceTableArn is not a valid ARN");
        }
        String tableName = arn.resource().substring("table/".length());
        if (tableName.length() < 3 || 255 < tableName.length()
                || !DynamoDbTableNames.TABLE_NAME_CHARS.matcher(tableName).matches()) {
            throw new AwsException("ValidationException", "Invalid Request: Invalid TableArn: Invalid Table ARN", 400);
        }
        if (!arn.accountId().equals(regionResolver.getAccountId())) {
            throw DynamoDbTableNames.notResourceOwner();
        }
        requireSseOverrideAcrossRegions(arn.region(), region, sseOverride);
        return new DynamoDbTableNames.ResolvedTableRef(tableName, arn.region());
    }

    static void requireSseOverrideAcrossRegions(String sourceRegion, String region, boolean sseOverride) {
        if (!sourceRegion.equals(region) && !sseOverride) {
            throw new AwsException("ValidationException",
                    "Invalid Request: sseSpecificationOverride must be provided for cross-region restores", 400);
        }
    }

    void requireSourceInPartition(String sourceRegion, String region) {
        if (!regionResolver.partitionForRegion(sourceRegion).equals(regionResolver.partitionForRegion(region))) {
            throw new AwsException("ValidationException", "Invalid Request: Table ARN is invalid.", 400);
        }
    }

    static AwsException invalidParameter(String message) {
        return new AwsException("ValidationException", "One or more parameter values were invalid: " + message, 400);
    }

    private ContinuousBackups continuousBackups(String storageKey, TableDefinition table) {
        return new ContinuousBackups(table, table.isPointInTimeRecoveryEnabled()
                ? pointInTimeRecovery.window(withPointInTimeStart(storageKey, table))
                : null);
    }

    /** A table that had point-in-time recovery enabled before Floci kept a history starts one now. */
    private TableDefinition withPointInTimeStart(String storageKey, TableDefinition table) {
        if (table.getPointInTimeRecoveryStartDateTime() == null) {
            Instant start = clock.instant().truncatedTo(ChronoUnit.SECONDS);
            table.setPointInTimeRecoveryStartDateTime(start);
            storeAgain(storageKey, table, stored -> {
                if (stored.getPointInTimeRecoveryStartDateTime() == null) {
                    stored.setPointInTimeRecoveryStartDateTime(start);
                }
            });
        }
        return table;
    }

    /** The backup operations do not see a table that a restore is still creating. */
    private TableDefinition requireBackupSource(String storageKey, String tableName) {
        return tableStore.get(storageKey)
                .filter(t -> !isHiddenFromCalls(t))
                .orElseThrow(() -> new AwsException("TableNotFoundException", "Table not found: " + tableName, 400));
    }

    static boolean isExpired(JsonNode item, TableDefinition table) {
        if (!table.isTtlActive()) return false;
        JsonNode attr = item.get(table.getTtlAttributeName());
        if (attr == null || !attr.has("N")) return false;
        try {
            return Long.parseLong(JsonNodes.asText(attr.get("N"))) < Instant.now().getEpochSecond();
        } catch (NumberFormatException e) {
            return false;
        }
    }

    record ExpiredTableScan(String rawKey, String accountId, String storageKey, String region,
                             TableDefinition table, List<String> itemKeys,
                             ConcurrentSkipListMap<String, JsonNode> items) {}

    /** The TTL sweep also removes the system backups past their expiry. */
    void deleteExpiredItems() {
        deleteScannedItems(scanExpiredItems());
        deleteExpiredBackups();
    }

    List<ExpiredTableScan> scanExpiredItems() {
        List<ExpiredTableScan> scans = new ArrayList<>();
        // Runs with no request scope and must sweep every account's tables, not just the
        // default one — scanAllAccountsRaw()'s key matches itemsByTable's directly.
        Map<String, TableDefinition> allTables;
        if (tableStore instanceof AccountAwareStorageBackend<TableDefinition> aware) {
            allTables = aware.scanAllAccountsRaw();
        } else {
            allTables = new HashMap<>();
            tableStore.keys().forEach(k -> tableStore.get(k).ifPresent(v -> allTables.put(scopedItemsKey(k), v)));
        }
        for (Map.Entry<String, TableDefinition> entry : allTables.entrySet()) {
            String rawKey = entry.getKey();
            TableDefinition table = entry.getValue();
            if (!table.isTtlActive()) {
                continue;
            }
            ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(rawKey);
            if (items == null) {
                continue;
            }

            List<String> expiredKeys = items.entrySet().stream()
                    .filter(e -> isExpired(e.getValue(), table))
                    .map(Map.Entry::getKey)
                    .toList();

            if (expiredKeys.isEmpty()) continue;

            int slash = rawKey.indexOf('/');
            String accountId = slash >= 0 ? rawKey.substring(0, slash) : null;
            String storageKey = slash >= 0 ? rawKey.substring(slash + 1) : rawKey;
            String region = storageKey.split("::", 2)[0];
            scans.add(new ExpiredTableScan(rawKey, accountId, storageKey, region, table, expiredKeys, items));
        }
        return scans;
    }

    void deleteScannedItems(List<ExpiredTableScan> scans) {
        int totalDeleted = 0;
        for (ExpiredTableScan scan : scans) {
            ConcurrentSkipListMap<String, JsonNode> items = scan.items();

            int deletedForTable = 0;
            // A store that writes single entries drops each item under its item lock, so a write
            // that replaces the item right after cannot be overtaken by this removal.
            AccountAwareStorageBackend<Map<String, JsonNode>> entryStore =
                    scan.accountId() == null ? null : entryWritingItemStore();
            for (String itemKey : scan.itemKeys()) {
                // A table deleted, or deleted and recreated, since the scan or during this sweep: its items are not this scan's.
                if (itemsByTable.get(scan.rawKey()) != items) {
                    break;
                }
                JsonNode removed = withScopedItemLock(scan.rawKey(), itemKey, () -> {
                    JsonNode current = items.get(itemKey);
                    if (current == null || !isExpired(current, scan.table())) {
                        return null;
                    }
                    pointInTimeRecovery.recordItem(scan.accountId(), scan.storageKey(), scan.table(), itemKey, current);
                    JsonNode gone = items.remove(itemKey);
                    if (entryStore != null) {
                        // Under the table entry's lock, so a DeleteTable and a recreate cannot slip
                        // in and have this removal drop the new table's item of the same key.
                        itemsByTable.computeIfPresent(scan.rawKey(), (key, live) -> {
                            if (live == items) {
                                entryStore.removeEntryForAccount(scan.accountId(), scan.storageKey(), itemKey);
                            }
                            return live;
                        });
                    }
                    return gone;
                });
                if (removed == null) {
                    continue;
                }
                deletedForTable++;
                if (streamService != null) {
                    streamService.captureEvent("REMOVE", removed, null, scan.table(), scan.region(), true);
                }
                if (kinesisForwarder != null) {
                    // Out of request scope here: pass the table owner's account explicitly so the CDC
                    // record lands in the owner's stream, not the default account's same-named stream.
                    kinesisForwarder.forward("REMOVE", removed, null, scan.table(), scan.region(), scan.accountId(),
                            true);
                }
            }
            if (deletedForTable > 0 && entryStore == null) {
                // A DeleteTable during the loop detached this map; writing it back would revive its items.
                // Persisting under the entry's lock holds off DeleteTable, which removes the entry before
                // it deletes the stored items.
                itemsByTable.computeIfPresent(scan.rawKey(), (key, live) -> {
                    if (live == items) {
                        persistItemsForAccount(scan.accountId(), scan.storageKey(), items);
                    }
                    return live;
                });
            }
            totalDeleted += deletedForTable;
        }
        if (totalDeleted > 0) {
            LOG.infov("TTL sweeper removed {0} expired items", totalDeleted);
        }
    }

    /** Like {@link #persistItems}, but for callers with no ambient request account to rely on. */
    private void persistItemsForAccount(String accountId, String storageKey, Map<String, JsonNode> items) {
        if (itemStore == null) return;
        if (accountId != null && itemStore instanceof AccountAwareStorageBackend<Map<String, JsonNode>> aware) {
            aware.putForAccount(accountId, storageKey, itemsForStorage(items));
        } else {
            itemStore.put(storageKey, itemsForStorage(items));
        }
    }

    // --- Tag Operations ---

    public void tagResource(String resourceArn, Map<String, String> tags, String region) {
        // Readers take no lock, so the map a table holds is replaced, never changed. The copy is put one entry at a
        // time, as the map always was, so ListTagsOfResource keeps the order it listed.
        synchronized (tableLockOf(resourceArn, region)) {
            TableDefinition table = findTableByArn(resourceArn, region);
            Map<String, String> updated = new HashMap<>();
            if (table.getTags() != null) {
                table.getTags().forEach(updated::put);
            }
            tags.forEach(updated::put);
            DynamoDbTags.requireWithinLimits(updated);
            table.setTags(updated);
            String storageKey = regionKey(region, table.getTableName());
            tableStore.put(storageKey, table);
        }
        LOG.debugv("Tagged resource: {0}", resourceArn);
    }

    /**
     * Puts CreateTable's tags on the table it has just stored, under the lock TagResource takes, keeping a tag a
     * TagResource already put on it in the meantime, as that came later.
     */
    void putCreationTags(TableDefinition table, Map<String, String> tags, String region) {
        synchronized (tableLock(regionKey(region, table.getTableName()))) {
            Map<String, String> created = new HashMap<>();
            tags.forEach(created::put);
            if (table.getTags() != null) {
                table.getTags().forEach(created::put);
            }
            table.setTags(created);
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys, String region) {
        synchronized (tableLockOf(resourceArn, region)) {
            TableDefinition table = findTableByArn(resourceArn, region);
            if (table.getTags() != null) {
                Map<String, String> updated = new HashMap<>();
                table.getTags().forEach(updated::put);
                tagKeys.forEach(updated::remove);
                table.setTags(updated);
                String storageKey = regionKey(region, table.getTableName());
                tableStore.put(storageKey, table);
            }
        }
        LOG.debugv("Untagged resource: {0}", resourceArn);
    }

    public Map<String, String> listTagsOfResource(String resourceArn, String region) {
        TableDefinition table = findTableByArn(resourceArn, region);
        return table.getTags() != null ? table.getTags() : Map.of();
    }

    /**
     * The tags of the table {@code arn} names, or of the table whose index it names, as an index inherits its table's
     * tags: the table stored under the ARN's name in the account and Region it names, a pre-multi-account one of the
     * default account read in place, matched on the whole ARN and, for an index, holding it. Empty for any other ARN,
     * a stream's included, whose tags are its own and which Floci holds none of.
     */
    public Map<String, String> storedTags(String arn) {
        return storedTableOf(arn).map(TableDefinition::getTags).orElse(Map.of());
    }

    /**
     * The resource policy of the table {@code arn} names, or of the table of the index it names, which governs the
     * table and its indexes, found as {@link #storedTags} finds it, in the account and Region the ARN names, whichever
     * account asks, or of the stream it names, which a table's policy does not cover; empty for another ARN, one
     * naming nothing stored, or a table or stream with no policy.
     */
    public Optional<String> storedResourcePolicy(String arn) {
        return storedStreamPolicy(arn).or(() -> storedTableOf(arn).map(TableDefinition::getResourcePolicy));
    }

    /** The policy of the stream {@code arn} names, a table's earlier streams and a deleted table's included. */
    private Optional<String> storedStreamPolicy(String arn) {
        return Optional.ofNullable(streamService == null ? null : streamService.findStream(arn))
                .map(StreamDescription::getResourcePolicy)
                .map(StreamResourcePolicy::getPolicy);
    }

    /** The table {@code arn} names, or the table of the index it names, in the account and Region it names. */
    private Optional<TableDefinition> storedTableOf(String arn) {
        return storedTableNamedIn(arn)
                .filter(named -> {
                    String tableArn = named.table().getTableArn();
                    String index = named.child("index");
                    return tableArn != null && (arn.equals(tableArn) || index != null
                            && arn.equals(tableArn + "/index/" + index) && named.table().holdsIndex(index));
                })
                .map(NamedTable::table);
    }

    /** A stored table and the resource of the ARN that named it, split on {@code /}. */
    private record NamedTable(TableDefinition table, List<String> resource) {

        /** The name after {@code table/T/<kind>/}, or null when the ARN names no such child. */
        String child(String kind) {
            return resource.size() == 4 && kind.equals(resource.get(2)) ? resource.get(3) : null;
        }
    }

    /** The table whose name follows {@code table/} in {@code arn}, in the account and Region it names. */
    private Optional<NamedTable> storedTableNamedIn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "dynamodb")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        List<String> resource = List.of(parsed.resource().split("/", -1));
        if (resource.size() < 2 || !"table".equals(resource.getFirst())) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(tableStore, parsed.accountId(),
                        regionKey(parsed.region(), resource.get(1)))
                .map(table -> new NamedTable(table, resource));
    }

    /** Result of a successful GetResourcePolicy call: the policy document as kept and its revision id. */
    public record ResourcePolicyResult(String policy, String revisionId) {}

    private static final String NO_POLICY_REVISION_ID = "NO_POLICY";

    String partitionOf(String region) {
        return regionResolver.partitionForRegion(region);
    }

    DynamoDbResourcePolicies.Target resourcePolicyTarget(String arn, String region) {
        return DynamoDbResourcePolicies.target(arn, region, regionResolver.partitionForRegion(region),
                regionResolver.getAccountId());
    }

    JsonNode resourcePolicyDocument(String policy, DynamoDbResourcePolicies.Target target, String region) {
        return DynamoDbResourcePolicies.requirePolicyDocument(policy, target, region,
                regionResolver.partitionForRegion(region), regionResolver.getAccountId());
    }

    private static AwsException policyNotFound(String detail) {
        return new AwsException("PolicyNotFoundException",
                "Resource-based policy not found for the provided ResourceArn: " + detail, 400);
    }

    /**
     * The policy of a table, or of a stream. A stream keeps its own after a new stream starts and after its table is
     * deleted, and its table, while it has one, keeps a copy that brings the latest stream's back after a restart.
     */
    private record PolicySlot(TableDefinition table, StreamDescription stream) {

        String name() {
            return stream == null ? "table " + table.getTableName() : "stream " + stream.getStreamLabel();
        }

        String policy() {
            if (stream == null) {
                return table.getResourcePolicy();
            }
            return stream.getResourcePolicy() == null ? null : stream.getResourcePolicy().getPolicy();
        }

        String revisionId() {
            if (stream == null) {
                return table.getResourcePolicyRevisionId();
            }
            return stream.getResourcePolicy() == null ? null : stream.getResourcePolicy().getRevisionId();
        }

        void set(String policy, String revisionId) {
            if (stream == null) {
                table.setResourcePolicy(policy);
                table.setResourcePolicyRevisionId(revisionId);
                return;
            }
            stream.setResourcePolicy(new StreamResourcePolicy(policy, revisionId));
            if (table != null) {
                if (table.getStreamResourcePolicies() == null) {
                    table.setStreamResourcePolicies(new LinkedHashMap<>());
                }
                table.getStreamResourcePolicies().put(stream.getStreamLabel(),
                        new StreamResourcePolicy(policy, revisionId));
            }
        }
    }

    private PolicySlot policySlot(DynamoDbResourcePolicies.Target target, String region) {
        String tableName = target.tableName();
        Optional<TableDefinition> found = tableStore.get(regionKey(region, tableName));
        String label = target.streamLabel();
        if (label == null) {
            return new PolicySlot(found.orElseThrow(() -> resourceNotFoundException(tableName)), null);
        }
        String streamArn = regionResolver.buildArn("dynamodb", region, regionResolver.getAccountId(),
                "table/" + tableName + "/stream/" + label);
        StreamDescription stream = streamService == null ? null : streamService.findStream(streamArn);
        if (stream == null) {
            throw new AwsException("ResourceNotFoundException",
                    "Requested resource not found: Stream: " + label + " not found for Table: " + tableName, 400);
        }
        return new PolicySlot(found.orElse(null), stream);
    }

    static boolean streamEnabling(TableDefinition table, String streamArn) {
        return "CREATING".equals(table.getTableStatus()) && streamArn.equals(table.getStreamArn());
    }

    private static void requirePolicyChangeable(PolicySlot slot) {
        if (slot.table() == null) {
            return;
        }
        if (slot.stream() == null) {
            requireNotCreatingOrDeleting(slot.table());
            return;
        }
        if (streamEnabling(slot.table(), slot.stream().getStreamArn())) {
            throw new AwsException("ResourceInUseException", RESOURCE_IN_USE
                    + "Cannot update/delete policy while Stream: " + slot.stream().getStreamLabel()
                    + " is being enabled for Table: " + slot.table().getTableName(), 400);
        }
    }

    private static void checkExpectedRevision(PolicySlot slot, String expected) {
        if (expected == null) {
            return;
        }
        String attached = slot.revisionId();
        boolean noPolicyExpected = NO_POLICY_REVISION_ID.equals(expected);
        if (slot.policy() == null) {
            if (!noPolicyExpected) {
                throw policyNotFound("Requested update for policy with revision id " + expected + ", but "
                        + slot.name() + " has no associated policy.");
            }
        } else if (noPolicyExpected) {
            throw policyNotFound("Requested policy update expecting none to be present for " + slot.name()
                    + ", but a policy exists with revision id " + attached + ".");
        } else if (!expected.equals(attached)) {
            throw policyNotFound("Requested update for policy with revision id " + expected
                    + ", but the policy associated to target " + slot.name() + " has revision id "
                    + attached + ".");
        }
    }

    String putResourcePolicy(DynamoDbResourcePolicies.Target target, JsonNode document, String expectedRevisionId,
                             String region) {
        ObjectNode kept = DynamoDbResourcePolicies.kept(document, regionResolver.partitionForRegion(region));
        synchronized (tableLock(regionKey(region, target.tableName()))) {
            PolicySlot slot = policySlot(target, region);
            if (slot.table() == null) {
                throw resourceNotFoundException(target.tableName());
            }
            requirePolicyChangeable(slot);
            checkExpectedRevision(slot, expectedRevisionId);
            String lastRevision = slot.revisionId();
            if (kept.equals(keptPolicy(slot.policy(), region))) {
                return lastRevision;
            }
            long revision = clock.millis();
            if (lastRevision != null) {
                try {
                    revision = Math.max(revision, Long.parseLong(lastRevision) + 1);
                } catch (NumberFormatException ignored) {
                    // A revision id that is not a number has no successor to keep ahead of.
                }
            }
            String revisionId = Long.toString(revision);
            slot.set(DynamoDbResourcePolicies.compact(kept), revisionId);
            tableStore.put(regionKey(region, slot.table().getTableName()), slot.table());
            LOG.debugv("Put resource policy: {0}", slot.name());
            return revisionId;
        }
    }

    /** The policy CreateTable was given, whose revision id is the table's creation time on AWS. */
    void attachCreationPolicy(TableDefinition table, JsonNode document, String region) {
        ObjectNode kept = DynamoDbResourcePolicies.kept(document, regionResolver.partitionForRegion(region));
        table.setResourcePolicy(DynamoDbResourcePolicies.compact(kept));
        table.setResourcePolicyRevisionId(Long.toString(table.getCreationDateTime().toEpochMilli()));
    }

    /** Attaches a policy given as text, refusing one that is not a policy document as PutResourcePolicy does. */
    public String putResourcePolicy(String tableName, String policy, String region) {
        DynamoDbResourcePolicies.Target target = new DynamoDbResourcePolicies.Target(tableName, null);
        return putResourcePolicy(target, resourcePolicyDocument(policy, target, region), null, region);
    }

    /** The policy attached to the table, empty when it has none. */
    public Optional<String> resourcePolicyOf(String tableName, String region) {
        return Optional.ofNullable(policySlot(new DynamoDbResourcePolicies.Target(tableName, null), region).policy());
    }

    ResourcePolicyResult getResourcePolicy(DynamoDbResourcePolicies.Target target, String resourceArn,
                                           String region) {
        String stored;
        String revisionId;
        synchronized (tableLock(regionKey(region, target.tableName()))) {
            PolicySlot slot = policySlot(target, region);
            stored = slot.policy();
            revisionId = slot.revisionId();
        }
        if (stored == null) {
            throw policyNotFound(resourceArn);
        }
        ObjectNode kept = keptPolicy(stored, region);
        return new ResourcePolicyResult(kept != null ? DynamoDbResourcePolicies.compact(kept) : stored, revisionId);
    }

    /** A policy stored before Floci kept this form is read in it too. */
    private ObjectNode keptPolicy(String stored, String region) {
        if (stored != null && DynamoDbResourcePolicies.parseDocument(stored) instanceof ObjectNode document) {
            return DynamoDbResourcePolicies.kept(document, regionResolver.partitionForRegion(region));
        }
        return null;
    }

    /** The revision id of the policy removed, or null when none was attached. */
    String deleteResourcePolicy(DynamoDbResourcePolicies.Target target, String expectedRevisionId, String region) {
        synchronized (tableLock(regionKey(region, target.tableName()))) {
            PolicySlot slot = policySlot(target, region);
            requirePolicyChangeable(slot);
            checkExpectedRevision(slot, expectedRevisionId);
            if (slot.policy() == null) {
                return null;
            }
            String revisionId = slot.revisionId();
            slot.set(null, revisionId);
            if (slot.table() != null) {
                tableStore.put(regionKey(region, slot.table().getTableName()), slot.table());
            }
            LOG.debugv("Deleted resource policy: {0}", slot.name());
            return revisionId;
        }
    }

    /** The revision id of the policy removed from a table, or null when none was attached. */
    public String deleteResourcePolicy(String tableName, String expectedRevisionId, String region) {
        return deleteResourcePolicy(new DynamoDbResourcePolicies.Target(tableName, null), expectedRevisionId, region);
    }

    /** The lock of the table {@code arn} names, under which the caller finds the table again. */
    private Object tableLockOf(String arn, String region) {
        return tableLock(regionKey(region, findTableByArn(arn, region).getTableName()));
    }

    private TableDefinition findTableByArn(String arn, String region) {
        String prefix = region + "::";
        return tableStore.scan(k -> k.startsWith(prefix)).stream()
                .filter(t -> arn.equals(t.getTableArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Requested resource not found: ResourceArn: " + arn + " not found", 400));
    }

    void requireOneAccount(Collection<String> tableNames, String region) {
        DynamoDbTableNames.requireOneAccount(tableNames, region, regionResolver.getAccountId());
    }

    void requireTableCallAccount(String tableName) {
        DynamoDbTableNames.requireTableCallAccount(tableName, regionResolver.getAccountId());
    }

    private String canonicalTableName(String region, String tableName) {
        String name = DynamoDbTableNames.resolveWithRegion(tableName, region).name();
        if (DynamoDbTableNames.namesAnotherAccount(tableName, regionResolver.getAccountId())) {
            throw DynamoDbTableNames.callerNotAuthorized();
        }
        return name;
    }

    // --- Condition expression evaluation ---

    public void validateConditionExpression(String conditionExpression, JsonNode exprAttrNames,
                                            JsonNode exprAttrValues) {
        try {
            validateExpression(conditionExpression, "ConditionExpression", exprAttrNames, exprAttrValues);
        } catch (AwsException e) {
            throw SmithyValidationErrors.inEnvelope(e);
        }
    }

    public void validateFilterExpression(String filterExpression, JsonNode exprAttrNames, JsonNode exprAttrValues) {
        validateExpression(filterExpression, "FilterExpression", exprAttrNames, exprAttrValues);
    }

    private static void validateExpression(String expression, String exprType,
                                           JsonNode exprAttrNames, JsonNode exprAttrValues) {
        DynamoDbReservedWords.check(expression, exprType);
        ExpressionEvaluator.validateExpression(expression, exprType, exprAttrNames, exprAttrValues);
    }

    private void evaluateCondition(JsonNode existingItem, String conditionExpression,
                                    JsonNode exprAttrNames, JsonNode exprAttrValues, String returnValuesOnConditionCheckFailure) {
        DynamoDbReservedWords.check(conditionExpression, "ConditionExpression");
        if (!matchesFilterExpression(existingItem, conditionExpression, exprAttrNames, exprAttrValues)) {
            if ("ALL_OLD".equals(returnValuesOnConditionCheckFailure)){
                throw new ConditionalCheckFailedException(existingItem);
            }
            else {
                throw new ConditionalCheckFailedException(null);
            }
        }
    }

    // --- UpdateExpression parsing ---

    private void applyUpdateExpression(ObjectNode item, String expression,
                                        JsonNode exprAttrNames, JsonNode exprAttrValues) {
        applyUpdateExpression(item, expression, exprAttrNames, exprAttrValues, new ArrayList<>());
    }

    // Every action's target path is added to touched, which UPDATED_NEW and UPDATED_OLD read.
    private void applyUpdateExpression(ObjectNode item, String expression,
                                        JsonNode exprAttrNames, JsonNode exprAttrValues,
                                        List<String> touched) {
        // Parse SET and REMOVE clauses from expressions like:
        // "SET #n = :newName, age = :newAge REMOVE oldField"
        if (expression.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Invalid UpdateExpression: The expression can not be empty;", 400);
        }
        // AWS tokenizes UpdateExpression whitespace-insensitively, so collapse runs of
        // whitespace (newlines, tabs, multiple spaces) so clause-keyword dispatch and the
        // comma-separated action parsing below work regardless of formatting. Normalize
        // before the reserved-word check too: its function-call lookahead skips only
        // literal spaces, so on a raw "if_not_exists\n(...)" it would read the function
        // name as a bare identifier instead.
        String remaining = expression.trim().replaceAll("\\s+", " ");
        DynamoDbReservedWords.check(remaining, "UpdateExpression");
        requireSectionsUsedOnce(remaining);

        while (!remaining.isEmpty()) {
            String upper = remaining.toUpperCase();
            if (upper.startsWith("SET ")) {
                remaining = remaining.substring(4).trim();
                remaining = applySetClause(item, remaining, exprAttrNames, exprAttrValues, touched);
            } else if (upper.startsWith("REMOVE ")) {
                remaining = remaining.substring(7).trim();
                remaining = applyRemoveClause(item, remaining, exprAttrNames, touched);
            } else if (upper.startsWith("ADD ")) {
                remaining = remaining.substring(4).trim();
                remaining = applyAddClause(item, remaining, exprAttrNames, exprAttrValues, touched);
            } else if (upper.startsWith("DELETE ")) {
                remaining = remaining.substring(7).trim();
                remaining = applyDeleteClause(item, remaining, exprAttrNames, exprAttrValues, touched);
            } else {
                // Unknown keyword — syntax error
                String[] parts = remaining.split("\\s+", 3);
                String token = parts[0];
                String near = parts.length >= 2
                        ? (token + " " + parts[1]).substring(0, Math.min(token.length() + 1 + parts[1].length(), 20))
                        : token;
                throw new AwsException("ValidationException",
                        "Invalid UpdateExpression: Syntax error; token: \"" + token + "\", near: \"" + near + "\"", 400);
            }
        }
    }

    private String applySetClause(ObjectNode item, String clause,
                                   JsonNode exprAttrNames, JsonNode exprAttrValues, List<String> touched) {
        // Parse comma-separated assignments: "attr = :val, #name = :val2"
        // Stop when we hit another clause keyword (REMOVE, ADD, DELETE) or end
        LOG.debugv("applySetClause: clause={0}, exprAttrNames={1}, exprAttrValues={2}",
                   clause, exprAttrNames, exprAttrValues);

        // Snapshot the item before applying any assignments so cross-attribute
        // references within the same SET expression (e.g. "SET b = a, a = :v")
        // resolve to pre-update values, matching real DynamoDB semantics
        // (actions are applied atomically and attribute references read original values).
        ObjectNode snapshot = item.deepCopy();

        while (!clause.isEmpty()) {
            String upper = clause.toUpperCase();
            if (upper.startsWith("REMOVE ") || upper.startsWith("ADD ") || upper.startsWith("DELETE ")) {
                break;
            }

            // Parse "attrPath = valueExpr"
            int eqIdx = clause.indexOf('=');
            if (eqIdx < 0) break;

            String attrPath = clause.substring(0, eqIdx).trim();
            touched.add(attrPath);

            String rest = clause.substring(eqIdx + 1).trim();

            // Find the value placeholder or expression
            // IMPORTANT: Check for clause keywords FIRST, then commas
            // This ensures we don't include REMOVE/ADD/DELETE clauses in value parts
            String valuePart;
            int nextClause = findNextClauseKeyword(rest);
            int commaIdx = findNextComma(rest);

            // If there's a clause keyword, use the earlier of comma or keyword
            if (nextClause >= 0 && (commaIdx < 0 || nextClause < commaIdx)) {
                valuePart = rest.substring(0, nextClause).trim();
                rest = rest.substring(nextClause).trim();
            } else if (commaIdx >= 0) {
                valuePart = rest.substring(0, commaIdx).trim();
                rest = rest.substring(commaIdx + 1).trim();
            } else {
                valuePart = rest.trim();
                rest = "";
            }

            // Strip balanced outer parentheses so producers that wrap the RHS
            // (e.g. ElectroDB emits "SET c = (c - :v)") behave the same as the
            // unwrapped form. DynamoDB grammar accepts parentheses around any
            // SET-action RHS.
            valuePart = stripOuterParens(valuePart);

            // Resolve the value
            // Check for arithmetic expressions (operand + operand, operand - operand)
            // before handling individual expression types, since the left operand can be
            // a function like if_not_exists(...).
            //
            // RHS reads use `snapshot` (pre-update item state) so multiple comma-separated
            // assignments behave atomically: each clause sees the original values, not the
            // intermediate state produced by previous clauses in the same expression.
            int arithmeticIdx = findArithmeticOperator(valuePart);
            if (arithmeticIdx >= 0) {
                String leftExpr = valuePart.substring(0, arithmeticIdx).trim();
                char operator = valuePart.charAt(arithmeticIdx);
                String rightExpr = valuePart.substring(arithmeticIdx + 1).trim();
                JsonNode leftVal = typedOperand(snapshot, leftExpr, "N", exprAttrNames, exprAttrValues);
                JsonNode rightVal = typedOperand(snapshot, rightExpr, "N", exprAttrNames, exprAttrValues);
                try {
                    BigDecimal left = new BigDecimal(JsonNodes.asText(leftVal.get("N")));
                    BigDecimal right = new BigDecimal(JsonNodes.asText(rightVal.get("N")));
                    BigDecimal result = (operator == '+') ? left.add(right) : left.subtract(right);
                    DynamoDbNumberUtils.checkArithmeticResult(result);
                    ObjectNode numNode = JsonNodeFactory.instance.objectNode();
                    numNode.put("N", result.toPlainString());
                    setValueAtPath(item, attrPath, numNode, exprAttrNames);
                } catch (NumberFormatException e) {
                    throw new AwsException("ValidationException",
                            "The parameter cannot be converted to a numeric value", 400);
                }
            } else if (startsWithFunctionCall(valuePart, "if_not_exists")) {
                JsonNode resolved = evaluateSetExpr(snapshot, valuePart, exprAttrNames, exprAttrValues);
                if (resolved != null) {
                    setValueAtPath(item, attrPath, resolved, exprAttrNames);
                }
            } else if (startsWithFunctionCall(valuePart.toLowerCase(), "list_append")) {
                int open = valuePart.indexOf('(');
                int close = valuePart.lastIndexOf(')');
                if (open >= 0 && close > open) {
                    String inner = valuePart.substring(open + 1, close);
                    int commaPos = findNextComma(inner);
                    if (commaPos >= 0) {
                        String arg1 = inner.substring(0, commaPos).trim();
                        String arg2 = inner.substring(commaPos + 1).trim();
                        JsonNode list1 = typedOperand(snapshot, arg1, "L", exprAttrNames, exprAttrValues);
                        JsonNode list2 = typedOperand(snapshot, arg2, "L", exprAttrNames, exprAttrValues);
                        ArrayNode merged =
                                JsonNodeFactory.instance.arrayNode();
                        list1.get("L").forEach(merged::add);
                        list2.get("L").forEach(merged::add);
                        ObjectNode result =
                                JsonNodeFactory.instance.objectNode();
                        result.set("L", merged);
                        setValueAtPath(item, attrPath, result, exprAttrNames);
                    }
                }
            } else if (valuePart.startsWith(":") && exprAttrValues != null) {
                JsonNode value = exprAttrValues.get(valuePart);
                LOG.debugv("applySetClause: looked up valuePart={0} in exprAttrValues, got value={1}",
                           valuePart, value);
                if (value != null) {
                    setValueAtPath(item, attrPath, value, exprAttrNames);
                    LOG.debugv("applySetClause: set attrPath={0} to value={1}", attrPath, value);
                } else {
                    LOG.debugv("applySetClause: value was null for valuePart={0}, NOT setting attribute", valuePart);
                }
            } else if (!valuePart.isEmpty()) {
                setValueAtPath(item, attrPath, evaluateSetExpr(snapshot, valuePart, exprAttrNames, exprAttrValues),
                        exprAttrNames);
            }

            clause = rest;
        }
        return clause;
    }

    /** Removes parentheses around the whole operand, so "(c - :v)" reads as "c - :v" and "(a) - (b)" stays. */
    static String stripOuterParens(String expr) {
        String s = expr.trim();
        while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
            int depth = 0;
            boolean wraps = true;
            for (int i = 0; i < s.length() - 1; i++) {
                if (s.charAt(i) == '(') depth++;
                else if (s.charAt(i) == ')') depth--;
                if (depth == 0) { wraps = false; break; }
            }
            if (!wraps) break;
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private JsonNode evaluateSetExpr(ObjectNode item, String operand,
                                     JsonNode exprAttrNames, JsonNode exprAttrValues) {
        String expr = stripOuterParens(operand);
        if (startsWithFunctionCall(expr.toLowerCase(), "if_not_exists")) {
            String[] args = extractFunctionArgs(expr);
            if (args.length == 2) {
                String checkAttr = stripOuterParens(args[0]);
                if (hasValueAtPath(item, checkAttr, exprAttrNames)) {
                    return getValueAtPath(item, checkAttr, exprAttrNames);
                }
                return evaluateSetExpr(item, args[1], exprAttrNames, exprAttrValues);
            }
            return null;
        } else if (expr.startsWith(":") && exprAttrValues != null) {
            return exprAttrValues.get(expr);
        }
        JsonNode value = getValueAtPath(item, expr, exprAttrNames);
        if (value == null) {
            throw UpdateOperandException.absentAttribute();
        }
        return value;
    }

    private JsonNode typedOperand(ObjectNode item, String operand, String type,
                                  JsonNode exprAttrNames, JsonNode exprAttrValues) {
        JsonNode value = evaluateSetExpr(item, operand, exprAttrNames, exprAttrValues);
        if (value == null || !value.has(type)) {
            throw UpdateOperandException.incorrectType();
        }
        return value;
    }

    private String applyRemoveClause(ObjectNode item, String clause, JsonNode exprAttrNames,
                                     List<String> touched) {
        List<String> paths = new ArrayList<>();
        while (!clause.isEmpty()) {
            String upper = clause.toUpperCase();
            if (upper.startsWith("SET ") || upper.startsWith("ADD ") || upper.startsWith("DELETE ")) {
                break;
            }

            // Split on the earlier of the next clause keyword or the next comma.
            // Prefer the keyword when it comes first so intra-clause commas in a
            // following clause (e.g. "REMOVE a SET b = :b, c = :c") don't bleed
            // into this helper's attribute parsing.
            int commaIdx = findNextComma(clause);
            int nextClause = findNextClauseKeyword(clause);
            String attrPart;
            if (nextClause >= 0 && (commaIdx < 0 || nextClause < commaIdx)) {
                attrPart = clause.substring(0, nextClause).trim();
                clause = clause.substring(nextClause).trim();
            } else if (commaIdx >= 0) {
                attrPart = clause.substring(0, commaIdx).trim();
                clause = clause.substring(commaIdx + 1).trim();
            } else {
                attrPart = clause.trim();
                clause = "";
            }

            touched.add(attrPart);
            paths.add(attrPart);
        }
        // Every action addresses the item as it was before the update, so a list loses its later
        // indexes first and an earlier removal never shifts the element a later one names.
        paths.sort(Comparator.comparing((String path) -> parsePath(path, exprAttrNames), DynamoDbService::removalOrder));
        for (String path : paths) {
            removeValueAtPath(item, path, exprAttrNames);
        }
        return clause;
    }

    /** Orders parsed paths so that, within one list, a higher index sorts first. */
    private static int removalOrder(List<Object> left, List<Object> right) {
        for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            Object a = left.get(i);
            Object b = right.get(i);
            int order;
            if (a instanceof Long x && b instanceof Long y) {
                order = Long.compare(y, x);
            } else if (a instanceof String x && b instanceof String y) {
                order = x.compareTo(y);
            } else {
                order = a instanceof Long ? -1 : 1;
            }
            if (order != 0) {
                return order;
            }
        }
        return Integer.compare(right.size(), left.size());
    }

    private String applyAddClause(ObjectNode item, String clause,
                                  JsonNode exprAttrNames, JsonNode exprAttrValues, List<String> touched) {
        while (!clause.isEmpty()) {
            String upper = clause.toUpperCase();
            if (upper.startsWith("SET ") || upper.startsWith("REMOVE ") || upper.startsWith("DELETE ")) {
                break;
            }

            // Parse "attr :val"
            String[] parts = clause.split("\\s+", 3);
            if (parts.length < 2) break;

            String attrPath = parts[0];
            touched.add(attrPath);
            String valuePlaceholder = parts[1].replaceAll(",.*", "").trim();

            if (valuePlaceholder.startsWith(":") && exprAttrValues != null) {
                JsonNode addValue = exprAttrValues.get(valuePlaceholder);
                if (addValue != null) {
                    JsonNode existingValue = getValueAtPath(item, attrPath, exprAttrNames);
                    JsonNode newValue = applyAddOperation(existingValue, addValue);
                    setValueAtPath(item, attrPath, newValue, exprAttrNames);
                }
            }

            // Advance past this assignment. Prefer the next clause keyword when
            // it precedes the next comma so intra-clause commas in a following
            // SET (e.g. "ADD a :v SET b = :b, c = :c") don't swallow the keyword.
            int commaIdx = findNextComma(clause);
            int nextClause = findNextClauseKeyword(clause);
            if (nextClause >= 0 && (commaIdx < 0 || nextClause < commaIdx)) {
                clause = clause.substring(nextClause).trim();
            } else if (commaIdx >= 0) {
                clause = clause.substring(commaIdx + 1).trim();
            } else {
                clause = "";
            }
        }
        return clause;
    }

    /**
     * Implements DynamoDB ADD operation semantics:
     * - For numbers (N): adds the value to the existing number, or sets it if attribute doesn't exist
     * - For sets (SS, NS, BS): adds elements to the existing set, or creates the set if it doesn't exist
     */
    private JsonNode applyAddOperation(JsonNode existingValue, JsonNode addValue) {
        requireSameTypeAsOperand(existingValue, addValue, List.of("N", "SS", "NS", "BS"));
        ObjectNode result = JsonNodeFactory.instance.objectNode();

        // Handle number addition
        if (addValue.has("N")) {
            String addNumStr = JsonNodes.asText(addValue.get("N"));
            if (existingValue == null || !existingValue.has("N")) {
                // Attribute doesn't exist — set to the add value
                return addValue;
            }
            // Add the numbers
            String existingNumStr = JsonNodes.asText(existingValue.get("N"));
            try {
                BigDecimal existingNum = new BigDecimal(existingNumStr);
                BigDecimal addNum = new BigDecimal(addNumStr);
                BigDecimal sum = existingNum.add(addNum);
                DynamoDbNumberUtils.checkArithmeticResult(sum);
                result.put("N", sum.toPlainString());
                return result;
            } catch (NumberFormatException e) {
                // Fall back to just setting the value
                return addValue;
            }
        }

        // Handle string set (SS) addition
        if (addValue.has("SS")) {
            if (existingValue == null || !existingValue.has("SS")) {
                return addValue;
            }
            Set<String> combined = new LinkedHashSet<>();
            existingValue.get("SS").forEach(n -> combined.add(JsonNodes.asText(n)));
            addValue.get("SS").forEach(n -> combined.add(JsonNodes.asText(n)));
            ArrayNode arrayNode = result.putArray("SS");
            combined.forEach(arrayNode::add);
            return result;
        }

        // Handle number set (NS) addition
        if (addValue.has("NS")) {
            if (existingValue == null || !existingValue.has("NS")) {
                return addValue;
            }
            Set<String> combined = new LinkedHashSet<>();
            existingValue.get("NS").forEach(n -> combined.add(setMemberKey("NS", n)));
            addValue.get("NS").forEach(n -> combined.add(setMemberKey("NS", n)));
            ArrayNode arrayNode = result.putArray("NS");
            combined.forEach(arrayNode::add);
            return result;
        }

        // Handle binary set (BS) addition
        if (addValue.has("BS")) {
            if (existingValue == null || !existingValue.has("BS")) {
                return addValue;
            }
            Set<String> combined = new LinkedHashSet<>();
            existingValue.get("BS").forEach(n -> combined.add(JsonNodes.asText(n)));
            addValue.get("BS").forEach(n -> combined.add(JsonNodes.asText(n)));
            ArrayNode arrayNode = result.putArray("BS");
            combined.forEach(arrayNode::add);
            return result;
        }

        // Unsupported type for ADD — just set the value
        return addValue;
    }

    private String applyDeleteClause(ObjectNode item, String clause,
                                     JsonNode exprAttrNames, JsonNode exprAttrValues, List<String> touched) {
        while (!clause.isEmpty()) {
            String upper = clause.toUpperCase();
            if (upper.startsWith("SET ") || upper.startsWith("REMOVE ") || upper.startsWith("ADD ") || upper.startsWith("DELETE ")) {
                break;
            }

            // Parse "attr :val"
            String[] parts = clause.split("\\s+", 3);
            if (parts.length < 2) break;

            String attrPath = parts[0];
            touched.add(attrPath);
            String valuePlaceholder = parts[1].replaceAll(",.*", "").trim();

            if (valuePlaceholder.startsWith(":") && exprAttrValues != null) {
                JsonNode deleteValue = exprAttrValues.get(valuePlaceholder);
                if (deleteValue != null) {
                    JsonNode existingValue = getValueAtPath(item, attrPath, exprAttrNames);
                    if (existingValue != null) {
                        JsonNode newValue = applyDeleteOperation(existingValue, deleteValue);
                        if (newValue == null) {
                            removeValueAtPath(item, attrPath, exprAttrNames);
                        } else {
                            setValueAtPath(item, attrPath, newValue, exprAttrNames);
                        }
                    }
                }
            }

            // Advance past this assignment. Prefer the next clause keyword when
            // it precedes the next comma so intra-clause commas in a following
            // SET (e.g. "DELETE s :v SET b = :b, c = :c") don't swallow the keyword.
            int commaIdx = findNextComma(clause);
            int nextClause = findNextClauseKeyword(clause);
            if (nextClause >= 0 && (commaIdx < 0 || nextClause < commaIdx)) {
                clause = clause.substring(nextClause).trim();
            } else if (commaIdx >= 0) {
                clause = clause.substring(commaIdx + 1).trim();
            } else {
                clause = "";
            }
        }
        return clause;
    }

    private static void requireSameTypeAsOperand(JsonNode existingValue, JsonNode operand, List<String> types) {
        for (String type : types) {
            if (operand.has(type) && existingValue != null && !existingValue.has(type)) {
                throw UpdateOperandException.incorrectType();
            }
        }
    }

    /**
     * Implements DynamoDB DELETE operation semantics:
     * removes the specified elements from a set attribute (SS, NS, BS).
     * Returns null if the resulting set is empty (caller should remove the attribute).
     * Returns the existing value unchanged if the value to delete isn't a set.
     */
    private JsonNode applyDeleteOperation(JsonNode existingValue, JsonNode deleteValue) {
        requireSameTypeAsOperand(existingValue, deleteValue, List.of("SS", "NS", "BS"));
        ObjectNode result = JsonNodeFactory.instance.objectNode();

        if (deleteValue.has("SS") && existingValue.has("SS")) {
            Set<String> toRemove = new LinkedHashSet<>();
            deleteValue.get("SS").forEach(n -> toRemove.add(JsonNodes.asText(n)));
            List<String> remaining = new ArrayList<>();
            existingValue.get("SS").forEach(n -> {
                if (!toRemove.contains(JsonNodes.asText(n))) remaining.add(JsonNodes.asText(n));
            });
            if (remaining.isEmpty()) return null;
            ArrayNode arrayNode = result.putArray("SS");
            remaining.forEach(arrayNode::add);
            return result;
        }

        if (deleteValue.has("NS") && existingValue.has("NS")) {
            Set<String> toRemove = new LinkedHashSet<>();
            deleteValue.get("NS").forEach(n -> toRemove.add(setMemberKey("NS", n)));
            List<String> remaining = new ArrayList<>();
            existingValue.get("NS").forEach(n -> {
                String member = setMemberKey("NS", n);
                if (!toRemove.contains(member)) {
                    remaining.add(member);
                }
            });
            if (remaining.isEmpty()) return null;
            ArrayNode arrayNode = result.putArray("NS");
            remaining.forEach(arrayNode::add);
            return result;
        }

        if (deleteValue.has("BS") && existingValue.has("BS")) {
            Set<String> toRemove = new LinkedHashSet<>();
            deleteValue.get("BS").forEach(n -> toRemove.add(JsonNodes.asText(n)));
            List<String> remaining = new ArrayList<>();
            existingValue.get("BS").forEach(n -> {
                if (!toRemove.contains(JsonNodes.asText(n))) remaining.add(JsonNodes.asText(n));
            });
            if (remaining.isEmpty()) return null;
            ArrayNode arrayNode = result.putArray("BS");
            remaining.forEach(arrayNode::add);
            return result;
        }

        // DELETE on non-set types or mismatched set types is a no-op per DynamoDB spec
        return existingValue;
    }

    /** Set members compare as text, except number-set members, which compare by numeric value. */
    private static String setMemberKey(String setType, JsonNode member) {
        return "NS".equals(setType) ? DynamoDbNumberUtils.validateAndNormalize(JsonNodes.asText(member)) : JsonNodes.asText(member);
    }

    String resolveAttributeName(String nameOrPlaceholder, JsonNode exprAttrNames) {
        nameOrPlaceholder = nameOrPlaceholder.trim();
        if (nameOrPlaceholder.startsWith("#") && exprAttrNames != null) {
            JsonNode resolved = exprAttrNames.get(nameOrPlaceholder);
            if (resolved != null) {
                return JsonNodes.asText(resolved);
            }
        }
        return nameOrPlaceholder;
    }

    // Tokenizes a DynamoDB path like "a.b[0].c" or "#l[5]" into a list of
    // String (attr name) and Long (list index) tokens.
    private List<Object> parsePath(String path, JsonNode exprAttrNames) {
        List<Object> tokens = new ArrayList<>();
        for (String dotSeg : path.split("\\.")) {
            dotSeg = dotSeg.trim();
            if (dotSeg.isEmpty()) continue;

            int brk = dotSeg.indexOf('[');
            if (brk < 0) {
                tokens.add(resolveAttributeName(dotSeg, exprAttrNames));
            } else {
                String namePart = dotSeg.substring(0, brk);
                if (!namePart.isEmpty()) {
                    tokens.add(resolveAttributeName(namePart, exprAttrNames));
                }

                String rest = dotSeg.substring(brk);
                int p = 0;

                while (p < rest.length() && rest.charAt(p) == '[') {
                    int close = rest.indexOf(']', p);
                    if (close < 0) break;

                    String indexText = rest.substring(p + 1, close);

                    final long index;
                    try {
                        index = Long.parseLong(indexText);
                    } catch (NumberFormatException e) {
                        throw new AwsException(
                                "ValidationException",
                                "Invalid list index: " + indexText,
                                400);
                    }

                    if (index < 0 || index > MAX_DYNAMODB_LIST_INDEX) {
                        throw SmithyValidationErrors.validationException(
                                "Invalid UpdateExpression: "
                                        + "List index is not within the allowable range; index: ["
                                        + indexText
                                        + "]. The maximum allowed index is 4294967294");
                    }

                    tokens.add(index);
                    p = close + 1;
                }
            }
        }
        return tokens;
    }
    /**
     * Replaces the element at idx when the index is within the list bounds;
     * otherwise appends the value to the end of the list.
    */

    private void setOrAppend(ArrayNode arr, long idx, JsonNode value) {
        if (idx < arr.size()) {
            arr.set((int) idx, value);
        } else {
            arr.add(value);
        }
    }

    private static void setAndSort(ObjectNode map, String attr, JsonNode value) {
        map.set(attr, value);
        DynamoDbMapOrder.sortKeys(map);
    }

    private static void removeAndSort(ObjectNode map, String attr) {
        map.remove(attr);
        DynamoDbMapOrder.sortKeys(map);
    }

    private static void sortWalked(List<ObjectNode> maps) {
        for (ObjectNode map : maps) {
            DynamoDbMapOrder.sortKeys(map);
        }
    }

    private void setValueAtPath(ObjectNode item, String path, JsonNode source, JsonNode exprAttrNames) {
        List<Object> tokens = parsePath(path, exprAttrNames);
        if (tokens.isEmpty()) return;
        // A map sorted later in place must not be shared with another attribute or a request value.
        JsonNode value = source.deepCopy();

        if (tokens.size() == 1) {
            if (tokens.get(0) instanceof String attrName) {
                item.set(attrName, value);
            }
            return;
        }

        JsonNode container = item;
        List<ObjectNode> walked = new ArrayList<>();

        for (int i = 0; i < tokens.size() - 1; i++) {
            Object tok = tokens.get(i);
            Object nextTok = tokens.get(i + 1);
            boolean last = (i == tokens.size() - 2);

            if (tok instanceof String attrName) {
                if (!(container instanceof ObjectNode obj)) return;

                JsonNode child = obj.get(attrName);

                if (last) {
                    if (nextTok instanceof String finalAttr) {
                        // AWS requires every intermediate of a document path to already
                        // exist as the right type; only the final element may be new.
                        if (child == null || !child.has("M")) {
                            throw new AwsException(
                                    "ValidationException",
                                    "The document path provided in the update expression is invalid for update",
                                    400);
                        }
                        setAndSort((ObjectNode) child.get("M"), finalAttr, value);
                        sortWalked(walked);
                    } else if (nextTok instanceof Long finalIdx) {
                        if (child == null || !child.has("L")) {
                            throw new AwsException(
                                    "ValidationException",
                                    "The document path provided in the update expression is invalid for update",
                                    400);
                        }

                        setOrAppend((ArrayNode) child.get("L"), finalIdx, value);
                        sortWalked(walked);
                    }

                    return;
                }

                if (nextTok instanceof String) {
                    if (child == null || !child.has("M")) {
                        throw new AwsException(
                                "ValidationException",
                                "The document path provided in the update expression is invalid for update",
                                400);
                    }
                    container = child.get("M");
                    walked.add((ObjectNode) container);

                } else if (nextTok instanceof Long) {
                    if (child == null || !child.has("L")) {
                        throw new AwsException(
                                "ValidationException",
                                "The document path provided in the update expression is invalid for update",
                                400);
                    }

                    container = child.get("L");
                }

            } else if (tok instanceof Long listIdx) {
                if (!(container instanceof ArrayNode arr)) return;

                if (listIdx >= arr.size()) {
                    throw new AwsException(
                            "ValidationException",
                            "The document path provided in the update expression is invalid for update",
                            400);
                }

                JsonNode element = arr.get(listIdx.intValue());

                if (last) {
                    if (nextTok instanceof String finalAttr) {
                        if (!element.has("M")) {
                            throw new AwsException(
                                    "ValidationException",
                                    "The document path provided in the update expression is invalid for update",
                                    400);
                        }

                        setAndSort((ObjectNode) element.get("M"), finalAttr, value);
                        sortWalked(walked);

                    } else if (nextTok instanceof Long finalIdx) {
                        if (!element.has("L")) {
                            throw new AwsException(
                                    "ValidationException",
                                    "The document path provided in the update expression is invalid for update",
                                    400);
                        }

                        setOrAppend((ArrayNode) element.get("L"), finalIdx, value);
                        sortWalked(walked);
                    }

                    return;
                }

                if (nextTok instanceof String) {
                    if (!element.has("M")) {
                        throw new AwsException(
                                "ValidationException",
                                "The document path provided in the update expression is invalid for update",
                                400);
                    }

                    container = element.get("M");
                    walked.add((ObjectNode) container);

                } else if (nextTok instanceof Long) {
                    if (!element.has("L")) {
                        throw new AwsException(
                                "ValidationException",
                                "The document path provided in the update expression is invalid for update",
                                400);
                    }

                    container = element.get("L");
                }
            }
        }
    }

    private JsonNode getValueAtPath(JsonNode item, String path, JsonNode exprAttrNames) {
        return valueAtTokens(item, parsePath(path, exprAttrNames));
    }

    private JsonNode valueAtTokens(JsonNode item, List<Object> tokens) {
        if (tokens.isEmpty()) return null;
        JsonNode current = item;
        for (int i = 0; i < tokens.size(); i++) {
            if (current == null) return null;
            Object tok = tokens.get(i);
            boolean isLast = (i == tokens.size() - 1);
            if (tok instanceof String attrName) {
                JsonNode child = current.get(attrName);
                if (child == null) return null;
                if (isLast) return child;
                Object nextTok = tokens.get(i + 1);
                if (nextTok instanceof String) {
                    if (!child.has("M")) return null;
                    current = child.get("M");
                } else if (nextTok instanceof Long) {
                    if (!child.has("L")) return null;
                    current = child.get("L");
                } else return null;
            } else if (tok instanceof Long listIdx) {
                if (!current.isArray() || listIdx >= current.size()) return null;
                JsonNode element = current.get(listIdx.intValue());
                if (element == null) return null;
                if (isLast) return element;
                Object nextTok = tokens.get(i + 1);
                if (nextTok instanceof String) {
                    if (!element.has("M")) return null;
                    current = element.get("M");
                } else if (nextTok instanceof Long) {
                    if (!element.has("L")) return null;
                    current = element.get("L");
                } else return null;
            }
        }
        return current;
    }

    private boolean hasValueAtPath(JsonNode item, String path, JsonNode exprAttrNames) {
        return getValueAtPath(item, path, exprAttrNames) != null;
    }

    private void removeValueAtPath(ObjectNode item, String path, JsonNode exprAttrNames) {
        List<Object> tokens = parsePath(path, exprAttrNames);
        if (tokens.isEmpty()) return;

        if (tokens.size() == 1) {
            if (tokens.get(0) instanceof String attrName) {
                item.remove(attrName);
            }
            return;
        }

        JsonNode container = item;
        List<ObjectNode> walked = new ArrayList<>();

        for (int i = 0; i < tokens.size() - 1; i++) {
            Object tok = tokens.get(i);
            Object nextTok = tokens.get(i + 1);
            boolean last = (i == tokens.size() - 2);

            if (tok instanceof String attrName) {
                if (!(container instanceof ObjectNode obj)) return;

                JsonNode child = obj.get(attrName);

                if (last) {
                    if (nextTok instanceof String finalAttr) {
                        if (child == null || !child.has("M")) return;
                        removeAndSort((ObjectNode) child.get("M"), finalAttr);
                        sortWalked(walked);
                    } else if (nextTok instanceof Long finalIdx) {
                        if (child == null || !child.has("L")) return;

                        ArrayNode lArr = (ArrayNode) child.get("L");
                        if (finalIdx < lArr.size()) {
                            lArr.remove(finalIdx.intValue());
                        }
                        sortWalked(walked);
                    }
                    return;
                }

                if (nextTok instanceof String) {
                    if (child == null || !child.has("M")) return;
                    container = child.get("M");
                    walked.add((ObjectNode) container);
                } else if (nextTok instanceof Long) {
                    if (child == null || !child.has("L")) return;
                    container = child.get("L");
                }

            } else if (tok instanceof Long listIdx) {
                if (!(container instanceof ArrayNode arr)) return;
                if (listIdx >= arr.size()) return;

                JsonNode element = arr.get(listIdx.intValue());

                if (last) {
                    if (nextTok instanceof String finalAttr) {
                        if (!element.has("M")) return;
                        removeAndSort((ObjectNode) element.get("M"), finalAttr);
                        sortWalked(walked);
                    } else if (nextTok instanceof Long finalIdx) {
                        if (!element.has("L")) return;

                        ArrayNode lArr = (ArrayNode) element.get("L");
                        if (finalIdx < lArr.size()) {
                            lArr.remove(finalIdx.intValue());
                        }
                        sortWalked(walked);
                    }
                    return;
                }

                if (nextTok instanceof String) {
                    if (!element.has("M")) return;
                    container = element.get("M");
                    walked.add((ObjectNode) container);
                } else if (nextTok instanceof Long) {
                    if (!element.has("L")) return;
                    container = element.get("L");
                }
            }
        }
    }

    static void requireSectionsUsedOnce(String expression) {
        Set<String> seen = new HashSet<>();
        for (ExpressionEvaluator.Token token : ExpressionEvaluator.tokenize(expression)) {
            String word = token.value().toUpperCase(Locale.ROOT);
            if (token.type() == ExpressionEvaluator.TokenType.IDENTIFIER && UPDATE_SECTIONS.contains(word)
                    && !seen.add(word)) {
                throw new AwsException("ValidationException", "Invalid UpdateExpression: The \"" + word
                        + "\" section can only be used once in an update expression;", 400);
            }
        }
    }

    static final Set<String> UPDATE_SECTIONS = Set.of("SET", "REMOVE", "ADD", "DELETE");

    static int findNextComma(String s) {
        // Find next comma that is not inside a function call
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) return i;
        }
        return -1;
    }

    static int findNextClauseKeyword(String s) {
        // Find the start of the next clause keyword (SET, REMOVE, ADD, DELETE)
        String upper = s.toUpperCase();
        int[] positions = {
            indexOfKeyword(upper, "SET "),
            indexOfKeyword(upper, "REMOVE "),
            indexOfKeyword(upper, "ADD "),
            indexOfKeyword(upper, "DELETE ")
        };
        int min = -1;
        for (int pos : positions) {
            if (pos >= 0 && (min < 0 || pos < min)) {
                min = pos;
            }
        }
        return min;
    }

    private static int indexOfKeyword(String upper, String keyword) {
        // Find the next occurrence of keyword at a word boundary (start of string
        // or preceded by whitespace). Loop past non-boundary hits so attribute
        // names that contain a keyword as a substring (e.g. "oldSET" before a
        // real "SET " clause) don't shadow a later valid match.
        //
        // Go AWS SDK v2 expression.Builder emits newline-separated clauses, so
        // the boundary check accepts any whitespace (space, tab, CR, LF), not
        // just literal space.
        int from = 0;
        while (from <= upper.length()) {
            int idx = upper.indexOf(keyword, from);
            if (idx < 0) return -1;
            if (idx == 0 || Character.isWhitespace(upper.charAt(idx - 1))) return idx;
            from = idx + 1;
        }
        return -1;
    }

    // --- Filter expression evaluation ---

    private boolean matchesFilterExpression(JsonNode item, String filterExpression,
                                             JsonNode exprAttrNames, JsonNode exprAttrValues) {
        return ExpressionEvaluator.matches(filterExpression, item, exprAttrNames, exprAttrValues);
    }

    private boolean attributeValuesEqual(JsonNode a, JsonNode b) {
        return ExpressionEvaluator.attributeValuesEqual(a, b);
    }

    /**
     * Returns true if the item has the given attribute with a non-null DynamoDB value.
     * An attribute is considered null if it is the DynamoDB NULL type ({@code {"NULL": true}}).
     */
    static boolean hasNonNullAttribute(JsonNode item, String attrName) {
        JsonNode attr = item.get(attrName);
        if (attr == null) return false;
        return !attr.has("NULL");
    }

    private int compareValues(String a, String b) {
        try {
            return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    /**
     * Finds the index of an arithmetic operator (+ or -) that is outside
     * function parentheses. Returns -1 if none found.
     */
    static int findArithmeticOperator(String expr) {
        int depth = 0;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && (c == '+' || c == '-')) {
                // Ensure this is a binary operator, not a sign at the start or after '('
                if (i > 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * Whether {@code value} opens with a call to {@code functionName}, tolerating optional
     * whitespace between the function name and the opening parenthesis. DynamoDB's
     * UpdateExpression grammar is whitespace-insensitive there, but SDKs commonly emit the
     * spaced form (e.g. PynamoDB always generates {@code "list_append (x, y)"}), which a plain
     * {@code startsWith(functionName + "(")} rejects.
     */
    static boolean startsWithFunctionCall(String value, String functionName) {
        return value.startsWith(functionName)
                && value.substring(functionName.length()).stripLeading().startsWith("(");
    }

    private String[] extractFunctionArgs(String funcCall) {
        int open = funcCall.indexOf('(');
        int close = funcCall.lastIndexOf(')');
        if (open >= 0 && close > open) {
            String inner = funcCall.substring(open + 1, close);
            String[] args = inner.split(",", 2);
            for (int i = 0; i < args.length; i++) {
                args[i] = args[i].trim();
            }
            return args;
        }
        return new String[]{funcCall};
    }

    // --- Helper methods ---

    private static String regionKey(String region, String tableName) {
        return region + "::" + tableName;
    }

    // itemsByTable/itemLocks are plain fields, unlike tableStore/itemStore, so they get no
    // automatic account prefixing — without this, two accounts with a same-named table would
    // share one item map. Matches scanAllAccountsRaw()'s key format, so a raw key from there
    // can be used directly as an itemsByTable/itemLocks key.
    private String scopedItemsKey(String storageKey) {
        return regionResolver.getAccountId() + "/" + storageKey;
    }

    private ConcurrentSkipListMap<String, JsonNode> currentItems(String storageKey, boolean create) {
        return itemsFor(storageKey, null, create);
    }

    private ConcurrentSkipListMap<String, JsonNode> itemsFor(
            String storageKey,
            Map<String, ConcurrentSkipListMap<String, JsonNode>> stagedItems,
            boolean create) {
        if (stagedItems != null) {
            if (create) {
                return stagedItems.computeIfAbsent(storageKey, ignored -> new ConcurrentSkipListMap<>());
            }
            return stagedItems.get(storageKey);
        }
        return create
                ? itemsByTable.computeIfAbsent(scopedItemsKey(storageKey), k -> new ConcurrentSkipListMap<>())
                : itemsByTable.get(scopedItemsKey(storageKey));
    }

    private DynamoDbTransactionConflicts.Item scopedItem(String storageKey, String itemKey) {
        return new DynamoDbTransactionConflicts.Item(scopedItemsKey(storageKey), itemKey);
    }

    private <T> T withItemLock(String storageKey, String itemKey, Supplier<T> body) {
        return withScopedItemLock(scopedItemsKey(storageKey), itemKey, body);
    }

    // The sweeper has no request scope, so it locks with the raw account-scoped key instead of scopedItemsKey.
    private <T> T withScopedItemLock(String scopedKey, String itemKey, Supplier<T> body) {
        DynamoDbTransactionConflicts.Item item = new DynamoDbTransactionConflicts.Item(scopedKey, itemKey);
        itemLocks.lock(item);
        try {
            return body.get();
        } finally {
            itemLocks.unlock(item);
        }
    }

    // AWS words a key rejection by the surface the key arrived on. A PutItem item body
    // names the mismatched types, a Key argument and a BatchWriteItem entry report a
    // schema mismatch instead. An empty key value is worded the same on every surface.
    // A Key argument and a BatchWriteItem DeleteRequest key may hold only the key attributes.
    enum KeySurface { ITEM_BODY, KEY_ARGUMENT, BATCH_WRITE, BATCH_DELETE }

    String buildItemKey(TableDefinition table, JsonNode item) {
        return buildItemKey(table, item, KeySurface.ITEM_BODY);
    }

    String buildItemKey(TableDefinition table, JsonNode item, boolean isKeyArg) {
        return buildItemKey(table, item, isKeyArg ? KeySurface.KEY_ARGUMENT : KeySurface.ITEM_BODY);
    }

    String buildItemKey(TableDefinition table, JsonNode item, KeySurface surface) {
        String itemKey = buildItemKeyValues(table, item, surface);
        if (surface == KeySurface.KEY_ARGUMENT || surface == KeySurface.BATCH_DELETE) {
            requireKeyElementsOnly(table, item);
        }
        return itemKey;
    }

    void requireKeyElementsOnly(TableDefinition table, JsonNode key) {
        String pkName = table.getPartitionKeyName();
        String skName = table.getSortKeyName();
        for (String name : key.propertyNames()) {
            if (!name.equals(pkName) && !name.equals(skName)) {
                throw new KeySchemaMismatchException("The provided key element does not match the schema");
            }
        }
    }

    private String buildItemKeyValues(TableDefinition table, JsonNode item, KeySurface surface) {
        String pkName = table.getPartitionKeyName();
        JsonNode pkAttr = item.get(pkName);
        if (pkAttr == null) {
            throw missingKeyException(surface);
        }
        validateKeyAttributeValue(table, pkAttr, pkName, surface);
        DynamoDbAttributeValueValidator.requireBase64(pkAttr);
        validateKeySize(pkAttr, true);

        String skName = table.getSortKeyName();
        if (skName != null) {
            JsonNode skAttr = item.get(skName);
            if (skAttr == null) {
                throw missingKeyException(surface);
            }
            validateKeyAttributeValue(table, skAttr, skName, surface);
            DynamoDbAttributeValueValidator.requireBase64(skAttr);
            validateKeySize(skAttr, false);
        }
        return itemKey(item, pkName, skName);
    }

    private String partitionKeyPrefix(JsonNode item, String pkName) {
        return DynamoDbKeyHash.hex(item, List.of(pkName)) + encodeKeySegment(extractScalarValue(item.get(pkName)));
    }

    private String itemKey(JsonNode item, String pkName, String skName) {
        String key = partitionKeyPrefix(item, pkName);
        JsonNode skAttr = skName == null ? null : item.get(skName);
        if (skAttr == null) {
            return key;
        }
        String sortable = key + "#" + HexFormat.of().formatHex(DynamoDbKeyHash.bytesOf(skAttr));
        // Earlier versions stored B keys that are not base64. Their bytes can equal those of another key.
        return skAttr.has("B") ? sortable + "#" + extractScalarValue(skAttr) : sortable;
    }

    // '#' separates composite key segments in the in-memory map. Escape it and the escape
    // character inside each segment so legal string key values cannot produce the same map key.
    static String encodeKeySegment(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf('#') < 0 && value.indexOf('\\') < 0) {
            return value;
        }
        return value.replace("\\", "\\\\").replace("#", "\\#");
    }

    private void validateKeySize(JsonNode attr, boolean partitionKey) {
        int limit = partitionKey ? 2048 : 1024;
        if ((attr.has("S") || attr.has("B")) && DynamoDbItemSize.attributeValueSize(attr) > limit) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Size of "
                    + (partitionKey ? "hashkey" : "rangekey")
                    + " has exceeded the maximum size limit of " + limit + " bytes", 400);
        }
    }

    private AwsException missingKeyException(KeySurface surface) {
        if (surface == KeySurface.ITEM_BODY) {
            return new AwsException("ValidationException",
                    "One of the required keys was not given a value", 400);
        }
        return new AwsException("ValidationException",
                "The provided key element does not match the schema", 400);
    }

    // A wire-format AttributeValue must be a JSON object with exactly one type member.
    // AWS enforces this for every attribute value; floci additionally relies on it
    // wherever a value becomes part of a storage or index key.
    private void validateAttributeValueShape(JsonNode attr) {
        if (!attr.isObject()) {
            // AWS's protocol layer rejects non-object values before validation runs.
            throw new AwsException("SerializationException", "Unexpected value type in payload", 400);
        }
        if (attr.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Supplied AttributeValue is empty, must contain exactly one of the supported datatypes", 400);
        }
        if (attr.size() > 1) {
            throw new AwsException("ValidationException",
                    "Supplied AttributeValue has more than one datatypes set, "
                    + "must contain exactly one of the supported datatypes", 400);
        }
    }

    private void validateKeyAttributeValue(TableDefinition table, JsonNode attr, String keyName,
                                            KeySurface surface) {
        if (attr == null) {
            return;
        }
        validateAttributeValueShape(attr);
        String expectedType = table.attributeType(keyName);
        if (expectedType != null && !attr.has(expectedType)) {
            if (surface == KeySurface.ITEM_BODY) {
                throw new KeySchemaMismatchException(
                        "One or more parameter values were invalid: Type mismatch for key " + keyName
                        + " expected: " + expectedType + " actual: " + attr.propertyNames().iterator().next());
            }
            throw new KeySchemaMismatchException("The provided key element does not match the schema");
        }
        if (attr.has("S") && JsonNodes.asText(attr.get("S")).isEmpty()) {
            throw DynamoDbKeyValueErrors.emptyKeyValue("S", keyName);
        }
        if (attr.has("B") && JsonNodes.asText(attr.get("B")).isEmpty()) {
            throw DynamoDbKeyValueErrors.emptyKeyValue("B", keyName);
        }
    }

    // AWS validates GSI/LSI key attribute values on every write that produces the item,
    // but only when the attribute is present — sparse indexes allow it to be absent.
    private enum IndexKeyWrite {
        PUT, ATTRIBUTE_UPDATES, UPDATE_EXPRESSION;

        boolean isUpdate() {
            return this != PUT;
        }
    }

    private void validateIndexKeyTypes(TableDefinition table, JsonNode item, IndexKeyWrite write) {
        forEachSecondaryIndexKeySchema(table, (indexName, keySchema) ->
                validateIndexKeySchema(table, item, indexName, keySchema, write));
        IndexKeyWrite vectorWrite = write == IndexKeyWrite.UPDATE_EXPRESSION ? IndexKeyWrite.ATTRIBUTE_UPDATES : write;
        for (VectorIndex vectorIndex : table.getVectorIndexes()) {
            validateVectorIndexWrite(table, item, vectorIndex, vectorWrite);
        }
    }

    private void requireKnownIndexKeyTypes(TableDefinition table, String updateExpression, JsonNode names,
                                           JsonNode values) {
        if (updateExpression.isEmpty()) {
            return;
        }
        List<DynamoDbUpdateExpressionSyntax.KnownAssignment> known =
                DynamoDbUpdateExpressionSyntax.knownAssignments(updateExpression, names, values);
        if (known.isEmpty()) {
            return;
        }
        forEachSecondaryIndexKeySchema(table, (indexName, keySchema) ->
                requireKnownKeyTypes(table, known, indexName, keySchema));
    }

    private static void forEachSecondaryIndexKeySchema(TableDefinition table,
                                                       BiConsumer<String, List<KeySchemaElement>> check) {
        if (table.getGlobalSecondaryIndexes() != null) {
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                if (!gsi.inAllocation()) {
                    check.accept(gsi.getIndexName(), gsi.getKeySchema());
                }
            }
        }
        if (table.getLocalSecondaryIndexes() != null) {
            for (LocalSecondaryIndex lsi : table.getLocalSecondaryIndexes()) {
                check.accept(lsi.getIndexName(), lsi.getKeySchema());
            }
        }
    }

    private void requireKnownKeyTypes(TableDefinition table,
                                      List<DynamoDbUpdateExpressionSyntax.KnownAssignment> known,
                                      String indexName, List<KeySchemaElement> keySchema) {
        if (keySchema == null) {
            return;
        }
        for (KeySchemaElement element : keySchema) {
            String attrName = element.getAttributeName();
            String expectedType = table.attributeType(attrName);
            // A table key refuses any update as part of the key, whatever its type.
            if (expectedType == null || attrName.equals(table.getPartitionKeyName())
                    || attrName.equals(table.getSortKeyName())) {
                continue;
            }
            for (DynamoDbUpdateExpressionSyntax.KnownAssignment assignment : known) {
                if (!assignment.attribute().equals(attrName)) {
                    continue;
                }
                if (!expectedType.equals(assignment.type())) {
                    throw DynamoDbKeyValueErrors.indexKeyTypeMismatch(attrName, expectedType,
                            assignment.reportedType(), indexName);
                }
                if (assignment.value() != null) {
                    requireNonEmptyIndexKeyValue(assignment.value(), indexName, attrName, true);
                }
            }
        }
    }

    // A vector index constrains the shape of the vector attribute and, through its search
    // schema, the HASH attribute it partitions on. An item carrying neither is written and
    // left out of the index; one carrying a vector of the wrong shape is refused.
    private void validateVectorIndexWrite(TableDefinition table, JsonNode item,
                                          VectorIndex index, IndexKeyWrite write) {
        JsonNode vector = item.get(index.getVectorAttributeName());
        if (vector != null) {
            validateVectorAttribute(vector, index);
        }
        String hashAttribute = index.getHashAttributeName();
        if (hashAttribute != null) {
            validateIndexKeySchema(table, item, index.getIndexName(),
                    List.of(new KeySchemaElement(hashAttribute, "HASH")), write);
        }
    }

    // AWS punctuates these three inconsistently, which is reproduced here character for
    // character: "Actual: S." carries a period and "Actual: 2" and "list" do not.
    private void validateVectorAttribute(JsonNode vector, VectorIndex index) {
        String attributeName = index.getVectorAttributeName();
        String indexName = index.getIndexName();
        validateAttributeValueShape(vector);
        JsonNode components = vector.get("L");
        if (components == null || !components.isArray()) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid. Invalid type for parameter "
                    + attributeName + ", Expected: 32-bit floating point number list IndexName: "
                    + indexName, 400);
        }
        Long dimensions = index.getDimensions();
        if (components.size() != dimensions) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid. Invalid size for parameter "
                    + attributeName + ", Expected: " + dimensions
                    + ", Actual: " + components.size() + " IndexName: " + indexName, 400);
        }
        for (int i = 0; i < components.size(); i++) {
            JsonNode component = components.get(i);
            validateAttributeValueShape(component);
            if (!component.has("N")) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid. Invalid type for parameter "
                        + attributeName + "[" + i + "], Expected: 32-bit floating point number, "
                        + "Actual: " + component.propertyNames().iterator().next() + ". IndexName: " + indexName, 400);
            }
        }
    }

    private void validateIndexKeySchema(TableDefinition table, JsonNode item,
                                        String indexName, List<KeySchemaElement> keySchema,
                                        IndexKeyWrite write) {
        if (keySchema == null) {
            return;
        }
        for (KeySchemaElement element : keySchema) {
            String attrName = element.getAttributeName();
            JsonNode attr = item.get(attrName);
            if (attr == null) {
                continue;
            }
            validateAttributeValueShape(attr);
            String expectedType = table.attributeType(attrName);
            if (expectedType != null && !attr.has(expectedType)) {
                if (write == IndexKeyWrite.UPDATE_EXPRESSION) {
                    throw DynamoDbKeyValueErrors.indexKeyUnsupportedType();
                }
                throw DynamoDbKeyValueErrors.indexKeyTypeMismatch(attrName, expectedType,
                        attr.propertyNames().iterator().next(), indexName);
            }
            requireNonEmptyIndexKeyValue(attr, indexName, attrName, write.isUpdate());
        }
    }

    private static void requireNonEmptyIndexKeyValue(JsonNode value, String indexName, String attrName,
                                                     boolean isUpdate) {
        for (String type : List.of("S", "B")) {
            if (value.has(type) && JsonNodes.asText(value.get(type)).isEmpty()) {
                throw emptyIndexKeyValue(type, indexName, attrName, isUpdate);
            }
        }
    }

    // AWS uses different wording for UpdateItem than for writes of a whole item.
    private static AwsException emptyIndexKeyValue(String type, String indexName, String attrName,
                                                   boolean isUpdate) {
        if (isUpdate) {
            return new AwsException("ValidationException",
                    "One or more parameter values are not valid. The update expression attempted to "
                    + "update a secondary index key to a value that is not supported. "
                    + "The AttributeValue for a key attribute cannot contain an "
                    + DynamoDbKeyValueErrors.emptyValueKind(type) + ".", 400);
        }
        return DynamoDbKeyValueErrors.emptyIndexKeyValue(type, indexName, attrName);
    }

    private String olderItemKey(JsonNode item, String pkName, String skName) {
        String key = encodeKeySegment(extractScalarValue(item.get(pkName)));
        return skName == null ? key : key + "#" + encodeKeySegment(extractScalarValue(item.get(skName)));
    }

    private String buildItemKeyFromNode(JsonNode item, String pkName, String skName) {
        return item.get(pkName) == null ? "" : itemKey(item, pkName, skName);
    }

    // Emits a LastEvaluatedKey carrying every key attribute of the access path, partition keys first,
    // and the table key of an index read so the cursor uniquely identifies a row. See floci-io/floci#1675.
    JsonNode buildKeyNode(TableDefinition table, JsonNode item, DynamoDbAccessPath accessPath) {
        Set<String> names = new LinkedHashSet<>(accessPath.partitionKeyNames());
        names.addAll(accessPath.sortKeyNames());
        if (accessPath.isIndex()) {
            names.add(table.getPartitionKeyName());
            if (table.getSortKeyName() != null) {
                names.add(table.getSortKeyName());
            }
        }
        ObjectNode keyNode = JsonNodeFactory.instance.objectNode();
        for (String name : names) {
            JsonNode attr = item.get(name);
            if (attr != null) {
                keyNode.set(name, attr);
            }
        }
        return keyNode;
    }

    private String extractScalarValue(JsonNode attrValue) {
        if (attrValue == null) return null;
        if (attrValue.has("S")) return JsonNodes.asText(attrValue.get("S"));
        if (attrValue.has("N")) {
            String raw = JsonNodes.asText(attrValue.get("N"));
            try { return DynamoDbNumberUtils.validateAndNormalize(raw); }
            catch (Exception e) { return raw; }
        }
        if (attrValue.has("B")) return JsonNodes.asText(attrValue.get("B"));
        if (attrValue.has("BOOL")) return JsonNodes.asText(attrValue.get("BOOL"));
        return JsonNodes.asText(attrValue);
    }

    private boolean matchesAttributeValue(JsonNode attrValue, String expected) {
        if (attrValue == null || expected == null) return false;
        String actual = extractScalarValue(attrValue);
        return expected.equals(actual);
    }

    private String extractComparisonValue(JsonNode condition) {
        return extractScalarValue(comparisonAttribute(condition));
    }

    private static JsonNode comparisonAttribute(JsonNode condition) {
        if (condition == null) return null;
        JsonNode attrValueList = condition.get("AttributeValueList");
        if (attrValueList != null && attrValueList.isArray() && !attrValueList.isEmpty()) {
            return attrValueList.get(0);
        }
        return null;
    }

    private boolean matchesKeyCondition(JsonNode attrValue, JsonNode condition) {
        if (condition == null) return true;
        String op = condition.has("ComparisonOperator") ? JsonNodes.asText(condition.get("ComparisonOperator")) : "EQ";
        JsonNode avl = condition.get("AttributeValueList");
        JsonNode compareAttr = avl != null && avl.isArray() && !avl.isEmpty() ? avl.get(0) : null;
        String compareValue = extractScalarValue(compareAttr);
        String actual = extractScalarValue(attrValue);

        return switch (op) {
            case "EQ" -> {
                if (attrValue == null || compareAttr == null) {
                    yield false;
                }
                // Deep equality, so set/list/map values compare by content rather than
                // collapsing to an empty scalar and matching everything.
                yield attributeValuesEqual(attrValue, compareAttr);
            }
            case "NE" -> {
                if (attrValue == null || compareAttr == null) {
                    yield true;
                }
                yield !attributeValuesEqual(attrValue, compareAttr);
            }
            case "NULL" -> attrValue == null;
            case "NOT_NULL" -> attrValue != null;
            case "BEGINS_WITH" -> actual != null && compareValue != null && actual.startsWith(compareValue);
            case "CONTAINS" -> attrValue != null && compareAttr != null
                    && ExpressionEvaluator.contains(attrValue, compareAttr);
            case "NOT_CONTAINS" -> attrValue == null || compareAttr == null
                    || !ExpressionEvaluator.contains(attrValue, compareAttr);
            case "IN" -> {
                if (actual == null || avl == null) yield false;
                for (JsonNode v : avl) { if (actual.equals(extractScalarValue(v))) yield true; }
                yield false;
            }
            case "GT" -> actual != null && compareValue != null
                    && ExpressionEvaluator.compareAttributeValues(attrValue, compareAttr) > 0;
            case "GE" -> actual != null && compareValue != null
                    && ExpressionEvaluator.compareAttributeValues(attrValue, compareAttr) >= 0;
            case "LT" -> actual != null && compareValue != null
                    && ExpressionEvaluator.compareAttributeValues(attrValue, compareAttr) < 0;
            case "LE" -> actual != null && compareValue != null
                    && ExpressionEvaluator.compareAttributeValues(attrValue, compareAttr) <= 0;
            case "BETWEEN" -> {
                if (actual == null || avl == null || avl.size() < 2) yield false;
                yield ExpressionEvaluator.compareAttributeValues(attrValue, avl.get(0)) >= 0
                        && ExpressionEvaluator.compareAttributeValues(attrValue, avl.get(1)) <= 0;
            }
            default -> true;
        };
    }

    private static int compareKeyAttributes(JsonNode a, JsonNode b, List<String> keyNames) {
        for (String name : keyNames) {
            JsonNode aAttr = a.get(name);
            JsonNode bAttr = b.get(name);
            int cmp;
            if (aAttr == null && bAttr == null) {
                cmp = 0;
            } else if (aAttr == null) {
                cmp = -1;
            } else if (bAttr == null) {
                cmp = 1;
            } else {
                cmp = ExpressionEvaluator.compareAttributeValues(aAttr, bAttr);
            }
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private void validateExclusiveStartKeyWithinQuery(JsonNode exclusiveStartKey, TableDefinition table,
                                                      DynamoDbAccessPath accessPath, JsonNode keyConditions,
                                                      String keyConditionExpression, JsonNode expressionAttrValues,
                                                      JsonNode expressionAttrNames) {
        if (exclusiveStartKey == null || exclusiveStartKey.isNull()) {
            return;
        }
        DynamoDbAccessPathValidator.validateExclusiveStartKey(exclusiveStartKey, table, accessPath);

        boolean withinBounds = keyConditionExpression != null
                ? ExpressionEvaluator.matches(keyConditionExpression, exclusiveStartKey,
                        expressionAttrNames, expressionAttrValues)
                : keyConditions.properties().stream().allMatch(entry ->
                        matchesKeyCondition(exclusiveStartKey.get(entry.getKey()), entry.getValue()));
        if (!withinBounds) {
            throw new AwsException("ValidationException",
                    "The provided starting key is outside query boundaries based on provided condition", 400);
        }
    }

    private Collection<JsonNode> queryCandidates(ConcurrentSkipListMap<String, JsonNode> items,
                                                DynamoDbAccessPath accessPath, JsonNode partitionKeyValue) {
        if (accessPath.isGlobalSecondaryIndex() || partitionKeyValue == null) {
            return items.values();
        }
        String pkName = accessPath.partitionKeyName();
        String encodedPk = partitionKeyPrefix(JsonNodeFactory.instance.objectNode().set(pkName, partitionKeyValue),
                pkName);
        if (accessPath.sortKeyName() == null) {
            return items.subMap(encodedPk, true, encodedPk, true).values();
        }
        // Increment the separator for an exclusive upper bound covering every sort-key suffix.
        return items.subMap(encodedPk + "#", true, encodedPk + "$", false).values();
    }

    // A read that stops at Limit on its last match leaves out LastEvaluatedKey when the partition
    // holds another item past it, which the key condition then excludes. A table read also leaves
    // it out on the condition's inclusive bound, as no other item can share that key. A table without a
    // sort key holds one item in a partition.
    private static boolean endsKeyRange(List<JsonNode> partition, DynamoDbAccessPath accessPath, JsonNode last,
                                        Comparator<JsonNode> readOrder, Supplier<JsonNode> inclusiveEnd) {
        if (!accessPath.isIndex() && accessPath.sortKeyName() == null) {
            return true;
        }
        JsonNode end = inclusiveEnd.get();
        if (end != null && ExpressionEvaluator.compareAttributeValues(last.get(accessPath.sortKeyName()), end) == 0) {
            return true;
        }
        List<String> partitionKeys = accessPath.partitionKeyNames();
        for (JsonNode item : partition) {
            if (compareKeyAttributes(item, last, partitionKeys) == 0
                    && accessPath.contains(item)
                    && readOrder.compare(item, last) > 0) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode keyRangeInclusiveEnd(DynamoDbAccessPath accessPath, JsonNode keyConditions,
                                                 String keyConditionExpression, JsonNode exprAttrNames,
                                                 JsonNode exprAttrValues, boolean forward) {
        String sortKey = accessPath.sortKeyName();
        if (accessPath.isIndex() || sortKey == null) {
            return null;
        }
        if (keyConditions == null) {
            return keyConditionExpression == null ? null : DynamoDbAccessPathValidator.keyConditionInclusiveEnd(
                    keyConditionExpression, exprAttrNames, exprAttrValues, sortKey, forward);
        }
        JsonNode condition = keyConditions.get(sortKey);
        JsonNode values = condition == null ? null : condition.get("AttributeValueList");
        if (values == null || values.isEmpty()) {
            return null;
        }
        return switch (JsonNodes.asText(condition.path("ComparisonOperator"), "EQ")) {
            case "EQ" -> values.get(0);
            case "LE" -> forward ? values.get(0) : null;
            case "GE" -> forward ? null : values.get(0);
            case "BETWEEN" -> values.get(forward ? 1 : 0);
            default -> null;
        };
    }

    private List<JsonNode> queryWithExpression(ConcurrentSkipListMap<String, JsonNode> items,
                                                DynamoDbAccessPath accessPath,
                                                String partitionKeyValuePlaceholder,
                                                String expression,
                                                JsonNode expressionAttrValues,
                                                JsonNode exprAttrNames,
                                                List<JsonNode> partition) {
        List<JsonNode> results = new ArrayList<>();
        String partitionKeyName = accessPath.partitionKeyName();
        JsonNode partitionKeyAttribute = expressionAttrValues != null && partitionKeyValuePlaceholder != null
                ? expressionAttrValues.get(partitionKeyValuePlaceholder)
                : null;
        String partitionKeyValue = extractScalarValue(partitionKeyAttribute);
        // Parsed when the first candidate is evaluated, so no candidate means no parse.
        ExpressionEvaluator.Expr keyCondition = null;
        for (JsonNode item : queryCandidates(items, accessPath, partitionKeyAttribute)) {
            if (partitionKeyValue != null
                    && !matchesAttributeValue(item.get(partitionKeyName), partitionKeyValue)) {
                continue;
            }
            partition.add(item);
            if (keyCondition == null) {
                keyCondition = ExpressionEvaluator.parse(expression);
            }
            if (ExpressionEvaluator.evaluate(keyCondition, item, exprAttrNames, expressionAttrValues)) {
                results.add(item);
            }
        }
        return results;
    }

    static AwsException resourceNotFoundException(String tableName) {
        return new AwsException("ResourceNotFoundException",
                "Requested resource not found: Table: " + tableName + " not found", 400);
    }

    private static boolean isHiddenFromCalls(TableDefinition table) {
        return "CREATING".equals(table.getTableStatus()) || "DELETING".equals(table.getTableStatus());
    }

    /** Item calls never name the table, and they treat a CREATING or DELETING table as absent. */
    private static AwsException itemCallResourceNotFound() {
        return new AwsException("ResourceNotFoundException", "Requested resource not found", 400);
    }

    private TableDefinition requireActiveTable(String storageKey) {
        return findActiveTable(storageKey).orElseThrow(DynamoDbService::itemCallResourceNotFound);
    }

    private Optional<TableDefinition> findActiveTable(String storageKey) {
        return tableStore.get(storageKey).filter(table -> !isHiddenFromCalls(table));
    }

    /** Resolves a table for an item call, so a miss reports the message AWS uses there. */
    public TableDefinition requireTableForItemCall(String tableName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        return requireActiveTable(regionKey(region, canonicalTableName));
    }

    /** Finds a table for an item call, which treats a CREATING or DELETING table as absent. */
    public Optional<TableDefinition> findTableForItemCall(String tableName, String region) {
        return findActiveTable(regionKey(region, canonicalTableName(region, tableName)));
    }

    /**
     * Resolves the table for an item call and validates the key it names, without reading the
     * stored item, so a caller can report table and key errors before its own validation.
     */
    public void requireItemCallKey(String tableName, JsonNode keyOrItem, boolean isKeyArg, String region) {
        buildItemKey(requireTableForItemCall(tableName, region), keyOrItem, isKeyArg);
    }

    public record UpdateResult(JsonNode newItem, JsonNode oldItem, List<TouchedPath> touched) {}

    // One path the update expression acted on, with the value there before and after.
    public record TouchedPath(List<Object> tokens, JsonNode oldValue, JsonNode newValue) {}

    public record TransactWriteResult(Map<String, DynamoDbWriteCapacity.Cost> capacity, boolean replayed) {}

    public record TransactGetResult(List<JsonNode> items, Map<String, DynamoDbWriteCapacity.Cost> capacity) {}

    // scannedBytes and readBytes carry the pre-filter size of the read items: DynamoDB bills a
    // Query or Scan on what it read, not on what survived the filter or projection. A Scan
    // charges each partition it reads on its own. fetchedBytes holds the table rows an LSI read
    // fetches, each charged on its own.
    public record ScanResult(List<JsonNode> items, int scannedCount, List<Long> readBytes, JsonNode lastEvaluatedKey,
                            List<Long> fetchedBytes) {}
    public record QueryResult(List<JsonNode> items, int scannedCount, long scannedBytes, JsonNode lastEvaluatedKey,
                              int readSize, List<Long> fetchedBytes) {}

    // --- Export Operations ---

    private static final List<String> EXPORT_FORMATS = List.of("ION", "DYNAMODB_JSON");
    private static final List<String> EXPORT_TYPES = List.of("FULL_EXPORT", "INCREMENTAL_EXPORT");
    private static final List<String> EXPORT_VIEW_TYPES = List.of("NEW_AND_OLD_IMAGES", "NEW_IMAGE");
    private static final List<String> S3_SSE_ALGORITHMS = List.of("AES256", "KMS");
    private static final Duration MIN_INCREMENTAL_EXPORT_PERIOD = Duration.ofMinutes(15);
    private static final Duration MAX_INCREMENTAL_EXPORT_PERIOD = Duration.ofHours(24);

    /** The IncrementalExportSpecification of a request. A member it leaves out is null. */
    public record IncrementalExportRequest(Instant from, Instant to, String viewType) {}

    /**
     * Returns the export already started with this request's ClientToken, or null when the
     * request has no token or the token is new. As on AWS, reusing a token with other
     * parameters is an ExportConflictException. Unlike AWS, a token never expires.
     */
    public ExportDescription findExportByClientToken(Map<String, Object> request, Instant exportTime,
                                                     IncrementalExportRequest incremental) {
        if (!(request.get("ClientToken") instanceof String clientToken) || exportStore == null) {
            return null;
        }
        ExportDescription existing = exportStore.scan(k -> true).stream()
                .filter(d -> inRequestRegion(d.getExportArn()))
                .filter(d -> clientToken.equals(d.getClientToken()))
                .findFirst()
                .orElse(null);
        if (existing != null && !sameExportParameters(existing, request, exportTime, incremental, regionResolver.getRegion())) {
            throw new AwsException("ExportConflictException",
                    "Export conflict: Duplicate request detected with conflicting parameters", 400);
        }
        return existing;
    }

    /**
     * An omitted ExportTime or ExportToTime means "now" on a retry too, so only an explicit one is
     * compared. An incremental export ignores ExportTime, so its retry does not compare it. An omitted
     * ExportViewType is NEW_AND_OLD_IMAGES, as exportTable stores it.
     */
    private static boolean sameExportParameters(ExportDescription existing, Map<String, Object> request,
                                                Instant exportTime, IncrementalExportRequest incremental,
                                                String region) {
        return sameTable(existing.getTableArn(), request.get("TableArn"), region)
                && Objects.equals(existing.getS3Bucket(), request.get("S3Bucket"))
                && Objects.equals(existing.getS3Prefix(), request.get("S3Prefix"))
                && Objects.equals(existing.getS3BucketOwner(), request.get("S3BucketOwner"))
                && Objects.equals(existing.getExportFormat(), orDefault(request.get("ExportFormat"), "DYNAMODB_JSON"))
                && Objects.equals(orDefault(existing.getExportType(), "FULL_EXPORT"),
                        orDefault(request.get("ExportType"), "FULL_EXPORT"))
                && Objects.equals(existing.getS3SseAlgorithm(), orDefault(request.get("S3SseAlgorithm"), "AES256"))
                && Objects.equals(existing.getS3SseKmsKeyId(), request.get("S3SseKmsKeyId"))
                && (exportTime == null || incremental != null || sameTime(existing.getExportTime(), exportTime))
                && sameIncrementalExport(existing.getIncrementalExportSpecification(), incremental);
    }

    /**
     * exportTable resolves TableArn by table name, from a name or any ARN of the table, and stores the
     * table's own ARN. A retry therefore compares the resolved name, not the text of TableArn.
     */
    private static boolean sameTable(String exportedTableArn, Object requestedTable, String region) {
        return requestedTable instanceof String table
                && DynamoDbTableNames.resolve(exportedTableArn)
                        .equals(DynamoDbTableNames.resolveWithRegion(table, region).name());
    }

    private static boolean sameIncrementalExport(IncrementalExportSpecification existing,
                                                 IncrementalExportRequest incremental) {
        if (existing == null || incremental == null) {
            return existing == null && incremental == null;
        }
        return sameTime(existing.getExportFromTime(), incremental.from())
                && (incremental.to() == null || sameTime(existing.getExportToTime(), incremental.to()))
                && Objects.equals(existing.getExportViewType(), orDefault(incremental.viewType(), "NEW_AND_OLD_IMAGES"));
    }

    private static boolean sameTime(BigDecimal stored, Instant requested) {
        return stored != null && requested != null && stored.compareTo(epochSeconds(requested)) == 0;
    }

    private static Object orDefault(Object value, String fallback) {
        return value != null ? value : fallback;
    }

    /** As on AWS, an ExportTime after LatestRestorableDateTime is accepted up to now. */
    public ExportDescription exportTable(Map<String, Object> request, Instant exportTime,
                                         IncrementalExportRequest incremental, String region) {
        String tableArn = (String) request.get("TableArn");
        String s3Bucket = (String) request.get("S3Bucket");
        String s3Prefix = request.containsKey("S3Prefix") ? (String) request.get("S3Prefix") : null;
        String exportFormat = request.get("ExportFormat") != null ? (String) request.get("ExportFormat") : "DYNAMODB_JSON";
        String exportType = (String) request.get("ExportType");
        String clientToken = request.containsKey("ClientToken") ? (String) request.get("ClientToken") : null;
        String s3SseAlgorithm = request.containsKey("S3SseAlgorithm") ? (String) request.get("S3SseAlgorithm") : null;
        String s3SseKmsKeyId = request.containsKey("S3SseKmsKeyId") ? (String) request.get("S3SseKmsKeyId") : null;
        String s3BucketOwner = request.containsKey("S3BucketOwner") ? (String) request.get("S3BucketOwner") : null;

        List<String> violations = new ArrayList<>();
        if (s3SseAlgorithm != null && !S3_SSE_ALGORITHMS.contains(s3SseAlgorithm)) {
            violations.add(SmithyValidationErrors.notInEnum(s3SseAlgorithm, "s3SseAlgorithm", S3_SSE_ALGORITHMS));
        }
        String prefixLengthViolation = s3Prefix == null ? null
                : SmithyValidationErrors.lengthOutOfRange("s3Prefix", s3Prefix, 0, 1024);
        if (prefixLengthViolation != null) {
            violations.add(prefixLengthViolation);
        }
        if (exportType != null && !EXPORT_TYPES.contains(exportType)) {
            violations.add(SmithyValidationErrors.notInEnum(exportType, "exportType", EXPORT_TYPES));
        }
        if (incremental != null && incremental.viewType() != null && !EXPORT_VIEW_TYPES.contains(incremental.viewType())) {
            violations.add(SmithyValidationErrors.notInEnum(incremental.viewType(),
                    "incrementalExportSpecification.exportViewType", EXPORT_VIEW_TYPES));
        }
        if (!EXPORT_FORMATS.contains(exportFormat)) {
            violations.add(SmithyValidationErrors.notInEnum(exportFormat, "exportFormat", EXPORT_FORMATS));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        prefixLengthViolation = s3Prefix == null ? null
                : SmithyValidationErrors.lengthOutOfRange("s3Prefix", s3Prefix, 3, Integer.MAX_VALUE);
        if (prefixLengthViolation != null) {
            throw new AwsException("ValidationException", "Invalid Request: "
                    + SmithyValidationErrors.message(List.of(prefixLengthViolation)), 400);
        }

        DynamoDbTableNames.ResolvedTableRef ref = DynamoDbTableNames.resolveWithRegion(tableArn, region);
        String tableName = ref.name();
        String tableRegion = ref.region() != null ? ref.region() : region;
        String storageKey = regionKey(tableRegion, tableName);

        TableDefinition table = requireBackupSource(storageKey, tableArn);
        boolean incrementalExport = "INCREMENTAL_EXPORT".equals(exportType);
        if (incrementalExport && incremental == null) {
            throw invalidExportRequest("Incremental Export Specification expected when export type is set as Incremental Export");
        }
        if (!incrementalExport && incremental != null) {
            throw invalidExportRequest(exportType == null
                    ? "Export Type expected to be Incremental Export when incremental export specification is provided"
                    : "When Export Type is Full Export , Incremental Export Specification should not be provided");
        }
        if (incrementalExport && incremental.from() == null) {
            throw invalidExportRequest("ExportFromTime must be provided in IncrementalExportSpecification");
        }
        if (s3Prefix != null && 948 < s3Prefix.getBytes(StandardCharsets.UTF_8).length) {
            throw new AwsException("ValidationException", "Invalid Request: S3 Prefix is too long", 400);
        }
        Instant now = clock.instant();
        // AWS cannot enable point-in-time recovery until seconds after the creation, so its
        // EarliestRestorableDateTime is never in the creation second.
        Instant creationSecond = table.getCreationDateTime().truncatedTo(ChronoUnit.SECONDS);
        Instant startTime;
        Instant exportFromTime = null;
        Instant exportToTime = null;
        if (incrementalExport) {
            startTime = now.truncatedTo(ChronoUnit.SECONDS);
            exportFromTime = incremental.from();
            exportToTime = incremental.to() != null ? incremental.to() : startTime;
            checkIncrementalExportPeriod(exportFromTime, exportToTime, creationSecond, now);
        } else {
            startTime = now.truncatedTo(ChronoUnit.MILLIS);
            if (exportTime != null && (exportTime.isBefore(creationSecond) || startTime.isBefore(exportTime))) {
                throw new AwsException("InvalidExportTimeException", "Export Time is invalid", 400);
            }
        }
        if (!table.isPointInTimeRecoveryEnabled()) {
            throw new AwsException("PointInTimeRecoveryUnavailableException",
                    "Point in time recovery is not enabled for table '" + table.getTableName() + "'", 400);
        }
        Instant readFrom = incrementalExport ? exportFromTime : exportTime;
        if (readFrom != null
                && readFrom.isBefore(pointInTimeRecovery.window(withPointInTimeStart(storageKey, table)).earliest())) {
            throw new AwsException("InvalidExportTimeException", incrementalExport
                    ? "Export period from time cannot be earlier than the Point in Time Recovery window"
                    : "Point in Time Recovery is not available for specified export time", 400);
        }
        Instant time = exportTime != null ? exportTime : startTime;

        String exportId = DynamoDbBackupArns.timedId(startTime);
        String exportArn = regionResolver.buildArn("dynamodb", tableRegion, regionResolver.getAccountId(), "table/" + table.getTableName() + "/export/" + exportId);

        ExportDescription desc = new ExportDescription();
        desc.setExportArn(exportArn);
        desc.setExportStatus("IN_PROGRESS");
        desc.setTableArn(table.getTableArn());
        desc.setTableId(table.getTableId());
        desc.setS3Bucket(s3Bucket);
        desc.setS3Prefix(s3Prefix);
        desc.setExportFormat(exportFormat);
        desc.setExportType(exportType);
        if (incrementalExport) {
            desc.setIncrementalExportSpecification(new IncrementalExportSpecification(epochSeconds(exportFromTime),
                    epochSeconds(exportToTime), incremental.viewType() != null ? incremental.viewType() : "NEW_AND_OLD_IMAGES"));
        } else {
            desc.setExportTime(epochSeconds(time));
        }
        desc.setStartTime(epochSeconds(startTime));
        desc.setClientToken(clientToken);
        desc.setS3SseAlgorithm(s3SseAlgorithm != null ? s3SseAlgorithm : "AES256");
        desc.setS3SseKmsKeyId(s3SseKmsKeyId);
        desc.setS3BucketOwner(s3BucketOwner);

        if (exportStore != null) {
            exportStore.put(exportArn, desc);
        }

        ConcurrentSkipListMap<String, JsonNode> tableItems = itemsByTable.get(scopedItemsKey(storageKey));
        Map<String, JsonNode> liveItems = tableItems != null ? tableItems : Map.of();
        List<JsonNode> snapshot = incrementalExport
                ? DynamoDbExportRecords.records(pointInTimeRecovery.changesBetween(regionResolver.getAccountId(),
                        storageKey, liveItems, exportFromTime, exportToTime,
                        (itemKey, read) -> withItemLock(storageKey, itemKey, read)), table,
                        "NEW_IMAGE".equals(incremental.viewType()))
                : pointInTimeRecovery.itemsAt(regionResolver.getAccountId(), storageKey, liveItems, time,
                        (itemKey, read) -> withItemLock(storageKey, itemKey, read));

        // The worker gets its own copy so the object serialized into this response never
        // changes underneath the handler, and the request account so its writes land there.
        String accountId = regionResolver.getAccountId();
        ExportDescription worker = objectMapper.convertValue(desc, ExportDescription.class);
        exportExecutor.execute(() -> RequestScopes.runAs(accountId, () -> runExport(worker, snapshot, exportArn)));

        return desc;
    }

    /** AWS puts an incremental export's data files in a data folder that all its exports share. */
    private void runExport(ExportDescription desc, List<JsonNode> snapshot, String exportArn) {
        try {
            String s3Bucket = desc.getS3Bucket();
            String exportId = exportArn.substring(exportArn.lastIndexOf('/') + 1);
            String prefix = desc.getS3Prefix();
            // AWS adds no slash after a prefix that ends with one.
            String exportRoot = (prefix == null ? "" : prefix.endsWith("/") ? prefix : prefix + "/") + "AWSDynamoDB/";
            String exportDir = exportRoot + exportId + "/";
            boolean incremental = desc.getIncrementalExportSpecification() != null;

            try {
                writeExportFile(s3Bucket, exportDir + "_started", new byte[0]);
            } catch (AwsException e) {
                if ("NoSuchBucket".equals(e.getErrorCode())) {
                    desc.setExportStatus("FAILED");
                    desc.setFailureCode("S3NoSuchBucket");
                    desc.setFailureMessage("The specified bucket does not exist: " + s3Bucket);
                    desc.setEndTime(epochSeconds(clock.instant()));
                    if (exportStore != null) {
                        exportStore.put(exportArn, desc);
                    }
                    return;
                }
                throw e;
            }

            boolean ion = "ION".equals(desc.getExportFormat());
            byte[] gzipData = buildGzipExportData(snapshot, ion, incremental);
            String dataKey = (incremental ? exportRoot : exportDir) + "data/" + exportFileName()
                    + (ion ? ".ion.gz" : ".json.gz");
            ObjectNode dataFile = objectMapper.createObjectNode();
            dataFile.put("itemCount", snapshot.size());
            dataFile.put("md5Checksum", Base64.getEncoder().encodeToString(Digests.md5(gzipData)));
            dataFile.put("etag", writeExportFile(s3Bucket, dataKey, gzipData));
            dataFile.put("dataFileS3Key", dataKey);
            String manifestFilesKey = exportDir + "manifest-files.json";
            writeExportManifest(s3Bucket, manifestFilesKey, objectMapper.writeValueAsString(dataFile) + "\n");

            desc.setEndTime(epochSeconds(clock.instant()));
            desc.setItemCount((long) snapshot.size());
            // AWS bills an incremental export for at least 10 MB.
            desc.setBilledSizeBytes(incremental ? Math.max(10_000_000L, gzipData.length) : gzipData.length);
            String manifestSummaryKey = exportDir + "manifest-summary.json";
            writeExportManifest(s3Bucket, manifestSummaryKey, manifestSummary(desc, manifestFilesKey));

            desc.setExportStatus("COMPLETED");
            desc.setExportManifest(manifestSummaryKey);
            if (exportStore != null) {
                exportStore.put(exportArn, desc);
            }
            LOG.infov("Export completed: {0}, items={1}", exportArn, snapshot.size());

        } catch (Exception e) {
            LOG.errorv(e, "Export failed: {0}", exportArn);
            desc.setExportStatus("FAILED");
            desc.setFailureCode("UNKNOWN");
            desc.setFailureMessage(e.getMessage());
            desc.setEndTime(epochSeconds(clock.instant()));
            if (exportStore != null) {
                exportStore.put(exportArn, desc);
            }
        }
    }

    private byte[] buildGzipExportData(List<JsonNode> items, boolean ion, boolean incremental) throws IOException {
        // AWS writes a character above U+FFFF as UTF-8, where Jackson writes two escapes by default.
        ObjectWriter lineWriter = objectMapper.writer().with(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            for (JsonNode item : items) {
                if (ion) {
                    String line = incremental ? DynamoDbIonText.recordLine(item) : DynamoDbIonText.exportLine(item);
                    gzip.write(line.getBytes(StandardCharsets.UTF_8));
                } else if (incremental) {
                    gzip.write(lineWriter.writeValueAsBytes(item));
                } else {
                    ObjectNode line = objectMapper.createObjectNode();
                    line.set("Item", item);
                    byte[] lineBytes = lineWriter.writeValueAsBytes(line);
                    gzip.write(lineBytes);
                }
                gzip.write('\n');
            }
        }
        return baos.toByteArray();
    }

    private static final DateTimeFormatter MANIFEST_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** AWS names a data file with 26 lower-case base32 characters. */
    private static String exportFileName() {
        UUID uuid = UUID.randomUUID();
        byte[] bytes = ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits()).array();
        return Totp.base32Encode(bytes).toLowerCase(Locale.ROOT);
    }

    /** AWS uploads every export file in one part, so each ETag ends in "-1". */
    private String writeExportFile(String bucket, String key, byte[] data) {
        String uploadId = s3Service.initiateMultipartUpload(bucket, key, "application/octet-stream").getUploadId();
        try {
            s3Service.uploadPart(bucket, key, uploadId, 1, data);
            String etag = s3Service.completeMultipartUpload(bucket, key, uploadId, List.of(1), null, null).getETag();
            return etag.substring(1, etag.length() - 1);
        } catch (RuntimeException e) {
            try {
                s3Service.abortMultipartUpload(bucket, key, uploadId);
            } catch (RuntimeException abortFailure) {
                LOG.warnv(abortFailure, "Could not abort the export upload of {0}/{1}", bucket, key);
            }
            throw e;
        }
    }

    /** AWS writes the base64 MD5 of each manifest next to it. */
    private void writeExportManifest(String bucket, String key, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        writeExportFile(bucket, key, bytes);
        writeExportFile(bucket, key.substring(0, key.length() - ".json".length()) + ".md5",
                Base64.getEncoder().encodeToString(Digests.md5(bytes)).getBytes(StandardCharsets.UTF_8));
    }

    private String manifestSummary(ExportDescription desc, String manifestFilesKey) {
        IncrementalExportSpecification incremental = desc.getIncrementalExportSpecification();
        ObjectNode root = objectMapper.createObjectNode();
        root.put("version", incremental != null ? "2023-08-01" : "2020-06-30");
        root.put("exportArn", desc.getExportArn());
        root.put("startTime", MANIFEST_TIME.format(instantOf(desc.getStartTime())));
        root.put("endTime", MANIFEST_TIME.format(instantOf(desc.getEndTime())));
        root.put("tableArn", desc.getTableArn());
        root.put("tableId", desc.getTableId());
        if (incremental != null) {
            root.put("exportFromTime", MANIFEST_TIME.format(instantOf(incremental.getExportFromTime())));
            root.put("exportToTime", MANIFEST_TIME.format(instantOf(incremental.getExportToTime())));
        } else {
            root.put("exportTime", MANIFEST_TIME.format(instantOf(desc.getExportTime())));
        }
        root.put("s3Bucket", desc.getS3Bucket());
        root.put("s3Prefix", desc.getS3Prefix());
        root.put("s3SseAlgorithm", desc.getS3SseAlgorithm());
        root.put("s3SseKmsKeyId", desc.getS3SseKmsKeyId());
        root.put("manifestFilesS3Key", manifestFilesKey);
        root.put("billedSizeBytes", desc.getBilledSizeBytes());
        root.put("itemCount", desc.getItemCount());
        root.put("outputFormat", desc.getExportFormat());
        if (incremental != null) {
            root.put("outputView", incremental.getExportViewType());
            root.put("exportType", desc.getExportType());
        }
        return objectMapper.writeValueAsString(root);
    }

    private static void checkIncrementalExportPeriod(Instant from, Instant to, Instant creationSecond, Instant now) {
        if (from.isBefore(creationSecond)) {
            throw new AwsException("InvalidExportTimeException",
                    "Incremental export period from time cannot be less than the table creation time : " + from, 400);
        }
        if (to.isAfter(now)) {
            throw new AwsException("InvalidExportTimeException",
                    "Incremental export period to time cannot be greater than the current time : " + to, 400);
        }
        if (!from.isBefore(to)) {
            throw new AwsException("InvalidExportTimeException",
                    "Incremental export period from time should not be greater or equal to incremental export period to time",
                    400);
        }
        if (Duration.between(from, to).compareTo(MIN_INCREMENTAL_EXPORT_PERIOD) < 0) {
            throw new AwsException("InvalidExportTimeException",
                    "Difference between export period from time and export period to time is less than 15 minutes", 400);
        }
        // AWS takes 24 h + 1 ms but not 24 h + 1 s.
        if (Duration.between(from, to).toSeconds() > MAX_INCREMENTAL_EXPORT_PERIOD.toSeconds()) {
            throw new AwsException("InvalidExportTimeException",
                    "Difference between export period from time and export period to time is greater than 24 hours", 400);
        }
    }

    private static AwsException invalidExportRequest(String message) {
        return new AwsException("ValidationException", "Invalid Request: " + message, 400);
    }

    public ExportDescription describeExport(String exportArn) {
        if (exportStore == null) {
            throw new AwsException("ExportNotFoundException",
                    "Export not found: " + exportArn, 400);
        }
        return exportStore.get(exportArn)
                .filter(d -> inRequestRegion(d.getExportArn()))
                .orElseThrow(() -> new AwsException("ExportNotFoundException",
                        "Export not found: " + exportArn, 400));
    }

    /** Export and import jobs are stored by ARN for every region; a request sees only its own region's. */
    private boolean inRequestRegion(String jobArn) {
        if (jobArn == null || !AwsArnUtils.isArn(jobArn)) {
            return true;
        }
        return AwsArnUtils.parse(jobArn).region().equals(regionResolver.getRegion());
    }

    public record ListExportsResult(List<ExportSummary> exportSummaries, String nextToken) {}

    public ListExportsResult listExports(String tableArn, Integer maxResults, String nextToken) {
        if (exportStore == null) {
            return new ListExportsResult(List.of(), null);
        }
        List<ExportDescription> all = exportStore.scan(k -> true).stream()
                .filter(d -> inRequestRegion(d.getExportArn()))
                .filter(d -> tableArn == null || tableArn.equals(d.getTableArn()))
                .toList();
        requirePageSize(maxResults, "maxResults");
        Page<ExportDescription> page = pageByArn(all, ExportDescription::getExportArn, maxResults, nextToken);
        return new ListExportsResult(page.items().stream().map(ExportSummary::new).toList(), page.nextToken());
    }

    private record Page<T>(List<T> items, String nextToken) {}

    private static final int MAX_JOB_PAGE_SIZE = 25;

    private static void requirePageSize(Integer pageSize, String field) {
        if (pageSize == null) {
            return;
        }
        if (pageSize < 1) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + pageSize + "' at '" + field
                    + "' failed to satisfy constraint: Member must have value greater than or equal to 1");
        }
        if (MAX_JOB_PAGE_SIZE < pageSize) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + pageSize + "' at '" + field
                    + "' failed to satisfy constraint: Member must have value less than or equal to "
                    + MAX_JOB_PAGE_SIZE);
        }
    }

    private static <T> Page<T> pageByArn(List<T> all, Function<T, String> arnOf, Integer pageSize, String nextToken) {
        int limit = pageSize != null ? pageSize : MAX_JOB_PAGE_SIZE;
        List<T> sorted = all.stream().sorted(Comparator.comparing(arnOf).reversed()).toList();
        int startIdx = 0;
        if (nextToken != null) {
            for (int i = 0; i < sorted.size(); i++) {
                if (nextToken.equals(arnOf.apply(sorted.get(i)))) {
                    startIdx = i + 1;
                    break;
                }
            }
        }
        int end = Math.min(startIdx + limit, sorted.size());
        String newNextToken = end < sorted.size() ? arnOf.apply(sorted.get(end - 1)) : null;
        return new Page<>(sorted.subList(startIdx, end), newNextToken);
    }

    private static String newJobId() {
        return System.currentTimeMillis() + "-" + UUID.randomUUID().toString().replace("-", "");
    }

    // --- Backup Operations ---

    // The live table object is shared and later mutated in place, so a backup keeps its own copy.
    private static final ObjectMapper SNAPSHOT_MAPPER = JacksonConfig.jsonMapper();

    private static final int DEFAULT_RECOVERY_PERIOD_DAYS = 35;
    private static final int SYSTEM_BACKUP_RETENTION_DAYS = 35;

    private static final Comparator<TableBackup> BACKUP_ORDER = Comparator
            .comparing(TableBackup::getCreationDateTime)
            .thenComparing(TableBackup::getBackupArn);

    public record ListBackupsResult(List<TableBackup> backups, String lastEvaluatedBackupArn) {}

    public TableBackup createBackup(String tableName, String backupName, String region) {
        String canonicalTableName = canonicalTableName(region, tableName);
        String storageKey = regionKey(region, canonicalTableName);
        TableDefinition table = tableStore.get(storageKey)
                .filter(t -> !isHiddenFromCalls(t))
                .orElseThrow(() -> new AwsException("TableNotFoundException",
                        "Table not found: " + canonicalTableName, 400));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        TableBackup backup = backupOf(storageKey, table, DynamoDbBackupArns.mint(table.getTableArn(), now), now);
        backup.setBackupName(backupName);
        backup.setBackupType("USER");
        backup.setRegion(region);
        backupStore.put(backup.getBackupArn(), backup);
        LOG.infov("Created backup {0} of table {1}", backup.getBackupArn(), canonicalTableName);
        return backup;
    }

    /** AWS keeps the backup it takes of a deleted table with point-in-time recovery for 35 days. */
    private void createSystemBackup(String storageKey, TableDefinition table, String region) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        TableBackup backup = backupOf(storageKey, table, DynamoDbBackupArns.mintSystem(table.getTableArn(), now), now);
        backup.setBackupName(table.getTableName() + "$DeletedTableBackup");
        backup.setBackupType("SYSTEM");
        backup.setExpiryDateTime(now.plus(Duration.ofDays(SYSTEM_BACKUP_RETENTION_DAYS)));
        backup.setRegion(region);
        backupStore.put(backup.getBackupArn(), backup);
        LOG.infov("Created system backup {0} of deleted table {1}", backup.getBackupArn(), table.getTableName());
    }

    private TableBackup backupOf(String storageKey, TableDefinition table, String backupArn, Instant now) {
        ConcurrentSkipListMap<String, JsonNode> items = itemsByTable.get(scopedItemsKey(storageKey));
        List<JsonNode> snapshot = new ArrayList<>();
        if (items != null) {
            items.values().forEach(item -> snapshot.add(item.deepCopy()));
        }
        TableDefinition source = snapshotOf(table);
        source.setItemCount(snapshot.size());

        TableBackup backup = new TableBackup();
        backup.setBackupArn(backupArn);
        backup.setCreationDateTime(now);
        backup.setSizeBytes(source.getTableSizeBytes());
        backup.setTable(source);
        backup.setItems(snapshot);
        return backup;
    }

    /** AWS checks the account of a backup ARN before the rest of it. */
    DynamoDbBackupArns.BackupArn requireOwnBackupArn(String backupArn) {
        DynamoDbTableNames.requireSameAccount(DynamoDbBackupArns.split(backupArn).accountId(),
                regionResolver.getAccountId());
        return DynamoDbBackupArns.parse(backupArn);
    }

    public TableBackup describeBackup(String backupArn, String region) {
        if (!isValid(requireOwnBackupArn(backupArn))) {
            throw invalidBackupArnValue();
        }
        return backupStore.get(backupArn)
                .filter(backup -> backup.getRegion().equals(region))
                .filter(this::isUnexpired)
                .orElseThrow(() -> new AwsException("BackupNotFoundException",
                        "Backup not found: " + backupArn, 400));
    }

    private boolean isValid(DynamoDbBackupArns.BackupArn arn) {
        String region = arn.region();
        return (AwsRegions.isRegionId(region) || unknownRegionsAllowed && !region.isEmpty())
                && arn.isValid(regionResolver.partitionForRegion(region));
    }

    /** AWS fails with an internal error for a backup of another partition, after it checks the target. */
    public TableBackup restoreSourceBackup(DynamoDbBackupArns.BackupArn arn, String targetTableName, String region) {
        if (isValid(arn) && !arn.partition().equals(regionResolver.partitionForRegion(region))) {
            requireRestoreTarget(targetTableName, region);
            throw new AwsException("InternalServerError", "Internal server error", 500);
        }
        return describeBackup(arn.arn(), arn.region());
    }

    public TableBackup deleteBackup(String backupArn, String region) {
        TableBackup backup = describeBackup(backupArn, region);
        if ("SYSTEM".equals(backup.getBackupType())) {
            throw new AwsException("ValidationException", "Invalid Request: User is not allowed to delete the "
                    + "system backup with arn " + backupArn + ". It will automatically expire on "
                    + backup.getExpiryDateTime(), 400);
        }
        backupStore.delete(backupArn);
        LOG.infov("Deleted backup {0}", backupArn);
        return backup;
    }

    /**
     * Backups in creation order. AWS resumes after the position an ExclusiveStartBackupArn names,
     * even when no such backup exists, so the position comes from the ARN itself.
     */
    public ListBackupsResult listBackups(String tableName, Integer limit, Instant lowerBound, Instant upperBound,
                                         String exclusiveStartBackupArn, String backupType, String region) {
        DynamoDbBackupArns.BackupArn start = exclusiveStartBackupArn != null
                ? exclusiveStart(exclusiveStartBackupArn, tableName, region) : null;
        Set<String> types = "ALL".equals(backupType) ? Set.of("USER", "SYSTEM") : Set.of(backupType);
        List<TableBackup> matching = backupStore.scan(key -> true).stream()
                .filter(backup -> backup.getRegion().equals(region))
                .filter(this::isUnexpired)
                .filter(backup -> tableName == null || tableName.equals(backup.getTable().getTableName()))
                .filter(backup -> types.contains(backup.getBackupType()))
                .filter(backup -> lowerBound == null || !backup.getCreationDateTime().isBefore(lowerBound))
                .filter(backup -> upperBound == null || backup.getCreationDateTime().isBefore(upperBound))
                .filter(backup -> start == null || isAfter(backup, start))
                .sorted(BACKUP_ORDER)
                .toList();
        if (limit == null || matching.size() <= limit) {
            return new ListBackupsResult(matching, null);
        }
        List<TableBackup> page = matching.subList(0, limit);
        return new ListBackupsResult(page, page.getLast().getBackupArn());
    }

    static TableDefinition snapshotOf(TableDefinition table) {
        return SNAPSHOT_MAPPER.convertValue(table, TableDefinition.class);
    }

    void requireRestoreTarget(String tableName, String region) {
        tableStore.get(regionKey(region, tableName)).ifPresent(table -> {
            if ("CREATING".equals(table.getTableStatus())) {
                throw new AwsException("TableInUseException",
                        "Table is in the process of being created: " + tableName, 400);
            }
            throw new AwsException("TableAlreadyExistsException", "Table already exists: " + tableName, 400);
        });
    }

    /** Loads the restored items into the table a restore created and makes it ACTIVE. */
    public void finishRestore(String tableName, List<JsonNode> items, String region) {
        String storageKey = regionKey(region, tableName);
        TableDefinition table = tableStore.get(storageKey)
                .orElseThrow(() -> resourceNotFoundException(tableName));
        ConcurrentSkipListMap<String, JsonNode> restored = new ConcurrentSkipListMap<>();
        for (JsonNode item : items) {
            restored.put(buildItemKey(table, item), item.deepCopy());
        }
        itemsByTable.put(scopedItemsKey(storageKey), restored);
        persistItems(storageKey);
        activateTable(tableName, region);
        LOG.infov("Restored {0} items into table {1}", items.size(), tableName);
    }

    private void deleteExpiredBackups() {
        if (backupStore instanceof AccountAwareStorageBackend<TableBackup> aware) {
            aware.deleteAllAccountsMatching(backup -> !isUnexpired(backup));
            return;
        }
        for (String backupArn : new ArrayList<>(backupStore.keys())) {
            backupStore.get(backupArn).filter(backup -> !isUnexpired(backup))
                    .ifPresent(backup -> backupStore.delete(backupArn));
        }
    }

    private boolean isUnexpired(TableBackup backup) {
        return backup.getExpiryDateTime() == null || clock.instant().isBefore(backup.getExpiryDateTime());
    }

    private DynamoDbBackupArns.BackupArn exclusiveStart(String exclusiveStartBackupArn, String tableName,
                                                        String region) {
        DynamoDbBackupArns.BackupArn start = DynamoDbBackupArns.parse(exclusiveStartBackupArn);
        if (!isValid(start)) {
            throw invalidExclusiveStart("is not a valid backup arn");
        }
        if (!start.region().equals(region)) {
            throw invalidExclusiveStart("does not match the region");
        }
        if (!start.accountId().equals(regionResolver.getAccountId())) {
            throw invalidExclusiveStart("does not match the account");
        }
        if (tableName != null && !tableName.equals(start.tableName())) {
            throw invalidExclusiveStart("does not match the table name predicate");
        }
        return start;
    }

    private static AwsException invalidExclusiveStart(String problem) {
        return new AwsException("ValidationException",
                "Invalid Request: The supplied ExclusiveStartBackupArn " + problem, 400);
    }

    private static AwsException invalidBackupArnValue() {
        return new AwsException("ValidationException", "Invalid Request: BackupArn is not valid", 400);
    }

    private static boolean isAfter(TableBackup backup, DynamoDbBackupArns.BackupArn start) {
        int byTime = Long.compare(backup.getCreationDateTime().toEpochMilli(), start.creationMillis());
        return 0 < byTime || (byTime == 0 && 0 < backup.getBackupArn().compareTo(start.arn()));
    }

    // --- Import Operations ---

    /**
     * Checks an ImportTable request before the target table exists, so a rejected request
     * leaves nothing behind. Returns the import already started with the same ClientToken,
     * or null when this is a new import.
     */
    static void validateBillingMode(JsonNode request, String memberPrefix) {
        JsonNode billingMode = request.path("BillingMode");
        if (billingMode.isString() && !BILLING_MODES.contains(JsonNodes.asText(billingMode))) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(
                    JsonNodes.asText(billingMode), memberPrefix + "billingMode", BILLING_MODES));
        }
    }

    static AwsException missingGsi(String indexName, String tableName) {
        return new AwsException("ResourceNotFoundException",
                "Requested resource not found: Index " + indexName + " for table " + tableName, 400);
    }

    public ImportTableDescription validateImportRequest(JsonNode request) {
        if (JsonNodes.asText(request.path("S3BucketSource").path("S3Bucket"), "").isBlank()) {
            throw new AwsException("ValidationException", "S3BucketSource.S3Bucket is required", 400);
        }
        String inputFormat = JsonNodes.asText(request.path("InputFormat"), "");
        switch (inputFormat) {
            case "DYNAMODB_JSON" -> { }
            case "" -> throw new AwsException("ValidationException", "InputFormat is required", 400);
            case "CSV", "ION" -> throw new AwsException("ValidationException",
                    "Unsupported InputFormat: " + inputFormat + ". Floci imports DYNAMODB_JSON only", 400);
            default -> throw SmithyValidationErrors.validationException(
                    "Value '" + inputFormat
                    + "' at 'inputFormat' failed to satisfy constraint: Member must satisfy enum value set: [ION, CSV, DYNAMODB_JSON]");
        }
        String compression = JsonNodes.asText(request.path("InputCompressionType"), "NONE");
        switch (compression) {
            case "NONE", "GZIP" -> { }
            case "ZSTD" -> throw new AwsException("ValidationException",
                    "Unsupported InputCompressionType: ZSTD. Floci accepts NONE or GZIP", 400);
            default -> throw SmithyValidationErrors.validationException(
                    "Value '" + compression
                    + "' at 'inputCompressionType' failed to satisfy constraint: Member must satisfy enum value set: [GZIP, ZSTD, NONE]");
        }
        DynamoDbTableNames.requireShortName(JsonNodes.asText(request.path("TableCreationParameters").path("TableName"), null));
        validateBillingMode(request.path("TableCreationParameters"), "tableCreationParameters.");
        String clientToken = JsonNodes.asText(request.path("ClientToken"), null);
        if (clientToken != null && clientToken.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.lengthTooShort("clientToken", clientToken, 1));
        }
        if (clientToken == null || importStore == null) {
            return null;
        }
        ImportTableDescription existing = importStore.scan(k -> true).stream()
                .filter(d -> inRequestRegion(d.getImportArn()))
                .filter(d -> clientToken.equals(d.getClientToken()))
                .findFirst()
                .orElse(null);
        if (existing != null && !sameImportParameters(existing, request)) {
            throw new AwsException("ImportConflictException",
                    "There was a conflict when importing from the specified S3 source. This can occur when "
                    + "the current import conflicts with a previous import request that had the same client token.", 400);
        }
        return existing;
    }

    private static boolean sameImportParameters(ImportTableDescription existing, JsonNode request) {
        JsonNode options = request.hasNonNull("InputFormatOptions") ? request.get("InputFormatOptions") : null;
        return Objects.equals(existing.getS3BucketSource(), request.get("S3BucketSource"))
                && Objects.equals(existing.getInputFormat(), JsonNodes.asText(request.path("InputFormat")))
                && Objects.equals(existing.getInputFormatOptions(), options)
                && Objects.equals(existing.getInputCompressionType(), JsonNodes.asText(request.path("InputCompressionType"), "NONE"))
                && Objects.equals(existing.getTableCreationParameters(), request.get("TableCreationParameters"));
    }

    public ImportTableDescription startImport(JsonNode request, TableDefinition table, String region) {
        String tableName = table.getTableName();
        String accountId = regionResolver.getAccountId();
        String importArn = regionResolver.buildArn("dynamodb", region, accountId,
                "table/" + tableName + "/import/" + newJobId());

        ImportTableDescription desc = new ImportTableDescription();
        desc.setImportArn(importArn);
        desc.setImportStatus("IN_PROGRESS");
        desc.setTableArn(table.getTableArn());
        desc.setTableId(table.getTableId());
        desc.setClientToken(JsonNodes.asText(request.path("ClientToken"), null));
        desc.setS3BucketSource(request.get("S3BucketSource"));
        desc.setInputFormat(JsonNodes.asText(request.path("InputFormat")));
        if (request.hasNonNull("InputFormatOptions")) {
            desc.setInputFormatOptions(request.get("InputFormatOptions"));
        }
        desc.setInputCompressionType(JsonNodes.asText(request.path("InputCompressionType"), "NONE"));
        desc.setTableCreationParameters(request.get("TableCreationParameters"));
        desc.setCloudWatchLogGroupArn(regionResolver.buildArn("logs", region, accountId,
                "log-group:/aws-dynamodb/imports:*"));
        desc.setStartTime(Instant.now().getEpochSecond());
        if (importStore != null) {
            importStore.put(importArn, desc);
        }

        // The worker gets its own copy so the object serialized into this response never
        // changes underneath the handler, and the request account so its writes land there.
        ImportTableDescription worker = objectMapper.convertValue(desc, ImportTableDescription.class);
        Thread.ofVirtual().start(() -> RequestScopes.runAs(accountId, () -> runImport(worker, tableName, region)));
        return desc;
    }

    void runImport(ImportTableDescription desc, String tableName, String region) {
        JsonNode source = desc.getS3BucketSource();
        String bucket = JsonNodes.asText(source.path("S3Bucket"));
        String prefix = JsonNodes.asText(source.path("S3KeyPrefix"), "");
        String bucketOwner = JsonNodes.asText(source.path("S3BucketOwner"), null);
        DynamoDbS3InputReader s3Input = new DynamoDbS3InputReader(s3Service);
        try {
            List<S3Object> objects = s3Input.list(bucket, prefix, bucketOwner, regionResolver.getAccountId());
            if (objects.isEmpty()) {
                failImport(desc, "S3NoSuchKey", "No objects found under s3://" + bucket + "/" + prefix);
            } else {
                for (S3Object object : objects) {
                    try {
                        importObject(desc, tableName, region, s3Input, bucket, object.getKey());
                    } catch (IOException | RuntimeException e) {
                        desc.setErrorCount(desc.getErrorCount() + 1);
                        LOG.warnv("Import {0} skipped object {1}: {2}", desc.getImportArn(), object.getKey(), e.getMessage());
                    }
                }
                desc.setImportStatus("COMPLETED");
            }
        } catch (AwsException e) {
            Optional<DynamoDbS3InputReader.Failure> failure = DynamoDbS3InputReader.bucketFailure(e, bucket);
            if (failure.isPresent()) {
                failImport(desc, failure.get().code(), failure.get().message());
            } else {
                LOG.errorv(e, "Import failed: {0}", desc.getImportArn());
                failImport(desc, "S3" + e.getErrorCode(), e.getMessage());
            }
        } catch (Exception e) {
            LOG.errorv(e, "Import failed: {0}", desc.getImportArn());
            failImport(desc, "UNKNOWN", e.getMessage());
        }
        persistItems(regionKey(region, tableName));
        desc.setEndTime(Instant.now().getEpochSecond());
        activateTable(tableName, region);
        if (importStore != null) {
            importStore.put(desc.getImportArn(), desc);
        }
        LOG.infov("Import {0} {1}: imported={2}, errors={3}", desc.getImportArn(),
                desc.getImportStatus(), desc.getImportedItemCount(), desc.getErrorCount());
    }

    private void importObject(ImportTableDescription desc, String tableName, String region,
                              DynamoDbS3InputReader s3Input, String bucket, String key) throws IOException {
        try (DynamoDbS3InputReader.ObjectLines lines = s3Input.open(bucket, key,
                "GZIP".equals(desc.getInputCompressionType()))) {
            desc.setProcessedSizeBytes(desc.getProcessedSizeBytes() + lines.object().getSize());
            while (true) {
                String line;
                try {
                    line = lines.next();
                } catch (CharacterCodingException e) {
                    // A line that is not UTF-8 is skipped like any other line that is not an item.
                    desc.setProcessedItemCount(desc.getProcessedItemCount() + 1);
                    desc.setErrorCount(desc.getErrorCount() + 1);
                    LOG.debugv("Import {0} skipped a line of {1}: {2}", desc.getImportArn(), key, e.getMessage());
                    continue;
                }
                if (line == null) {
                    break;
                }
                if (line.isBlank()) {
                    continue;
                }
                desc.setProcessedItemCount(desc.getProcessedItemCount() + 1);
                try {
                    JsonNode item = objectMapper.readTree(line).path("Item");
                    if (!item.isObject()) {
                        throw new IOException("line has no Item object");
                    }
                    putItemInternal(tableName, item, null, null, null, region, "NONE", false, event -> { });
                    desc.setImportedItemCount(desc.getImportedItemCount() + 1);
                } catch ( IOException | RuntimeException e) {
                    desc.setErrorCount(desc.getErrorCount() + 1);
                    LOG.debugv("Import {0} skipped a line of {1}: {2}", desc.getImportArn(), key, e.getMessage());
                }
            }
        }
    }

    private static void requireNotCreatingOrDeleting(TableDefinition table) {
        if ("CREATING".equals(table.getTableStatus())) {
            throw new AwsException("ResourceInUseException",
                    RESOURCE_IN_USE + "Table is being created: "
                    + table.getTableName(), 400);
        }
        if ("DELETING".equals(table.getTableStatus())) {
            throw new AwsException("ResourceInUseException",
                    RESOURCE_IN_USE + "Table is being deleted: "
                    + table.getTableName(), 400);
        }
    }

    private static void failImport(ImportTableDescription desc, String code, String message) {
        desc.setImportStatus("FAILED");
        desc.setFailureCode(code);
        desc.setFailureMessage(message);
    }

    private void activateTable(String tableName, String region) {
        String storageKey = regionKey(region, tableName);
        synchronized (tableLock(storageKey)) {
            tableStore.get(storageKey).ifPresent(table -> {
                if ("CREATING".equals(table.getTableStatus())) {
                    table.setTableStatus("ACTIVE");
                    tableStore.put(storageKey, table);
                }
            });
        }
    }

    /**
     * A job interrupted by a restart would otherwise stay IN_PROGRESS forever, since no
     * worker survives the process. An import also leaves its table stuck in CREATING.
     */
    private void recoverInterruptedJobs() {
        long now = Instant.now().getEpochSecond();
        if (exportStore instanceof AccountAwareStorageBackend<ExportDescription> exports) {
            for (AccountAwareStorageBackend.AccountEntry<ExportDescription> entry : exports.scanAllAccountEntries(k -> true)) {
                ExportDescription desc = entry.value();
                if (!"IN_PROGRESS".equals(desc.getExportStatus())) {
                    continue;
                }
                desc.setExportStatus("FAILED");
                desc.setFailureCode("InterruptedByRestart");
                desc.setFailureMessage("The emulator restarted before the export finished");
                desc.setEndTime(BigDecimal.valueOf(now));
                exports.putForAccount(entry.accountId(), entry.key(), desc);
            }
        }
        if (importStore instanceof AccountAwareStorageBackend<ImportTableDescription> imports) {
            for (AccountAwareStorageBackend.AccountEntry<ImportTableDescription> entry : imports.scanAllAccountEntries(k -> true)) {
                ImportTableDescription desc = entry.value();
                if (!"IN_PROGRESS".equals(desc.getImportStatus())) {
                    continue;
                }
                failImport(desc, "InterruptedByRestart", "The emulator restarted before the import finished");
                desc.setEndTime(now);
                imports.putForAccount(entry.accountId(), entry.key(), desc);
            }
        }
        if (tableStore instanceof AccountAwareStorageBackend<TableDefinition> tables) {
            for (AccountAwareStorageBackend.AccountEntry<TableDefinition> entry : tables.scanAllAccountEntries(k -> true)) {
                TableDefinition table = entry.value();
                boolean settledIndex = false;
                for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                    if (gsi.creating()) {
                        gsi.setIndexStatus(null);
                        gsi.setBackfilling(null);
                        settledIndex = true;
                    }
                }
                boolean settledIops = applyPendingThroughput(table);
                boolean interrupted = "CREATING".equals(table.getTableStatus())
                        || ("UPDATING".equals(table.getTableStatus()) && table.getVectorIndexes().stream()
                                .noneMatch(index -> "CREATING".equals(index.getIndexStatus())));
                if (interrupted || settledIndex || settledIops) {
                    if (interrupted) {
                        table.setTableStatus("ACTIVE");
                    }
                    tables.putForAccount(entry.accountId(), entry.key(), table);
                } else if ("DELETING".equals(table.getTableStatus())) {
                    String region = entry.key().substring(0, entry.key().indexOf("::"));
                    RequestScopes.runAs(entry.accountId(), () -> removeStoredTable(entry.key(), table, region));
                }
            }
        }
    }

    public ImportTableDescription describeImport(String importArn) {
        return Optional.ofNullable(importStore)
                .flatMap(store -> store.get(importArn))
                .filter(d -> inRequestRegion(d.getImportArn()))
                .orElseThrow(() -> new AwsException("ImportNotFoundException",
                        "The specified import was not found.", 400));
    }

    public record ListImportsResult(List<ImportSummary> importSummaryList, String nextToken) {}

    public ListImportsResult listImports(String tableArn, Integer pageSize, String nextToken) {
        if (importStore == null) {
            return new ListImportsResult(List.of(), null);
        }
        List<ImportTableDescription> all = importStore.scan(k -> true).stream()
                .filter(d -> inRequestRegion(d.getImportArn()))
                .filter(d -> tableArn == null || tableArn.equals(d.getTableArn()))
                .toList();
        requirePageSize(pageSize, "pageSize");
        Page<ImportTableDescription> page = pageByArn(all, ImportTableDescription::getImportArn, pageSize, nextToken);
        return new ListImportsResult(page.items().stream().map(ImportSummary::new).toList(), page.nextToken());
    }

    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (TableDefinition table : tableStore.scan(k -> true)) {
            if (table.getTableArn() == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(table.getTableArn());
            resources.add(new ExplorerResource(
                    table.getTableArn(), "dynamodb:table", "dynamodb",
                    parsed.region(), parsed.accountId(),
                    table.getCreationDateTime() != null ? table.getCreationDateTime() : Instant.now(),
                    table.getTags() != null ? table.getTags() : Map.of()));
        }
        return resources;
    }
}
