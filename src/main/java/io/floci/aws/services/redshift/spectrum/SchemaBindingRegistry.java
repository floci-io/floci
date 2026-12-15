package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.storage.AccountAwareStorageBackend;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

/** Stores the bindings of one kind of external schema, keyed by cluster, database and schema name. */
abstract class SchemaBindingRegistry<B extends SchemaBinding> implements Resettable {
    private static final char SEPARATOR = '|';
    private final AccountAwareStorageBackend<B> bindings;
    private final BiFunction<B, String, B> withDatabaseName;

    /** Lets CDI proxy the application-scoped subclasses; the proxy never reads the field. */
    SchemaBindingRegistry() {
        this.bindings = null;
        this.withDatabaseName = null;
    }

    SchemaBindingRegistry(AccountAwareStorageBackend<B> bindings, BiFunction<B, String, B> withDatabaseName) {
        this.bindings = bindings;
        this.withDatabaseName = withDatabaseName;
    }

    public synchronized void bind(B binding) {
        String key = key(binding.clusterKey(), binding.databaseName(), binding.bindingName());
        if (bindings.getForAccount(binding.accountId(), key).isPresent()) {
            throw new SpectrumSqlException("42P06", "schema \"" + binding.schemaName() + "\" already exists");
        }
        bindings.putForAccount(binding.accountId(), key, binding);
        bindings.flush();
    }

    public synchronized void replace(B binding) {
        bindings.putForAccount(binding.accountId(),
                key(binding.clusterKey(), binding.databaseName(), binding.bindingName()), binding);
        bindings.flush();
    }

    public Optional<B> find(String accountId, String clusterKey, String databaseName, String schemaName) {
        return bindings.getForAccount(accountId, key(clusterKey, databaseName, schemaName));
    }

    public List<B> list(String accountId, String clusterKey, String databaseName) {
        String prefix = prefix(clusterKey, databaseName);
        return bindings.scanForAccount(accountId, key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(SchemaBinding::schemaName)).toList();
    }

    public synchronized void unbind(String accountId, String clusterKey, String databaseName, String schemaName) {
        bindings.deleteForAccount(accountId, key(clusterKey, databaseName, schemaName));
        bindings.flush();
    }

    /** Moves every binding of a renamed database to its new name, so connections to it find them. */
    public synchronized void renameDatabase(String accountId, String clusterKey, String from, String to) {
        renameDatabase(accountId, clusterKey, from, to, List.of());
    }

    /**
     * Moves every binding of {@code from} to {@code to} and removes only those {@code staleAtTarget} entries that
     * were still unchanged at {@code to}, so a concurrent creation in {@code to} after the rename is preserved.
     */
    public synchronized void renameDatabase(String accountId, String clusterKey, String from, String to,
                                            List<B> staleAtTarget) {
        if (from.equals(to)) {
            return;
        }
        List<B> existing = list(accountId, clusterKey, from);
        List<B> stale = staleAtTarget == null ? List.of() : staleAtTarget;
        if (existing.isEmpty() && stale.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (B entry : stale) {
            String targetKey = key(clusterKey, to, entry.bindingName());
            Optional<B> current = bindings.getForAccount(accountId, targetKey);
            if (current.isPresent() && current.get().equals(entry)) {
                bindings.deleteForAccount(accountId, targetKey);
                changed = true;
            }
        }
        for (B binding : existing) {
            B moved = withDatabaseName.apply(binding, to);
            bindings.putForAccount(moved.accountId(),
                    key(moved.clusterKey(), moved.databaseName(), moved.bindingName()), moved);
            bindings.deleteForAccount(accountId, key(clusterKey, from, binding.bindingName()));
            changed = true;
        }
        if (changed) {
            bindings.flush();
        }
    }

    public synchronized void removeCluster(String accountId, String clusterKey) {
        String prefix = prefix(clusterKey);
        for (String key : bindings.keysForAccount(accountId)) {
            if (key.startsWith(prefix)) {
                bindings.deleteForAccount(accountId, key);
            }
        }
        bindings.flush();
    }

    @Override
    public synchronized void clear() {
        bindings.clear();
        bindings.flush();
    }

    private static String key(String clusterKey, String databaseName, String schemaName) {
        return prefix(clusterKey, databaseName) + encode(schemaName);
    }

    private static String prefix(String clusterKey, String databaseName) {
        return prefix(clusterKey) + encode(databaseName) + SEPARATOR;
    }

    private static String prefix(String clusterKey) {
        return encode(clusterKey) + SEPARATOR;
    }

    /** Percent-encodes a component so a quoted identifier containing the separator cannot collide with another key. */
    private static String encode(String component) {
        return URLEncoder.encode(component, StandardCharsets.UTF_8);
    }
}
