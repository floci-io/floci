package io.floci.aws.testing;

import io.floci.aws.services.redshift.RedshiftConnections;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** A Docker-backed Redshift cluster for tests that need the cluster's own PostgreSQL. */
public final class RedshiftTestCluster implements AutoCloseable {

    public static final String MASTER_USER = "admin";
    public static final String PASSWORD = "Secret123";

    private final RedshiftService service;
    private final Cluster cluster;

    private RedshiftTestCluster(RedshiftService service, Cluster cluster) {
        this.service = service;
        this.cluster = cluster;
    }

    public static RedshiftTestCluster create(RedshiftService service, String prefix) {
        String id = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            return new RedshiftTestCluster(service, service.createCluster(id, "dc2.large", MASTER_USER, PASSWORD));
        } catch (RuntimeException failure) {
            deleteWhatTheFailedCreateLeft(service, id, failure);
            throw failure;
        }
    }

    /**
     * The service rolls a failed create back itself, so a cluster is still there only when it could not, or when
     * the create failed after the cluster had started. The caller has no handle to close then.
     */
    private static void deleteWhatTheFailedCreateLeft(RedshiftService service, String id, RuntimeException failure) {
        try {
            boolean left = service.describeClusters(null).stream()
                    .anyMatch(cluster -> id.equals(cluster.getClusterIdentifier()));
            if (left) {
                service.deleteCluster(id);
            }
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    public String identifier() {
        return cluster.getClusterIdentifier();
    }

    public String jdbcUrl() {
        return RedshiftConnections.jdbcUrl(cluster);
    }

    /** The JDBC URL of another database of the cluster, such as one a test created. */
    public String jdbcUrl(String database) {
        return RedshiftConnections.jdbcUrl(cluster, database);
    }

    /** Opens a connection as {@code user}, waiting for the cluster to accept connections first. */
    public Connection connect(String user) throws SQLException {
        return connect(user, null);
    }

    /** Opens a connection with the requested query mode, or the driver's default when it is null. */
    public Connection connect(String user, String queryMode) throws SQLException {
        String url = jdbcUrl() + (queryMode == null ? "" : "?preferQueryMode=" + queryMode);
        return RedshiftConnections.waitForConnection(url, user, PASSWORD);
    }

    @Override
    public void close() {
        service.deleteCluster(identifier());
    }
}
