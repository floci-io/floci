package io.floci.aws.services.aps;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The workspaces' logging and query logging configurations, under the keys {@link ApsService} gives a workspace. They
 * are stored apart from the rest of a workspace so {@link CortexLogShipper} reads where a tenant's events go without
 * the service that writes them, which itself reaches Cortex.
 */
@ApplicationScoped
public class ApsLoggingStore {

    private final StorageBackend<String, LoggingConfiguration> logging;
    private final StorageBackend<String, QueryLoggingConfiguration> queryLogging;

    @Inject
    public ApsLoggingStore(StorageFactory storageFactory) {
        this.logging = storageFactory.create("aps", "aps-logging-configurations.json",
                new TypeReference<Map<String, LoggingConfiguration>>() {});
        this.queryLogging = storageFactory.create("aps", "aps-query-logging-configurations.json",
                new TypeReference<Map<String, QueryLoggingConfiguration>>() {});
    }

    StorageBackend<String, LoggingConfiguration> logging() {
        return logging;
    }

    StorageBackend<String, QueryLoggingConfiguration> queryLogging() {
        return queryLogging;
    }

    /** The logging configuration of workspace {@code workspaceId} of {@code accountId}, in whichever Region it is. */
    Optional<LoggingConfiguration> loggingOf(String accountId, String workspaceId) {
        return ofWorkspace(logging, accountId, workspaceId);
    }

    /** The query logging configuration of workspace {@code workspaceId} of {@code accountId}, as {@link #loggingOf}. */
    Optional<QueryLoggingConfiguration> queryLoggingOf(String accountId, String workspaceId) {
        return ofWorkspace(queryLogging, accountId, workspaceId);
    }

    private static <T> Optional<T> ofWorkspace(StorageBackend<String, T> store, String accountId, String workspaceId) {
        List<T> values = AccountAwareStorageBackend.scanInAccount(store, accountId,
                key -> ApsService.isWorkspaceKey(key, workspaceId));
        // A workspace ID is Floci's own UUID, unique across Regions, so at most one key names it.
        return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
    }
}
