package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.StorageQuarantine;
import io.floci.core.storage.StorageWorkers;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * File storage for a store whose values are maps, written one file per shard of each key. A
 * change to one map entry rewrites the one shard file that holds it, so a store holding one large
 * value and one small, busy value (a large DynamoDB table next to a heartbeat table) no longer
 * rewrites the large one for every change to the small one, as {@link PersistentStorage} and
 * {@link HybridStorage} do with their single file. With more than one shard, a change to a large
 * value rewrites only a fraction of it.
 *
 * <p>An entry's shard is {@code floorMod(entryKey.hashCode(), shards)}; {@link String#hashCode}
 * is fixed by the language, so it is stable across runs. Each file records its own key, so a file
 * name only has to be unique and safe: it is a readable prefix of the key, a hash of it and, with
 * more than one shard, the shard's number and the shard count. Files written under another shard
 * count are merged on load, rewritten under the current count and then removed.
 *
 * <p>A {@link Mode#SYNC} store writes a shard's file before the mutating call returns, like
 * {@link PersistentStorage}. A {@link Mode#PERIODIC} store marks the shard dirty and writes every
 * dirty shard on the flush interval, like {@link HybridStorage}. A {@link Mode#JOURNAL} store
 * appends one record per changed entry to {@value #JOURNAL_FILE} in the directory, like
 * {@link WalStorage}, but its compaction rewrites only the shards changed since the last one
 * instead of a snapshot of the whole store. Load replays the journal over the shard files. A
 * store in another mode that finds a journal left by a journal-mode run writes its changes into
 * the shard files on load and removes it.
 *
 * <p>While the directory holds no data, a legacy single-file store (the {@code Map<String,
 * Map<String, E>>} file the other backends write, or a {@code wal} snapshot and log) is migrated:
 * its keys are written to a staging directory that is moved in place in one step, and the legacy
 * files are then renamed with a {@code .migrated} suffix so they are never read again.
 *
 * @param <E> the type of one map entry's value
 */
public class PartitionedFileStorage<E> implements StorageBackend<String, Map<String, E>>, MapEntryWriter<E>, StorageWorkers {

    private static final Logger LOG = Logger.getLogger(PartitionedFileStorage.class);

    static final String FILE_SUFFIX = ".json";
    static final String JOURNAL_FILE = "journal.wal";
    static final String MIGRATING_SUFFIX = ".migrating";
    private static final String KEY_FIELD = "key";
    private static final String ENTRIES_FIELD = "entries";
    private static final int READABLE_PREFIX_LENGTH = 80;

    /** When a change reaches disk. */
    public enum Mode {
        /** Its shard file is rewritten before the mutating call returns. */
        SYNC,
        /** Dirty shard files are rewritten on the flush interval. */
        PERIODIC,
        /**
         * One record per changed entry is appended to a journal before the mutating call returns;
         * dirty shard files are rewritten and the journal emptied on the compaction interval.
         */
        JOURNAL
    }

    /** One shard of one key: the unit that is written to a file. */
    private record ShardId(String key, int shard) {}

    /** The value stored under one key, split into its shards. */
    private static final class Shards<E> {
        private final List<ConcurrentHashMap<String, E>> parts;

        Shards(int count) {
            List<ConcurrentHashMap<String, E>> created = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                created.add(new ConcurrentHashMap<>());
            }
            this.parts = List.copyOf(created);
        }

        ConcurrentHashMap<String, E> part(int shard) {
            return parts.get(shard);
        }
    }

    private final ConcurrentHashMap<String, Shards<E>> store = new ConcurrentHashMap<>();
    private final Set<ShardId> dirty = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<ShardId, Object> fileLocks = new ConcurrentHashMap<>();
    private final Path directory;
    private final LegacyStore<E> legacy;
    private final int shardCount;
    private final Mode mode;
    private final ObjectMapper mapper;
    private final ObjectReader entryReader;
    private final UnaryOperator<E> loadedAs;
    private final ObjectWriter entriesWriter;
    private final ScheduledExecutorService scheduler;
    private final EntryJournal<E> journal;
    // Outside journal mode: the journal a crashed journal-mode run may have left, read once on load.
    private final EntryJournal<E> leftoverJournal;
    // Journal mode: changes hold the read lock while they update memory and append their record,
    // and compaction holds the write lock while it writes dirty shards and truncates the journal,
    // so the journal never drops a record whose change is not yet in a shard file. In every mode,
    // shard writes hold the read lock and load and clear hold the write lock.
    private final ReentrantReadWriteLock compactionLock = new ReentrantReadWriteLock();
    // Journal mode: a change holds its key's lock while it updates memory and appends its record,
    // so two changes to one key are journaled in the order they were applied. Replay follows the
    // journal's order; changes to different keys commute, so they need no common order.
    private final ConcurrentHashMap<String, ReentrantLock> changeLocks = new ConcurrentHashMap<>();
    // Runs inside a journaled change after memory was updated and before its record is appended:
    // the moment a second change to the same key could overtake it. Tests use it to stage that.
    private volatile Runnable beforeJournalAppend = () -> { };
    // Runs inside compaction between the last shard write and emptying the journal: the moment a
    // change that slipped past the lock would be lost. Tests use it to stage that change.
    private volatile Runnable beforeJournalTruncate = () -> { };
    // Runs inside a shard write after the shard was read and before its file is replaced: the
    // moment a clear() that slipped past the lock would be undone. Tests use it to stage that.
    private volatile Runnable beforeShardWrite = () -> { };
    // Runs on load after superseded files were rewritten under their current names and before
    // the old files are removed. Tests use it to make only the removal fail.
    private volatile Runnable beforeSupersededDelete = () -> { };
    // Set once load() has read the files and replayed the journal; a flush writes nothing before that.
    private volatile boolean loaded;
    private volatile boolean released;
    // Set by keepOnlyKeys: who has the maps with the values. The shards then hold keptElsewhere for each value.
    private volatile Function<String, Map<String, E>> owner;
    @SuppressWarnings("unchecked")
    private final E keptElsewhere = (E) new Object();
    // Runs after the mutation lock is released, before a required write coordinates with release.
    private volatile Runnable beforePersistChange = () -> { };

    /**
     * @param directory       where the shard files live
     * @param legacyFile      a plain single-file store to migrate on first load, or {@code null}
     * @param entryType       the type of one map entry's value
     * @param shardCount      how many files each key is split into, at least one
     * @param mode            when a change reaches disk
     * @param flushIntervalMs the flush interval of a {@link Mode#PERIODIC} store, or the
     *                        compaction interval of a {@link Mode#JOURNAL} store
     */
    public PartitionedFileStorage(Path directory, Path legacyFile, Class<E> entryType, int shardCount,
                                  Mode mode, long flushIntervalMs) {
        this(directory, legacyFile == null ? null : LegacyStore.jsonFile(legacyFile, entryType), entryType,
                shardCount, mode, flushIntervalMs);
    }

    /**
     * @param legacy a single-file store to migrate into the directory while it holds no data,
     *               or {@code null}
     */
    public PartitionedFileStorage(Path directory, LegacyStore<E> legacy, Class<E> entryType, int shardCount,
                                  Mode mode, long flushIntervalMs) {
        this(directory, legacy, entryType, UnaryOperator.identity(), shardCount, mode, flushIntervalMs);
    }

    /**
     * @param loadedAs what to keep of an entry that was read from a file. It is called for one entry after the other,
     *                 so a smaller form saves the memory of having all of them as they were read.
     */
    PartitionedFileStorage(Path directory, LegacyStore<E> legacy, Class<E> entryType, UnaryOperator<E> loadedAs,
                           int shardCount, Mode mode, long flushIntervalMs) {
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be at least 1, was " + shardCount);
        }
        this.directory = directory;
        this.legacy = legacy;
        this.shardCount = shardCount;
        this.mode = mode;
        this.mapper = JacksonConfig.jsonMapper();
        JavaType entriesType = mapper.getTypeFactory().constructMapType(Map.class, String.class, entryType);
        this.entryReader = mapper.readerFor(entryType);
        this.loadedAs = loadedAs;
        this.entriesWriter = mapper.writerFor(entriesType);
        EntryJournal<E> journalFile = new EntryJournal<>(directory.resolve(JOURNAL_FILE),
                mapper.constructType(entryType), entriesType);
        this.journal = mode == Mode.JOURNAL ? journalFile : null;
        this.leftoverJournal = mode == Mode.JOURNAL ? null : journalFile;
        this.scheduler = mode == Mode.SYNC
                ? null
                : StorageFiles.scheduleEvery("partitioned-storage-flush", flushIntervalMs, this::flushQuietly);
    }

    // --- StorageBackend ---

    @Override
    public void put(String key, Map<String, E> value) {
        boolean journaled;
        ReentrantLock lock = beginChange(key);
        try {
            applyPut(key, value);
            journaled = journal == null || journalAppend(() -> journal.put(key, value));
        } finally {
            endChange(lock);
        }
        persistChange(journaled, allShardsOf(key));
    }

    @Override
    public void putAll(Map<String, Map<String, E>> entries) {
        entries.forEach(this::put);
    }

    /** A read-only copy of the stored map. */
    @Override
    public Optional<Map<String, E>> get(String key) {
        Shards<E> value = store.get(key);
        return value == null ? Optional.empty() : Optional.of(merged(key, value));
    }

    @Override
    public void delete(String key) {
        boolean journaled;
        ReentrantLock lock = beginChange(key, true);
        try {
            applyDelete(key);
            if (released) {
                return;
            }
            journaled = journal == null || journalAppend(() -> journal.delete(key));
        } finally {
            endChange(lock);
        }
        persistChange(journaled, allShardsOf(key));
    }

    @Override
    public List<Map<String, E>> scan(Predicate<String> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(e -> merged(e.getKey(), e.getValue()))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<String> keys() {
        return Collections.unmodifiableSet(store.keySet());
    }

    @Override
    public boolean isEmpty() {
        return store.isEmpty();
    }

    /**
     * Writes every dirty shard; in journal mode this is a compaction. Before the store is loaded it writes nothing:
     * a load that refused the journal can have left the changes before the unreadable record in memory.
     *
     * @throws UncheckedIOException when a shard could not be written; it stays dirty and is
     *                              written again by the next flush
     */
    @Override
    public void flush() {
        if (released || !loaded) {
            return;
        }
        int failed = journal != null ? compact() : writeDirtyShards();
        if (failed > 0) {
            throw new UncheckedIOException(new IOException(
                    "Could not write " + failed + " shards of " + directory + "; see the errors logged above"));
        }
    }

    @Override
    public synchronized void load() {
        // The flush schedule starts with the constructor: hold compaction off until the journal
        // has been replayed, or it could empty a journal whose records are not yet in memory.
        compactionLock.writeLock().lock();
        try {
            requireOpen();
            loadLocked();
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void loadLocked() {
        loaded = false;
        owner = null;
        store.clear();
        dirty.clear();
        migrateLegacyFileIfNeeded();
        if (Files.isDirectory(directory)) {
            loadDirectory();
        }
        if (journal != null) {
            replayJournal(journal);
            journal.open();
        } else if (!leftoverJournal.isEmpty()) {
            foldLeftoverJournal();
        }
        loaded = true;
    }

    private void replayJournal(EntryJournal<E> source) {
        int replayed;
        try {
            replayed = source.replay(this::applyReplayed);
        } catch (IOException e) {
            // Compaction would write the partial state and empty the journal, losing the
            // records not yet read: refuse to start instead, as a failed migration does.
            throw new UncheckedIOException("Failed to replay the journal of " + directory
                    + "; it is untouched, fix the cause and restart", e);
        }
        if (replayed > 0) {
            LOG.infov("Replayed {0} journal records into {1}", replayed, directory);
        }
    }

    /**
     * Folds the journal of a journal-mode run that ended without compacting into the shard files,
     * then removes it. Ignored, its changes would be lost now and replayed as stale ones over newer
     * shard files once the store is back in journal mode.
     */
    private void foldLeftoverJournal() {
        Path file = directory.resolve(JOURNAL_FILE);
        LOG.warnv("Found {0}, left by a wal-mode run; writing its changes into the shard files", file);
        replayJournal(leftoverJournal);
        writeDirtyShards();
        if (!dirty.isEmpty()) {
            throw new IllegalStateException("Could not write " + dirty.size() + " shards of " + directory
                    + " from " + file + "; it is kept, fix the cause and restart");
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to remove " + file
                    + "; its changes are in the shard files, remove it and restart", e);
        }
    }

    @Override
    public synchronized void clear() {
        compactionLock.writeLock().lock();
        try {
            store.clear();
            dirty.clear();
            if (released) {
                LOG.debugv("Cleared released storage {0} in memory only", directory);
                return;
            }
            if (journal != null) {
                journal.deleteFile();
            }
            if (Files.isDirectory(directory)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + FILE_SUFFIX)) {
                    for (Path file : files) {
                        Files.deleteIfExists(file);
                    }
                } catch (IOException e) {
                    LOG.errorv(e, "Failed to clear {0}", directory);
                }
            }
            if (journal != null) {
                journal.open();
            }
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    // --- MapEntryWriter ---

    @Override
    public void putEntry(String key, String entryKey, E entryValue) {
        ShardId id;
        boolean journaled;
        ReentrantLock lock = beginChange(key);
        try {
            id = applyPutEntry(key, entryKey, entryValue);
            journaled = journal == null || journalAppend(() -> journal.putEntry(key, entryKey, entryValue));
        } finally {
            endChange(lock);
        }
        persistChange(journaled, List.of(id));
    }

    @Override
    public void removeEntry(String key, String entryKey) {
        ShardId id;
        boolean journaled;
        ReentrantLock lock = beginChange(key, true);
        try {
            id = applyRemoveEntry(key, entryKey);
            if (released) {
                return;
            }
            journaled = id == null || journal == null || journalAppend(() -> journal.removeEntry(key, entryKey));
        } finally {
            endChange(lock);
        }
        if (id != null) {
            persistChange(journaled, List.of(id));
        }
    }

    @Override
    public void keepOnlyKeys(Function<String, Map<String, E>> maps) {
        compactionLock.writeLock().lock();
        try {
            owner = maps;
            store.values().forEach(shards ->
                    shards.parts.forEach(part -> part.replaceAll((entryKey, value) -> keptElsewhere)));
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    // ---

    /** Stops the flush schedule and writes what is still dirty; a journal is compacted and closed. */
    public void shutdown() {
        if (scheduler != null && !StorageFiles.stop(scheduler)) {
            throw new StorageException("Partitioned storage workers did not stop: " + directory);
        }
        try {
            flush();
        } finally {
            if (!stopWorkers()) {
                throw new StorageException("Partitioned storage cleanup did not complete: " + directory);
            }
        }
    }

    /** Stops without a final write, closes the journal and fences every later file write. */
    @Override
    public boolean stopWorkers() {
        if (scheduler != null && !StorageFiles.stop(scheduler)) {
            return false;
        }
        compactionLock.writeLock().lock();
        try {
            if (!released) {
                released = true;
                if (journal != null) {
                    journal.close();
                }
            }
            return true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    @Override
    public boolean workersStopped() {
        return scheduler == null || scheduler.isTerminated();
    }

    @Override
    public void checkpoint() {
        compactionLock.writeLock().lock();
        try {
            requireOpen();
            flush();
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void requireOpen() {
        if (released) {
            throw new StorageException("Partitioned storage was released: " + directory);
        }
    }

    /**
     * Makes a change that is already in memory durable where its mode promises it: a sync store
     * writes the changed shards now, and a journal store whose record could not be appended
     * compacts now instead, so the change still reaches a shard file before the call returns.
     * (Writing only the changed shard would put it ahead of older records still in the journal,
     * which a replay would then apply over it.) A periodic store leaves it to the next flush.
     *
     * @throws StorageException when release prevents a required write
     * @throws UncheckedIOException when the change could not be made durable; it stays in memory
     *                              and dirty, so a later flush writes it
     */
    private void persistChange(boolean journaled, List<ShardId> changed) {
        beforePersistChange.run();
        if (mode == Mode.PERIODIC || (mode == Mode.JOURNAL && journaled)) {
            return;
        }
        // A required write must either finish before release or report failure. Journal fallback
        // compacts under the write lock; sync writes retain concurrent access to separate shards.
        Lock durabilityLock = mode == Mode.SYNC ? compactionLock.readLock() : compactionLock.writeLock();
        durabilityLock.lock();
        try {
            requireOpen();
            int failed = 0;
            if (mode == Mode.SYNC) {
                for (ShardId id : changed) {
                    if (!writeShard(id)) {
                        failed++;
                    }
                }
            } else {
                failed = compact();
            }
            if (failed > 0) {
                throw new UncheckedIOException(new IOException(
                        "A change to " + changed.getFirst().key() + " in " + directory
                                + " is in memory but could not be written; see the errors logged above"));
            }
        } finally {
            durabilityLock.unlock();
        }
    }

    /**
     * Writes every dirty shard and then empties the journal. A shard that fails to write keeps
     * the journal intact, so the next load replays what that shard file is missing.
     *
     * @return how many shards could not be written, plus one when the journal could not be emptied
     */
    private int compact() {
        compactionLock.writeLock().lock();
        try {
            // Before the first load the journal still holds the last run's records, unreplayed.
            if (released || !loaded || (dirty.isEmpty() && journal.isEmpty())) {
                return 0;
            }
            int failed = writeDirtyShards();
            if (failed > 0) {
                LOG.errorv("Could not write {0} shards of {1}; keeping the journal", failed, directory);
                return failed;
            }
            beforeJournalTruncate.run();
            journal.truncate();
            return 0;
        } catch (IOException | JacksonException e) {
            LOG.errorv(e, "Failed to truncate the journal of {0}", directory);
            return 1;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void applyReplayed(EntryJournal.Change<E> change) {
        switch (change) {
            case EntryJournal.PutEntry<E> put -> applyPutEntry(put.key(), put.entryKey(), loadedAs.apply(put.value()));
            case EntryJournal.RemoveEntry<E> remove -> applyRemoveEntry(remove.key(), remove.entryKey());
            case EntryJournal.Put<E> put -> {
                put.value().replaceAll((entryKey, value) -> loadedAs.apply(value));
                applyPut(put.key(), put.value());
            }
            case EntryJournal.Delete<E> delete -> applyDelete(delete.key());
        }
    }

    // The apply methods change memory and mark what they change dirty. Live changes call them
    // under the change lock and then journal the change; replay calls them for journal records.

    private ShardId applyPutEntry(String key, String entryKey, E entryValue) {
        ShardId id = new ShardId(key, shardOf(entryKey));
        store.computeIfAbsent(key, ignored -> new Shards<>(shardCount)).part(id.shard())
                .put(entryKey, toKeep(entryValue));
        dirty.add(id);
        return id;
    }

    /** The shard the entry was removed from, or {@code null} when there was no such entry. */
    private ShardId applyRemoveEntry(String key, String entryKey) {
        ShardId id = new ShardId(key, shardOf(entryKey));
        Shards<E> value = store.get(key);
        if (value == null || value.part(id.shard()).remove(entryKey) == null) {
            return null;
        }
        dirty.add(id);
        return id;
    }

    private void applyPut(String key, Map<String, E> value) {
        store.put(key, split(value));
        markAll(key);
    }

    private void applyDelete(String key) {
        store.remove(key);
        markAll(key);
    }

    /**
     * Every mode takes the compaction read lock to coordinate changes with release. Journal mode
     * also takes the key's lock and returns it. Removals after release change only memory.
     */
    private ReentrantLock beginChange(String key) {
        return beginChange(key, false);
    }

    private ReentrantLock beginChange(String key, boolean removal) {
        compactionLock.readLock().lock();
        if (released && !removal) {
            compactionLock.readLock().unlock();
            requireOpen();
        }
        if (journal == null) {
            return null;
        }
        ReentrantLock lock = changeLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        return lock;
    }

    private void endChange(ReentrantLock lock) {
        if (lock != null) {
            lock.unlock();
        }
        compactionLock.readLock().unlock();
    }

    private boolean journalAppend(BooleanSupplier append) {
        if (released) {
            return true;
        }
        beforeJournalAppend.run();
        return append.getAsBoolean();
    }

    /** Writes every dirty shard and returns how many could not be written. */
    private int writeDirtyShards() {
        int failed = 0;
        for (ShardId id : List.copyOf(dirty)) {
            if (!writeShard(id)) {
                failed++;
            }
        }
        return failed;
    }

    void setBeforePersistChange(Runnable hook) {
        this.beforePersistChange = hook;
    }

    void setBeforeJournalAppend(Runnable hook) {
        this.beforeJournalAppend = hook;
    }

    void setBeforeJournalWrite(EntryJournal.WriteHook hook) {
        journal.setBeforeWrite(hook);
    }

    void setBeforeJournalTruncate(Runnable hook) {
        this.beforeJournalTruncate = hook;
    }

    void setBeforeShardWrite(Runnable hook) {
        this.beforeShardWrite = hook;
    }

    void setBeforeSupersededDelete(Runnable hook) {
        this.beforeSupersededDelete = hook;
    }

    /** The file that holds {@code entryKey} of {@code key}. */
    Path fileFor(String key, String entryKey) {
        return fileFor(new ShardId(key, shardOf(entryKey)));
    }

    /** The file of a single-shard store that holds {@code key}. */
    Path fileFor(String key) {
        return fileFor(new ShardId(key, 0));
    }

    int shardOf(String entryKey) {
        return Math.floorMod(entryKey.hashCode(), shardCount);
    }

    private Path fileFor(ShardId id) {
        return directory.resolve(fileNameFor(id.key(), id.shard(), shardCount));
    }

    static String fileNameFor(String key, int shard, int shardCount) {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < key.length() && name.length() < READABLE_PREFIX_LENGTH; i++) {
            char c = key.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_';
            name.append(safe ? c : '_');
        }
        name.append('-').append(shortHash(key));
        if (shardCount > 1) {
            name.append('.').append(shard).append("-of-").append(shardCount);
        }
        return name.append(FILE_SUFFIX).toString();
    }

    private static String shortHash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private Shards<E> split(Map<String, E> value) {
        Shards<E> shards = new Shards<>(shardCount);
        value.forEach((entryKey, entryValue) -> shards.part(shardOf(entryKey)).put(entryKey, toKeep(entryValue)));
        return shards;
    }

    private E toKeep(E value) {
        return owner == null ? value : keptElsewhere;
    }

    /** The entries of a shard with their values, wherever these are. */
    private Map<String, E> withValues(String key, Map<String, E> part) {
        Function<String, Map<String, E>> maps = owner;
        if (maps == null) {
            return part;
        }
        Map<String, E> all = maps.apply(key);
        if (all == null) {
            return Map.of();
        }
        if (shardCount == 1) {
            return all;
        }
        Map<String, E> entries = HashMap.newHashMap(part.size());
        for (String entryKey : part.keySet()) {
            E value = all.get(entryKey);
            if (value != null) {
                entries.put(entryKey, value);
            }
        }
        return entries;
    }

    private Map<String, E> merged(String key, Shards<E> shards) {
        Map<String, E> merged = new HashMap<>();
        shards.parts.forEach(part -> merged.putAll(withValues(key, part)));
        return Collections.unmodifiableMap(merged);
    }

    private void markAll(String key) {
        for (int shard = 0; shard < shardCount; shard++) {
            dirty.add(new ShardId(key, shard));
        }
    }

    private List<ShardId> allShardsOf(String key) {
        List<ShardId> ids = new ArrayList<>(shardCount);
        for (int shard = 0; shard < shardCount; shard++) {
            ids.add(new ShardId(key, shard));
        }
        return ids;
    }

    /**
     * The flush timer's task. It must not throw: an exception escaping a scheduled task cancels
     * every later run, so one bad flush would stop the store from ever writing again. A failure
     * is logged here and its shards stay dirty, so the next run retries them; an explicit
     * {@link #flush()} (shutdown included) reports the same failure to its caller.
     */
    private void flushQuietly() {
        try {
            flush();
        } catch (RuntimeException e) {
            LOG.errorv(e, "Scheduled flush of {0} failed; its unwritten shards are retried on the next one",
                    directory);
        }
    }

    /**
     * Writes one shard's file, or deletes it when the shard is empty or its key is gone. The dirty
     * mark is cleared before the shard is read, so a change racing the write marks it again and
     * is written next.
     *
     * @return {@code false} when the file could not be written; the shard is then dirty again
     */
    private boolean writeShard(ShardId id) {
        // clear() holds the write side, so a write that read a shard before the clear cannot put
        // its file back after the clear removed it. Compaction and load already hold the write
        // side, which lets them take the read side here.
        compactionLock.readLock().lock();
        try {
            return writeShardLocked(id);
        } finally {
            compactionLock.readLock().unlock();
        }
    }

    private boolean writeShardLocked(ShardId id) {
        if (released) {
            return true;
        }
        Object lock = fileLocks.computeIfAbsent(id, ignored -> new Object());
        synchronized (lock) {
            if (!dirty.remove(id)) {
                return true;
            }
            Path file = fileFor(id);
            try {
                Shards<E> value = store.get(id.key());
                ConcurrentHashMap<String, E> part = value == null ? null : value.part(id.shard());
                Map<String, E> entries = part == null ? Map.of() : withValues(id.key(), part);
                if (entries.isEmpty()) {
                    Files.deleteIfExists(file);
                    return true;
                }
                beforeShardWrite.run();
                StorageFiles.writeAtomically(file, tempFile -> writeShardContent(tempFile, id.key(), entries));
                return true;
            } catch (IOException | JacksonException e) {
                dirty.add(id);
                LOG.errorv(e, "Failed to persist shard {0} of {1} to {2}", id.shard(), id.key(), file);
                return false;
            }
        }
    }

    private void writeShardFile(Path file, String key, Map<String, E> part) throws IOException {
        StorageFiles.writeAtomically(file, tempFile -> writeShardContent(tempFile, key, part));
    }

    private void writeShardContent(Path file, String key, Map<String, E> part) throws IOException {
        try (OutputStream out = Files.newOutputStream(file);
             JsonGenerator generator = mapper.createGenerator(out)) {
            generator.writeStartObject();
            generator.writeStringProperty(KEY_FIELD, key);
            generator.writeName(ENTRIES_FIELD);
            entriesWriter.writeValue(generator, part);
            generator.writeEndObject();
        }
    }

    private void loadDirectory() {
        List<Path> superseded = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + FILE_SUFFIX)) {
            for (Path file : files) {
                String key = readFile(file);
                if (key != null && !isCurrentFileOf(file, key)) {
                    superseded.add(file);
                    markAll(key);
                }
            }
        } catch (IOException e) {
            LOG.errorv(e, "Failed to list {0}", directory);
        }
        LOG.infov("Loaded {0} keys from {1}", store.size(), directory);
        if (superseded.isEmpty()) {
            return;
        }
        // Written under another name or shard count: write each key under its current files
        // first, and only then drop the old ones, so a crash in between loses nothing. An old
        // file must not outlive this load: later writes change only the current files, so the
        // next load would merge it back in and revive what they deleted or overwrote.
        writeDirtyShards();
        if (!dirty.isEmpty()) {
            throw new IllegalStateException("Could not rewrite " + dirty.size() + " shards of " + directory
                    + " from superseded files; they are kept, fix the cause and restart");
        }
        beforeSupersededDelete.run();
        for (Path file : superseded) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to remove superseded file " + file
                        + "; its entries are in the current files, remove it and restart", e);
            }
        }
        LOG.infov("Rewrote {0} superseded files of {1} as {2} shards per key", superseded.size(), directory,
                shardCount);
    }

    private boolean isCurrentFileOf(Path file, String key) {
        for (int shard = 0; shard < shardCount; shard++) {
            if (file.equals(fileFor(new ShardId(key, shard)))) {
                return true;
            }
        }
        return false;
    }

    /** Merges one file into the store and returns its key, or {@code null} when it is unreadable. */
    private String readFile(Path file) {
        String key = null;
        Map<String, E> entries = null;
        try (JsonParser parser = mapper.createParser(file.toFile())) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IOException("not a JSON object");
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String field = parser.currentName();
                parser.nextToken();
                switch (field) {
                    case KEY_FIELD -> key = parser.getValueAsString();
                    case ENTRIES_FIELD -> entries = readEntries(parser);
                    default -> parser.skipChildren();
                }
            }
            if (key == null || entries == null) {
                throw new IOException("missing \"" + KEY_FIELD + "\" or \"" + ENTRIES_FIELD + "\"");
            }
        } catch (JacksonException | IOException e) {
            StorageQuarantine.quarantine(file, JacksonExceptions.asIOException(e), LOG);
            return null;
        }
        Shards<E> shards = store.computeIfAbsent(key, ignored -> new Shards<>(shardCount));
        entries.forEach((entryKey, entryValue) -> shards.part(shardOf(entryKey)).put(entryKey, entryValue));
        return key;
    }

    private Map<String, E> readEntries(JsonParser parser) throws IOException {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("\"" + ENTRIES_FIELD + "\" is not a JSON object");
        }
        Map<String, E> entries = new HashMap<>();
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String entryKey = parser.currentName();
            parser.nextToken();
            E entry = entryReader.readValue(parser);
            entries.put(entryKey, loadedAs.apply(entry));
        }
        return entries;
    }

    private void migrateLegacyFileIfNeeded() {
        Path staging = directory.resolveSibling(directory.getFileName() + MIGRATING_SUFFIX);
        // A staging directory left over is a migration that crashed before it was moved in place.
        deleteRecursively(staging);
        if (legacy == null) {
            return;
        }
        List<Path> sources = legacy.existingFiles();
        if (sources.isEmpty()) {
            return;
        }
        if (holdsData(directory)) {
            // Moved in place by a migration that crashed before renaming its sources, or written
            // since: either way the directory is newer than the legacy files.
            LOG.warnv("Ignoring {0}: {1} already holds data", sources, directory);
            return;
        }
        Map<String, Map<String, E>> entries;
        try {
            entries = legacy.read();
        } catch (IOException e) {
            for (Path source : sources) {
                StorageQuarantine.quarantine(source, e, LOG);
            }
            return;
        }
        // Every file is written to a staging directory that is moved in place in one step, so a
        // crash or a failed write never leaves a directory holding only part of the legacy store.
        try {
            Files.createDirectories(staging);
            for (Map.Entry<String, Map<String, E>> entry : entries.entrySet()) {
                Shards<E> shards = split(entry.getValue());
                for (int shard = 0; shard < shardCount; shard++) {
                    ConcurrentHashMap<String, E> part = shards.part(shard);
                    if (!part.isEmpty()) {
                        writeShardFile(staging.resolve(fileNameFor(entry.getKey(), shard, shardCount)),
                                entry.getKey(), part);
                    }
                }
            }
            if (Files.isDirectory(directory)) {
                // Empty apart from an empty journal (holdsData said so): make way for the move.
                Files.deleteIfExists(directory.resolve(JOURNAL_FILE));
                Files.delete(directory);
            }
            Files.move(staging, directory, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            deleteRecursively(staging);
            // Starting empty would let new writes fill the directory, after which the legacy
            // files are ignored for good: refuse to start instead.
            throw new UncheckedIOException("Failed to migrate " + sources + " into " + directory
                    + "; the legacy files are untouched", JacksonExceptions.asIOException(e));
        }
        for (Path source : sources) {
            Path migrated = source.resolveSibling(source.getFileName() + ".migrated");
            try {
                Files.move(source, migrated, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                LOG.errorv(e, "Migrated {0} into {1} but could not rename it", source, directory);
            }
        }
        LOG.infov("Migrated {0} keys from {1} into {2}; the old files now end in .migrated",
                entries.size(), sources, directory);
    }

    /** Whether {@code dir} holds a shard file or a journal with records in it. */
    private static boolean holdsData(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                boolean emptyJournal = file.getFileName().toString().equals(JOURNAL_FILE) && Files.size(file) == 0;
                if (!emptyJournal) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list " + dir, e);
        }
    }

    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to remove " + dir, e);
        }
    }

    /**
     * A single-file store to migrate into an empty directory on load: the file a {@code
     * persistent} or {@code hybrid} store writes, or the snapshot and log of a {@code wal} one.
     */
    public interface LegacyStore<E> {

        /** The files the store occupies that exist now; empty when there is nothing to migrate. */
        List<Path> existingFiles();

        /** Every key and its map, read without changing what the files hold. */
        Map<String, Map<String, E>> read() throws IOException;

        /** The plain JSON file of a {@code persistent} or {@code hybrid} store. */
        static <E> LegacyStore<E> jsonFile(Path file, Class<E> entryType) {
            ObjectMapper mapper = JacksonConfig.jsonMapper();
            JavaType type = mapper.getTypeFactory().constructMapType(Map.class,
                    mapper.getTypeFactory().constructType(String.class),
                    mapper.getTypeFactory().constructMapType(Map.class, String.class, entryType));
            return new LegacyStore<>() {
                @Override
                public List<Path> existingFiles() {
                    return Files.exists(file) ? List.of(file) : List.of();
                }

                @Override
                public Map<String, Map<String, E>> read() throws IOException {
                    return mapper.readValue(file.toFile(), type);
                }
            };
        }
    }
}
