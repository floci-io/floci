package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The storage factory AWS services use. Each store comes from floci-core's
 * {@link io.floci.core.storage.StorageFactory}, which owns the files, the storage mode, the data directory and the
 * lifecycle, and whose {@code create} scoping wraps every store in an {@link AccountAwareStorageBackend}, so its keys
 * are namespaced by the account ID of the calling credential ({@code <account>/<key>}), with unprefixed keys from
 * before multi-account support migrated on read.
 *
 * <p>What only AWS has stays here, as backends this factory builds and brings under core's lifecycle with
 * {@link io.floci.core.storage.StorageFactory#register}: {@link WriteProfile#APPEND_HEAVY} stores journaled under
 * {@code persistent} mode, and {@link #createPartitioned partitioned} stores.
 *
 * <p>A file path names one store, and every caller of that path shares one account view of it.
 *
 * <p>{@link #purgeAccount} takes one account out of every store. Services open their stores on first use, so the
 * purged accounts are recorded and taken out of each store as it opens.
 */
@ApplicationScoped
public class StorageFactory {

    private static final Logger LOG = Logger.getLogger(StorageFactory.class);
    /** The directory of the {@link #createRegional} stores, one directory each. */
    static final String REGIONAL_DIRECTORY = "regional-v2";

    // Kept in Organizations' storage mode, so the record lives as long as the organization that closed the account.
    private static final String PURGED_ACCOUNTS_SERVICE = "organizations";
    private static final String PURGED_ACCOUNTS_FILE = "organizations-purged-accounts.json";
    private static final TypeReference<Map<String, String>> PURGED_ACCOUNTS_TYPE = new TypeReference<>() {};

    private final EmulatorConfig config;
    private final ServiceConfigAccess serviceConfigAccess;
    private final RegionalStorageDataset.ReceiptWriter regionalReceiptWriter;
    private final Map<String, AccountAwareStorageBackend<?>> namedStores = new HashMap<>();
    private List<RegionalStorageDataset.Mapping> regionalMappings;
    private final Map<String, RegionalStorageDataset<?>> regionalMemory = new HashMap<>();
    private final Instance<RequestContext> requestContextInstance;
    private final Map<StorageBackend<?, ?>, AccountAwareStorageBackend<?>> views = new IdentityHashMap<>();
    private final Set<AccountAwareStorageBackend<?>> accountStores = Collections.newSetFromMap(new IdentityHashMap<>());
    // Purged account to the time of its purge. Null until an account is purged or asked about, or until a store
    // opens while a file of the record exists: a factory that is never asked writes no such file.
    private volatile StorageBackend<String, String> purgedAccounts;
    private boolean purgedAccountsLookedFor;
    // Qualified here and below: floci-core's factory has this class's simple name.
    private io.floci.core.storage.StorageFactory base;

    @Inject
    public StorageFactory(io.floci.core.storage.StorageFactory base,
                          Instance<RequestContext> requestContextInstance, EmulatorConfig config) {
        this.regionalReceiptWriter = RegionalStorageDataset::publishReceipt;
        this.base = base;
        this.requestContextInstance = requestContextInstance;
        this.config = config;
        this.serviceConfigAccess = null;
    }

    /**
     * A factory over a core factory of its own, outside any request: every store uses the configured
     * default account unless a caller names one. The core factory is built on first use.
     */
    public StorageFactory(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        this(config, serviceConfigAccess, RegionalStorageDataset::publishReceipt);
    }

    StorageFactory(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess,
                   RegionalStorageDataset.ReceiptWriter regionalReceiptWriter) {
        this.regionalReceiptWriter = Objects.requireNonNull(regionalReceiptWriter);
        this.config = config;
        this.serviceConfigAccess = serviceConfigAccess;
        this.requestContextInstance = null;
    }

    /**
     * Create an account-aware storage backend for the given service.
     * All keys are automatically prefixed with the current account ID derived from
     * the request credential. Async workers should use the {@code *ForAccount} overloads
     * on {@link AccountAwareStorageBackend} with the account ID stored on the resource model.
     *
     * @param serviceName   the service name (ssm, sqs, s3, …)
     * @param fileName      the JSON file name for persistent storage
     * @param typeReference Jackson type reference for deserialization
     */
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
        return create(serviceName, fileName, typeReference, WriteProfile.DEFAULT);
    }

    /**
     * Create an account-aware storage backend for the given service with a write profile.
     * The profile only matters under {@code persistent} mode: an {@link WriteProfile#APPEND_HEAVY}
     * store is journaled to {@code <file>.wal} and its JSON file becomes the snapshot that
     * compaction rewrites, instead of the file being rewritten on every mutation. The first
     * {@code create()} for a path decides the profile; repeat calls reuse that backend.
     *
     * @param serviceName   the service name (ssm, sqs, s3, …)
     * @param fileName      the JSON file name for persistent storage
     * @param typeReference Jackson type reference for deserialization
     * @param profile       how the store is written
     */
    public synchronized <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                                 TypeReference<Map<String, V>> typeReference,
                                                                 WriteProfile profile) {
        io.floci.core.storage.StorageFactory factory = base();
        if (profile != WriteProfile.APPEND_HEAVY || !StorageSettings.PERSISTENT.equals(factory.mode(serviceName))) {
            // The create scoping makes every store an account store.
            return named(fileName, opened((AccountAwareStorageBackend<V>) factory.create(serviceName, fileName, typeReference)));
        }
        // The store file doubles as the WAL snapshot: a file written by the plain persistent backend is the
        // first snapshot, and after a clean shutdown the file is current again. Only the .wal file next to it
        // is new.
        Path filePath = factory.file(fileName);
        Path walFilePath = factory.walFile(fileName);
        WalStorage<String, V> wal = factory.register(filePath, () -> {
            WalStorage<String, V> created = new WalStorage<>(filePath, walFilePath, typeReference,
                    config.storage().wal().compactionIntervalMs(), WalDialect.AWS_CBOR);
            LOG.infov("Journaling {0} for service {1} to {2}; the store file is rewritten on the WAL compaction interval",
                    filePath, serviceName, walFilePath);
            return created;
        }, ignored -> {
            // The core factory stops a WAL itself.
        });
        return named(fileName, opened(accountView(wal)));
    }

    /**
     * The storage mode {@link #create} builds the stores of a service in: {@code memory}, {@code persistent},
     * {@code hybrid} or {@code wal}.
     */
    public String mode(String serviceName) {
        return base().mode(serviceName);
    }

    private <V> AccountAwareStorageBackend<V> named(String file, AccountAwareStorageBackend<V> store) {
        namedStores.put(file, store);
        return store;
    }

    /** Opens a versioned regional dataset, importing legacy ownership before any live view is returned. */
    public synchronized <V> AccountAwareStorageBackend<V> createRegional(String service, String file,
            TypeReference<Map<String, V>> type, WriteProfile profile, String defaultRegion) {
        String region = Objects.requireNonNull(defaultRegion == null ? config.defaultRegion() : defaultRegion,
                "The default Region is required for regional storage migration");
        io.floci.core.storage.StorageFactory factory = base();
        boolean durable = !StorageSettings.MEMORY.equals(factory.mode(service));
        String token = regionalToken(file);
        Path directory = factory.file(REGIONAL_DIRECTORY + "/" + token);
        if (!durable && regionalMemory.containsKey(file)) {
            @SuppressWarnings("unchecked")
            RegionalStorageDataset<V> existing = (RegionalStorageDataset<V>) regionalMemory.get(file);
            return opened(existing);
        }
        Supplier<RegionalStorageDataset<V>> opener = () -> {
            RegionalStorageDataset.Receipt prior = durable ? RegionalStorageDataset.readReceipt(directory) : null;
            RegionalStorageDataset.Format format = regionalFormat(service, profile);
            List<RegionalStorageDataset.Mapping> requested = mappings().stream()
                    .filter(mapping -> file.equals(mapping.file())).toList();
            RegionalStorageDataset.Plan plan = RegionalStorageDataset.plan(prior, format, region,
                    config.defaultAccountId(), requested);
            if (prior != null) {
                // Validate before core's normal load path, which can quarantine a corrupt JSON file.
                readGeneration(directory, prior, type);
            }
            Path snapshot = RegionalStorageDataset.snapshot(directory, plan.next());
            Path journal = RegionalStorageDataset.journal(directory, plan.next());
            StorageBackend<String, V> raw = durable ? regionalBackend(service, snapshot, journal, format, type)
                    : factory.createUnscoped(service, REGIONAL_DIRECTORY + "/" + token + "/memory.json", type);
            return new RegionalStorageDataset<>(raw, requestContextInstance, config.defaultAccountId(), directory,
                    plan, durable, () -> prior == null ? legacyRegionalEntries(service, file, type, profile)
                            : accountEntries(readGeneration(directory, prior, type)), regionalReceiptWriter);
        };
        // register locks the directory before metadata I/O; memory stores acquire no disk lock or receipt.
        RegionalStorageDataset<V> dataset;
        if (durable) {
            dataset = factory.register(directory, opener, RegionalStorageDataset::close);
        } else {
            dataset = opener.get();
            dataset.load();
            regionalMemory.put(file, dataset);
        }
        return opened(dataset);
    }

    /** In-memory regional implementation for factories that supply their own in-memory legacy backends. */
    protected static <V> AccountAwareStorageBackend<V> regionalInMemory(AccountAwareStorageBackend<V> legacy,
            Instance<RequestContext> context, String account, String defaultRegion) {
        RegionalStorageDataset.Plan plan = RegionalStorageDataset.plan(null, RegionalStorageDataset.Format.JSON,
                defaultRegion, account, List.of());
        RegionalStorageDataset<V> dataset = new RegionalStorageDataset<>(new InMemoryStorage<>(), context, account,
                // No account is purged in a provider-owned in-memory store, so every account is kept.
                Path.of("."), plan, false, () -> resolvedEntries(legacy, owner -> true),
                RegionalStorageDataset::publishReceipt);
        dataset.load();
        // Custom in-memory providers keep their injected backing store; no durable source is rewritten here.
        Map<String, Map<String, V>> accounts = new HashMap<>();
        for (AccountAwareStorageBackend.AccountEntry<V> entry : dataset.scanAllAccountEntries(key -> true)) {
            accounts.computeIfAbsent(entry.accountId(), ignored -> new HashMap<>()).put(entry.key(), entry.value());
        }
        legacy.clear();
        accounts.forEach((owner, values) -> legacy.applyIn(owner, StorageBatch.puts(values)));
        return legacy;
    }

    private RegionalStorageDataset.Format regionalFormat(String service, WriteProfile profile) {
        String mode = base().mode(service);
        if (StorageSettings.WAL.equals(mode)) {
            return RegionalStorageDataset.Format.WAL;
        }
        return StorageSettings.PERSISTENT.equals(mode) && profile == WriteProfile.APPEND_HEAVY
                ? RegionalStorageDataset.Format.APPEND : RegionalStorageDataset.Format.JSON;
    }

    private <V> StorageBackend<String, V> regionalBackend(String service, Path snapshot, Path journal,
            RegionalStorageDataset.Format format, TypeReference<Map<String, V>> type) {
        String mode = base().mode(service);
        if (StorageSettings.MEMORY.equals(mode)) {
            return new InMemoryStorage<>();
        }
        if (format != RegionalStorageDataset.Format.JSON) {
            return new WalStorage<>(snapshot, journal, type, config.storage().wal().compactionIntervalMs(),
                    WalDialect.AWS_CBOR);
        }
        return StorageSettings.HYBRID.equals(mode)
                ? new HybridStorage<>(snapshot, type, base().flushIntervalMs(service)) : new PersistentStorage<>(snapshot, type);
    }

    private List<RegionalStorageDataset.Mapping> mappings() {
        if (regionalMappings == null) {
            Optional<String> configured = config.storage().regionMigrationFile();
            if (configured.isEmpty()) {
                regionalMappings = List.of();
            } else {
                try {
                    List<RegionalStorageDataset.Mapping> read = List.copyOf(JacksonConfig.jsonMapper().readValue(
                            Files.readString(Path.of(configured.get())),
                            new TypeReference<List<RegionalStorageDataset.Mapping>>() {}));
                    if (new HashSet<>(read).size() != read.size()) {
                        throw new IllegalArgumentException("Duplicate regional storage migration mapping");
                    }
                    for (RegionalStorageDataset.Mapping mapping : read) {
                        requireStoredFile(mapping.file());
                    }
                    regionalMappings = read;
                } catch (IOException e) {
                    throw new UncheckedIOException("Cannot read regional storage migration mappings", e);
                }
            }
        }
        return regionalMappings;
    }

    /** A mapping whose file nothing ever stored is a typo or a wrong extension, never a no-op to skip. */
    private void requireStoredFile(String file) {
        io.floci.core.storage.StorageFactory factory = base();
        if (!namedStores.containsKey(file) && Stream.of(factory.file(file), factory.snapshotFile(file), factory.walFile(file),
                factory.file(REGIONAL_DIRECTORY + "/" + regionalToken(file))).noneMatch(Files::exists)) {
            throw new IllegalArgumentException("A regional storage migration mapping names no stored file: " + file);
        }
    }

    static String regionalToken(String file) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(file.getBytes(StandardCharsets.UTF_8));
    }

    /** The store file whose {@link #regionalToken} names a directory, or that name itself if none does. */
    static String regionalFile(String token) {
        try {
            return new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return token;
        }
    }

    @SuppressWarnings("unchecked")
    private <V> List<AccountAwareStorageBackend.AccountEntry<V>> legacyRegionalEntries(String service, String file,
            TypeReference<Map<String, V>> type, WriteProfile profile) {
        AccountAwareStorageBackend<V> existing = (AccountAwareStorageBackend<V>) namedStores.get(file);
        if (existing != null) {
            return resolvedEntries(existing, account -> !purgedDuringMigration(account));
        }
        if (StorageSettings.MEMORY.equals(base().mode(service))) {
            return List.of();
        }
        Path plain = base().file(file);
        Path snapshot = base().snapshotFile(file);
        Path journal = base().walFile(file);
        if (profile == WriteProfile.APPEND_HEAVY && Files.exists(journal) && !Files.exists(snapshot)) {
            return accountEntries(readWal(plain, journal, type));
        }
        boolean wal = Files.exists(snapshot) || Files.exists(journal);
        long walTime = Stream.of(snapshot, journal).filter(Files::exists).mapToLong(StorageFactory::lastModified)
                .max().orElse(Long.MIN_VALUE);
        return accountEntries(wal && (!Files.exists(plain) || walTime >= lastModified(plain))
                ? readWal(snapshot, journal, type) : readJson(plain, type));
    }

    private <V> List<AccountAwareStorageBackend.AccountEntry<V>> accountEntries(Map<String, V> values) {
        InMemoryStorage<String, V> raw = new InMemoryStorage<>();
        raw.putAll(values);
        AccountAwareStorageBackend<V> accounts = new AccountAwareStorageBackend<>(raw, null, config.defaultAccountId());
        return resolvedEntries(accounts, account -> !purgedDuringMigration(account));
    }

    /** Resolves account-prefixed entries before their pre-account shadows, without migrating either. */
    private static <V> List<AccountAwareStorageBackend.AccountEntry<V>> resolvedEntries(
            AccountAwareStorageBackend<V> store, Predicate<String> keepAccount) {
        return store.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> keepAccount.test(entry.accountId()))
                .map(entry -> new AccountAwareStorageBackend.AccountEntry<>(entry.accountId(), entry.key(),
                        AccountAwareStorageBackend.readInAccount(store, entry.accountId(), entry.key()).orElseThrow()))
                .toList();
    }

    private boolean purgedDuringMigration(String account) {
        StorageBackend<String, String> purged = purgedAccounts(false);
        return purged != null && purged.get(account).isPresent();
    }

    private static <V> Map<String, V> readGeneration(Path directory, RegionalStorageDataset.Receipt receipt,
                                                    TypeReference<Map<String, V>> type) {
        Path snapshot = RegionalStorageDataset.snapshot(directory, receipt);
        if (!Files.isRegularFile(snapshot)) {
            throw new IllegalStateException("A ready regional storage generation is missing: " + snapshot);
        }
        Map<String, V> contents = receipt.format() == RegionalStorageDataset.Format.JSON ? readJson(snapshot, type)
                : readWal(snapshot, RegionalStorageDataset.journal(directory, receipt), type);
        for (String rawKey : contents.keySet()) {
            String account = AwsAccountKeys.INSTANCE.scopeOf(rawKey).orElseThrow(() ->
                    new IllegalStateException("A versioned regional key has no account: " + rawKey));
            VersionedRegionKeys.INSTANCE.requireScope(rawKey.substring(AwsAccountKeys.INSTANCE.prefix(account).length()));
        }
        return contents;
    }

    private static <V> Map<String, V> readJson(Path path, TypeReference<Map<String, V>> type) {
        if (!Files.exists(path)) {
            return Map.of();
        }
        try {
            return Objects.requireNonNull(JacksonConfig.jsonMapper().readValue(Files.readString(path), type),
                    "Regional migration input must be an object");
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot read regional migration input " + path, e);
        }
    }

    private static <V> Map<String, V> readWal(Path snapshot, Path journal, TypeReference<Map<String, V>> type) {
        readJson(snapshot, type); // Validate first: a read-only core reader must not quarantine the source snapshot.
        return WalStorage.readContents(snapshot, journal, type, WalDialect.AWS_CBOR);
    }

    /**
     * Create a store whose entries belong to Floci rather than to an account: its keys carry no account, and
     * {@link #purgeAccount} leaves them. A reset clears it like any other store.
     */
    public <V> StorageBackend<String, V> createGlobal(String serviceName, String fileName,
                                                      TypeReference<Map<String, V>> typeReference) {
        return base().createGlobal(serviceName, fileName, typeReference);
    }

    /**
     * Create an account-aware store whose values are maps, persisted under a directory named
     * after {@code fileName} (without {@code .json}) as {@code shardCount} files per key, so a
     * change to one entry rewrites only the file of its shard. Writers that change one map entry at a time
     * use {@link AccountAwareStorageBackend#putEntry} and {@link AccountAwareStorageBackend#removeEntry}
     * when {@link AccountAwareStorageBackend#writesEntries()} is true.
     *
     * <p>{@code persistent} writes a shard's file on every change and {@code hybrid} writes dirty
     * shards on the flush interval. {@code wal} journals one record per changed entry and writes
     * dirty shards on the WAL compaction interval. {@code memory} keeps the store in memory. An
     * existing single-file store (a {@code wal}-mode snapshot and log included) is migrated into
     * the directory on first load.
     */
    public synchronized <E> AccountAwareStorageBackend<Map<String, E>> createPartitioned(
            String serviceName, String fileName, TypeReference<Map<String, Map<String, E>>> typeReference,
            Class<E> entryType, int shardCount) {
        return createPartitioned(serviceName, fileName, typeReference, entryType, UnaryOperator.identity(), shardCount);
    }

    /** @param loadedAs what to keep in memory of an entry that was read from a file */
    public synchronized <E> AccountAwareStorageBackend<Map<String, E>> createPartitioned(
            String serviceName, String fileName, TypeReference<Map<String, Map<String, E>>> typeReference,
            Class<E> entryType, UnaryOperator<E> loadedAs, int shardCount) {
        io.floci.core.storage.StorageFactory factory = base();
        String mode = factory.mode(serviceName);
        if (StorageSettings.MEMORY.equals(mode)) {
            return create(serviceName, fileName, typeReference);
        }
        Path basePath = factory.dataPath();
        Path directory = basePath.resolve(fileName.replace(".json", ""));
        PartitionedFileStorage<E> partitioned = factory.register(directory, () -> {
            PartitionedFileStorage.Mode writeMode;
            long interval;
            switch (mode) {
                case StorageSettings.PERSISTENT -> {
                    writeMode = PartitionedFileStorage.Mode.SYNC;
                    interval = 0;
                }
                case StorageSettings.HYBRID -> {
                    writeMode = PartitionedFileStorage.Mode.PERIODIC;
                    interval = factory.flushIntervalMs(serviceName);
                }
                case StorageSettings.WAL -> {
                    writeMode = PartitionedFileStorage.Mode.JOURNAL;
                    interval = config.storage().wal().compactionIntervalMs();
                }
                default -> throw new IllegalArgumentException("Unknown storage mode: " + mode);
            }
            PartitionedFileStorage<E> created = new PartitionedFileStorage<>(directory,
                    legacyStore(basePath, fileName, typeReference, entryType), entryType, loadedAs, shardCount, writeMode,
                    interval);
            LOG.infov("Storing {0} for service {1} in {2}, {3} file(s) per key", fileName, serviceName, directory,
                    shardCount);
            return created;
        }, PartitionedFileStorage::shutdown);
        return opened(accountView(partitioned));
    }

    /**
     * The single-file store to migrate into a partitioned store, whatever mode it last ran in:
     * the plain file a {@code persistent} or {@code hybrid} store writes, or the snapshot and log
     * of a {@link WalStorage}. When both exist, the one written last is the live one. Nothing is
     * folded or deleted here; the partitioned store renames the files once its migration lands.
     */
    private static <E> PartitionedFileStorage.LegacyStore<E> legacyStore(
            Path basePath, String fileName, TypeReference<Map<String, Map<String, E>>> typeReference,
            Class<E> entryType) {
        Path plainFile = basePath.resolve(fileName);
        Path snapshot = basePath.resolve(fileName.replace(".json", "-snapshot.json"));
        Path log = basePath.resolve(fileName.replace(".json", ".wal"));
        PartitionedFileStorage.LegacyStore<E> plain = PartitionedFileStorage.LegacyStore.jsonFile(plainFile, entryType);
        PartitionedFileStorage.LegacyStore<E> wal = new PartitionedFileStorage.LegacyStore<>() {
            @Override
            public List<Path> existingFiles() {
                return Stream.of(snapshot, log).filter(Files::exists).toList();
            }

            @Override
            public Map<String, Map<String, E>> read() {
                return WalStorage.readContents(snapshot, log, typeReference, WalDialect.AWS_CBOR);
            }
        };
        return new PartitionedFileStorage.LegacyStore<>() {
            private PartitionedFileStorage.LegacyStore<E> live() {
                List<Path> walFiles = wal.existingFiles();
                if (walFiles.isEmpty()) {
                    return plain;
                }
                if (!Files.exists(plainFile)) {
                    return wal;
                }
                return lastModified(plainFile) > walFiles.stream().mapToLong(StorageFactory::lastModified).max()
                        .orElse(Long.MIN_VALUE) ? plain : wal;
            }

            @Override
            public List<Path> existingFiles() {
                return live().existingFiles();
            }

            @Override
            public Map<String, Map<String, E>> read() throws IOException {
                return live().read();
            }
        };
    }

    private static long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the modification time of " + file, e);
        }
    }

    /** Load every store that has not been loaded yet; see the core factory. */
    public void loadAll() {
        io.floci.core.storage.StorageFactory factory = baseIfBuilt();
        if (factory != null) {
            factory.loadAll();
        }
    }

    /** Flush every store; see the core factory. */
    public void flushAll() {
        io.floci.core.storage.StorageFactory factory = baseIfBuilt();
        if (factory != null) {
            factory.flushAll();
        }
    }

    /** Clear every store; see the core factory. */
    public void clearAll() {
        io.floci.core.storage.StorageFactory factory = baseIfBuilt();
        if (factory != null) {
            factory.clearAll();
        }
    }

    /** Shut every store down; see the core factory. */
    public synchronized void shutdownAll() {
        io.floci.core.storage.StorageFactory factory = baseIfBuilt();
        if (factory != null) {
            factory.shutdownAll();
        }
        forgetStores();
    }

    /**
     * Release the data directory without a final flush, stopping workers and fencing their file writes; see
     * the core factory.
     */
    public synchronized void releaseDataDirectory() {
        io.floci.core.storage.StorageFactory factory = baseIfBuilt();
        if (factory != null) {
            factory.releaseDataDirectory();
        }
        forgetStores();
    }

    private void forgetStores() {
        regionalMemory.clear();
        namedStores.clear();
        accountStores.clear();
        purgedAccounts = null;
        purgedAccountsLookedFor = false;
    }

    /**
     * Deletes every entry {@code accountId} stores, in every store, and leaves the other accounts' entries. The
     * account is recorded before anything is deleted, so a store that is not open loses the entries as it opens, in
     * this run or after a restart, and a purge that a crash interrupts is finished the same way.
     */
    public void purgeAccount(String accountId) {
        List<AccountAwareStorageBackend<?>> openStores;
        synchronized (this) {
            StorageBackend<String, String> purged = purgedAccounts(true);
            if (purged.get(accountId).isEmpty()) {
                purged.put(accountId, Instant.now().toString());
                purged.checkpoint();
            }
            openStores = List.copyOf(accountStores);
        }
        // Not under this factory's lock: each store takes its own, and a store that opens meanwhile purges itself.
        Set<String> account = Set.of(accountId);
        for (AccountAwareStorageBackend<?> store : openStores) {
            store.purgeAccounts(account);
        }
        LOG.infov("Purged account {0} from {1} open store(s)", accountId, openStores.size());
    }

    /** Whether {@link #purgeAccount} has purged the account. It stays so until a reset, which clears the record. */
    public boolean isPurged(String accountId) {
        StorageBackend<String, String> purged = purgedAccounts;
        return (purged != null ? purged : purgedAccounts(true)).get(accountId).isPresent();
    }

    /** Tracks an account store. One seen for the first time loses the purged accounts before it is handed out. */
    private <V> AccountAwareStorageBackend<V> opened(AccountAwareStorageBackend<V> store) {
        if (!accountStores.contains(store)) {
            StorageBackend<String, String> purged = purgedAccounts(false);
            if (purged != null && !purged.isEmpty()) {
                store.purgeAccounts(purged.keys());
            }
            accountStores.add(store);
        }
        return store;
    }

    /** The record of purged accounts, opened if {@code create} is set or a file of it exists; null otherwise. */
    private synchronized StorageBackend<String, String> purgedAccounts(boolean create) {
        if (purgedAccounts == null && (create || !purgedAccountsLookedFor)) {
            io.floci.core.storage.StorageFactory factory = base();
            if (create || Stream.of(factory.file(PURGED_ACCOUNTS_FILE), factory.snapshotFile(PURGED_ACCOUNTS_FILE),
                    factory.walFile(PURGED_ACCOUNTS_FILE)).anyMatch(Files::exists)) {
                purgedAccounts = factory.createGlobal(PURGED_ACCOUNTS_SERVICE, PURGED_ACCOUNTS_FILE,
                        PURGED_ACCOUNTS_TYPE);
            }
            purgedAccountsLookedFor = true;
        }
        return purgedAccounts;
    }

    /** The core factory, built from this factory's configuration on first use when none was injected. */
    private synchronized io.floci.core.storage.StorageFactory base() {
        if (base == null) {
            base = StorageFactoryProducer.accountScoped(
                    new EmulatorStorageSettings(config, serviceConfigAccess), null, config.defaultAccountId());
        }
        return base;
    }

    /** The core factory, or null when it was never built (no store was ever created). */
    private synchronized io.floci.core.storage.StorageFactory baseIfBuilt() {
        return base;
    }

    private synchronized <V> AccountAwareStorageBackend<V> accountView(StorageBackend<String, V> store) {
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<V> view = (AccountAwareStorageBackend<V>) views.computeIfAbsent(store,
                ignored -> new AccountAwareStorageBackend<>(store, requestContextInstance, config.defaultAccountId()));
        return view;
    }
}
