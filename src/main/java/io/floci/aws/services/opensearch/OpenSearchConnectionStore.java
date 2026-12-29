package io.floci.aws.services.opensearch;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Peer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;

/**
 * The cross-cluster connections, each kept by the account of its local domain. A caller holds this object's monitor
 * for as long as what it read has to stay true.
 */
@ApplicationScoped
public class OpenSearchConnectionStore {

    private final AccountAwareStorageBackend<CrossClusterConnection> connections;

    @Inject
    public OpenSearchConnectionStore(StorageFactory storageFactory) {
        this.connections = storageFactory.create("opensearch", "opensearch-connections.json",
                new TypeReference<Map<String, CrossClusterConnection>>() {});
    }

    List<CrossClusterConnection> all() {
        return connections.scanAllAccounts();
    }

    void put(CrossClusterConnection connection) {
        connections.putForAccount(connection.local().ownerId(), connection.id(), connection);
    }

    void delete(CrossClusterConnection connection) {
        connections.deleteForAccount(connection.local().ownerId(), connection.id());
    }

    /** The connections of a domain that wait for their acceptance or are in use. */
    List<CrossClusterConnection> live(Peer domain) {
        return all().stream().filter(connection -> connection.live()
                && (domain.equals(connection.local()) || domain.equals(connection.remote()))).toList();
    }

    /** Runs {@code action} unless a live connection leads from or to the domain; false when one does. */
    synchronized boolean unlessConnected(Peer domain, Runnable action) {
        if (!live(domain).isEmpty()) {
            return false;
        }
        action.run();
        return true;
    }
}
