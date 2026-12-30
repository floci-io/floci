package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.WalStorage;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Factory-owned v2 dataset; a generation is exposed only after its durable receipt is published. */
final class RegionalStorageDataset<V> extends AccountAwareStorageBackend<V> {

    private static final Logger LOG = Logger.getLogger(RegionalStorageDataset.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    // Windows cannot open a directory as a channel; NTFS journals the metadata a directory fsync would flush.
    private static final boolean DIRECTORY_SYNC = directorySyncSupported(System.getProperty("os.name", ""));

    @RegisterForReflection
    enum Format { JSON, WAL, APPEND }

    @RegisterForReflection
    record Mapping(String file, String accountId, String sourceRegion, String sourceKey,
                   String targetRegion, String targetKey) {
        Mapping {
            Objects.requireNonNull(file, "file");
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(sourceRegion, "sourceRegion");
            Objects.requireNonNull(sourceKey, "sourceKey");
            Objects.requireNonNull(targetRegion, "targetRegion");
            Objects.requireNonNull(targetKey, "targetKey");
            if (file.isBlank() || !accountId.matches("[0-9]{12}")
                    || sourceRegion.isBlank() || sourceKey.isBlank()
                    || targetRegion.isBlank() || targetKey.isBlank()) {
                throw new IllegalArgumentException("Invalid regional storage mapping: " + file);
            }
        }
    }

    @RegisterForReflection
    record Receipt(int version, String generation, Format format, String defaultRegion, String defaultAccount,
                   List<Mapping> mappings) {
        Receipt {
            if (version != 2 || generation == null || format == null || defaultRegion == null || defaultAccount == null
                    || mappings == null || !UUID.fromString(generation).toString().equals(generation)) {
                throw new IllegalArgumentException("Invalid regional storage receipt");
            }
            mappings = List.copyOf(mappings);
        }
    }

    record Plan(Receipt previous, Receipt next, boolean importing, List<Mapping> pending) { }
    private record Key(String account, String key) { }
    private record Value<T>(T value, int priority) { }

    @FunctionalInterface
    interface ReceiptWriter {
        void write(Path path, Receipt receipt) throws IOException;
    }

    private final StorageBackend<String, V> raw;
    private final Path directory;
    private final Plan plan;
    private final boolean durable;
    private final Supplier<List<AccountEntry<V>>> source;
    private final ReceiptWriter receiptWriter;
    private boolean loaded;

    RegionalStorageDataset(StorageBackend<String, V> raw, Instance<RequestContext> context, String defaultAccount,
                           Path directory, Plan plan, boolean durable, Supplier<List<AccountEntry<V>>> source,
                           ReceiptWriter receiptWriter) {
        super(raw, context, defaultAccount);
        this.raw = raw;
        this.directory = directory;
        this.plan = plan;
        this.durable = durable;
        this.source = source;
        this.receiptWriter = receiptWriter;
    }

    static Plan plan(Receipt previous, Format format, String defaultRegion, String defaultAccount,
                     List<Mapping> requested) {
        List<Mapping> applied = previous == null ? List.of() : previous.mappings();
        List<Mapping> pending = requested.stream().filter(mapping -> !applied.contains(mapping)).toList();
        boolean importing = previous == null || previous.format() != format || !pending.isEmpty();
        List<Mapping> all = new ArrayList<>(applied);
        all.addAll(pending);
        Receipt next = importing ? new Receipt(2, UUID.randomUUID().toString(), format,
                previous == null ? defaultRegion : previous.defaultRegion(),
                previous == null ? defaultAccount : previous.defaultAccount(), all) : previous;
        return new Plan(previous, next, importing, pending);
    }

    static Receipt readReceipt(Path directory) {
        Path file = directory.resolve("ready.json");
        if (!Files.exists(file)) {
            return null;
        }
        try {
            return Objects.requireNonNull(MAPPER.readValue(Files.readString(file), Receipt.class),
                    "A regional storage receipt must be an object");
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot read regional storage receipt " + file, e);
        }
    }

    static Path snapshot(Path directory, Receipt receipt) {
        return directory.resolve(receipt.generation()).resolve(receipt.format() == Format.WAL
                ? "data-snapshot.json" : "data.json");
    }

    static Path journal(Path directory, Receipt receipt) {
        return directory.resolve(receipt.generation()).resolve("data.wal");
    }

    @Override
    public synchronized void load() {
        if (loaded) {
            return;
        }
        try {
            if (durable) {
                // A retry must not stack a new staging copy beside the one an earlier failure left.
                removeUnreadyGenerations(plan.previous() == null ? Set.of(plan.next().generation())
                        : Set.copyOf(List.of(plan.previous().generation(), plan.next().generation())));
            }
            raw.load();
            if (plan.importing()) {
                if (!raw.isEmpty()) {
                    throw new IllegalStateException("A staging generation is not empty: " + plan.next().generation());
                }
                Map<Key, V> contents = contents(source.get());
                moveMappings(contents, plan.pending());
                Map<String, Map<String, V>> accounts = new LinkedHashMap<>();
                contents.forEach((key, value) -> accounts.computeIfAbsent(key.account(), ignored -> new LinkedHashMap<>())
                        .put(key.key(), value));
                accounts.forEach((account, values) -> applyIn(account, StorageBatch.puts(values)));
                raw.checkpoint();
                if (durable) {
                    makeDurable();
                    try {
                        receiptWriter.write(directory.resolve("ready.json"), plan.next());
                    } catch (IOException e) {
                        throw new UncheckedIOException("Cannot publish regional storage receipt " + directory, e);
                    }
                    LOG.infov("Published regional storage generation {0} in {1}: {2} record(s), {3} mapping(s) applied",
                            plan.next().generation(), directory, contents.size(), plan.pending().size());
                }
            }
            // A malformed framed key must never be treated as a legacy/default entry.
            for (AccountEntry<V> entry : scanAllAccountEntries(key -> true)) {
                VersionedRegionKeys.INSTANCE.requireScope(entry.key());
            }
            if (durable) {
                removeUnreadyGenerations(Set.of(plan.next().generation()));
            }
            loaded = true;
        } catch (RuntimeException failure) {
            try {
                close();
            } catch (RuntimeException stopping) {
                failure.addSuppressed(stopping);
            }
            throw failure;
        }
    }

    private Map<Key, V> contents(List<AccountEntry<V>> entries) {
        Map<Key, Value<V>> selected = new LinkedHashMap<>();
        for (AccountEntry<V> entry : entries) {
            String region;
            String key;
            int priority;
            if (plan.previous() == null) {
                region = AwsRegionKeys.INSTANCE.scopeOf(entry.key()).orElse(null);
                priority = region == null ? 0 : 1;
                key = region == null ? entry.key() : entry.key().substring(AwsRegionKeys.INSTANCE.prefix(region).length());
                region = region == null ? plan.next().defaultRegion() : region;
            } else {
                region = VersionedRegionKeys.INSTANCE.requireScope(entry.key());
                key = entry.key().substring(VersionedRegionKeys.INSTANCE.prefix(region).length());
                priority = 1;
            }
            Key identity = new Key(entry.accountId(), VersionedRegionKeys.INSTANCE.prefix(region) + key);
            Value<V> prior = selected.get(identity);
            if (prior == null || priority > prior.priority()) {
                selected.put(identity, new Value<>(entry.value(), priority));
            }
        }
        Map<Key, V> result = new LinkedHashMap<>();
        selected.forEach((key, value) -> result.put(key, value.value()));
        return result;
    }

    private static <T> void moveMappings(Map<Key, T> contents, List<Mapping> mappings) {
        Map<Key, T> destinations = new LinkedHashMap<>();
        Set<Key> sources = new HashSet<>();
        for (Mapping mapping : mappings) {
            Key from = new Key(mapping.accountId(), VersionedRegionKeys.INSTANCE.prefix(mapping.sourceRegion())
                    + mapping.sourceKey());
            Key to = new Key(mapping.accountId(), VersionedRegionKeys.INSTANCE.prefix(mapping.targetRegion())
                    + mapping.targetKey());
            if (!contents.containsKey(from) || !sources.add(from) || destinations.containsKey(to)) {
                throw new IllegalArgumentException("Missing or duplicate regional migration source/target: " + mapping);
            }
            destinations.put(to, contents.get(from));
        }
        for (Key to : destinations.keySet()) {
            if (contents.containsKey(to) && !sources.contains(to)) {
                throw new IllegalArgumentException("Regional migration target already exists: " + to);
            }
        }
        sources.forEach(contents::remove);
        contents.putAll(destinations);
    }

    /**
     * Removes the generation directories outside {@code keep}: a failed import's staging copy and the generation a
     * later import superseded. Nothing reads them, and the caller holds the dataset directory's lock.
     */
    private void removeUnreadyGenerations(Set<String> keep) {
        if (!Files.isDirectory(directory)) {
            return; // A first open has written nothing yet, so there is nothing to remove.
        }
        try (Stream<Path> children = Files.list(directory)) {
            for (Path child : children.toList()) {
                String name = child.getFileName().toString();
                if (Files.isDirectory(child) && !keep.contains(name) && isGeneration(name)) {
                    deleteTree(child);
                    LOG.infov("Removed unready regional storage generation {0} from {1}", name, directory);
                }
            }
        } catch (IOException | UncheckedIOException e) {
            LOG.warnv(e, "Cannot remove unready regional storage generations from {0}", directory);
        }
    }

    private static boolean isGeneration(String name) {
        try {
            return UUID.fromString(name).toString().equals(name);
        } catch (IllegalArgumentException expected) {
            // Any other entry (ready.json, a lock file) is not a generation and is never removed.
            return false;
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private void makeDurable() {
        Path snapshot = snapshot(directory, plan.next());
        try {
            if (!Files.exists(snapshot)) {
                if (!raw.isEmpty()) {
                    throw new IOException("Checkpoint did not produce a nonempty generation snapshot: " + snapshot);
                }
                // An empty WAL need not checkpoint a snapshot; publish an explicit empty one before readiness.
                StorageFiles.writeAtomically(snapshot, file -> Files.writeString(file, "{}"));
            }
            forceFile(snapshot);
            Path log = journal(directory, plan.next());
            if (Files.exists(log)) {
                forceFile(log);
            }
            forceDirectory(snapshot.getParent());
            forceDirectory(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot checkpoint regional storage generation " + snapshot, e);
        }
    }

    static void publishReceipt(Path path, Receipt receipt) throws IOException {
        StorageFiles.writeAtomically(path, temporary -> {
            MAPPER.writeValue(temporary.toFile(), receipt);
            forceFile(temporary);
        });
        forceDirectory(path.getParent());
        forceDirectory(path.getParent().getParent());
        forceDirectory(path.getParent().getParent().getParent());
    }

    private static void forceFile(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    static boolean directorySyncSupported(String osName) {
        return !osName.startsWith("Windows");
    }

    private static void forceDirectory(Path path) throws IOException {
        if (!DIRECTORY_SYNC) {
            return;
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    void close() {
        if (raw instanceof WalStorage<?, ?> wal) {
            wal.shutdown();
        } else if (raw instanceof HybridStorage<?, ?> hybrid) {
            hybrid.shutdown();
        }
    }
}
