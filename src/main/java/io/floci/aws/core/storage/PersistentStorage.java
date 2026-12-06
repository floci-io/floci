package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonExceptions;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * JSON file-backed persistent storage.
 * Loads all data into memory on startup for fast reads.
 * Write-through on every put/delete.
 * Uses atomic writes (temp file + rename) for safety.
 */
public class PersistentStorage<K, V> implements StorageBackend<K, V> {

    private static final Logger LOG = Logger.getLogger(PersistentStorage.class);

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;

    public PersistentStorage(Path filePath, TypeReference<Map<K, V>> typeReference) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }

    @Override
    public synchronized void put(K key, V value) {
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.put(key, value);
        commit(candidate);
    }

    @Override
    public void putAll(Map<K, V> entries) {
        putAllAtomically(entries);
    }

    @Override
    public synchronized void apply(StorageBatch<K, V> batch) {
        if (batch.isEmpty()) {
            return;
        }
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        // Applied in Map.copyOf / Set.copyOf order, so the file written from the map is laid out as before.
        candidate.keySet().removeAll(Set.copyOf(batch.deletes()));
        candidate.putAll(Map.copyOf(batch.puts()));
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), candidate));
        } catch (JacksonException | IOException exception) {
            String what = batch.puts().isEmpty() ? "atomic deletions" : "atomic batch";
            throw new UncheckedIOException("Failed to commit " + what + " to " + filePath,
                    JacksonExceptions.asIOException(exception));
        }
        store = candidate;
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public synchronized void delete(K key) {
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        if (candidate.remove(key) == null) {
            return;
        }
        commit(candidate);
    }

    @Override
    public synchronized void deleteForRevocation(K key) {
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        if (candidate.remove(key) == null) {
            return;
        }
        try {
            commit(candidate);
        } catch (UncheckedIOException exception) {
            // A credential that has been revoked must stop authenticating in this process even
            // when the persistent snapshot cannot be replaced. Log the durability failure
            // without interrupting retirement of other credentials.
            store = candidate;
            LOG.warnv(exception,
                    "Revoked credential in memory but failed to persist deletion to {0}", filePath);
        }
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Set.copyOf(store.keySet());
    }

    @Override
    public boolean isEmpty() {
        return store.isEmpty();
    }

    @Override
    public synchronized void flush() {
        try {
            persistToDisk(store);
        } catch (UncheckedIOException exception) {
            LOG.errorv(exception, "Failed to flush data to {0}", filePath);
        }
    }

    @Override
    public synchronized void load() {
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        try {
            Map<K, V> data = objectMapper.readValue(filePath.toFile(), typeReference);
            store.clear();
            store.putAll(data);
            LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
        } catch (JacksonException e) {
            // Starting empty here silently drops all persisted state for this store, which can leave
            // other services (e.g. CloudFormation) referencing resources that now appear missing
            // (see issue #1634). Quarantine the unreadable file and log loudly so the data loss is
            // detectable rather than masquerading as an empty store.
            StorageQuarantine.quarantine(filePath, JacksonExceptions.asIOException(e), LOG);
        }
    }

    @Override
    public synchronized void clear() {
        commit(new ConcurrentHashMap<>());
    }

    private void commit(ConcurrentHashMap<K, V> candidate) {
        persistToDisk(candidate);
        store = candidate;
    }

    private void persistToDisk(Map<K, V> data) {
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), data));
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to persist data to " + filePath,
                    JacksonExceptions.asIOException(exception));
        }
    }
}
