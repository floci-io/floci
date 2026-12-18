package io.floci.aws.services.rds.container;

import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.rds.model.DatabaseEngine;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Opens a JDBC connection to the container behind an RDS runtime, the way every in-process client of
 * an RDS database does: it enters the {@link RdsBackendGate}, so an auto-paused Aurora Serverless v2
 * cluster resumes and stays awake, resolves the container's current endpoint, and opens the connection
 * with the URL and properties from {@link #jdbcUrl} and {@link #connectionProperties}.
 */
public final class RdsBackendConnector {

    /** Opens the JDBC connection once the gate is entered and the endpoint resolved. */
    @FunctionalInterface
    public interface Opener {
        Connection open(DatabaseEngine engine, EndpointInfo endpoint, String database,
                        String username, String password) throws SQLException;
    }

    /** The backend's endpoint could not be resolved; the gate lease was released. */
    public static final class EndpointUnavailableException extends RuntimeException {
        public EndpointUnavailableException(String runtimeId, RuntimeException cause) {
            super("Could not resolve backend endpoint for RDS runtime " + runtimeId, cause);
        }
    }

    /** A connection and the gate lease that keeps its backend awake; closing closes both. */
    public record BackendConnection(Connection connection, RdsBackendGate.Lease lease) implements AutoCloseable {

        @Override
        public void close() throws SQLException {
            try {
                if (connection != null) {
                    connection.close();
                }
            } finally {
                if (lease != null) {
                    lease.close();
                }
            }
        }
    }

    private final RdsBackendGate gate;
    private final RdsBackendEndpointResolver endpointResolver;
    private final Opener opener;

    public RdsBackendConnector(RdsBackendGate gate, RdsBackendEndpointResolver endpointResolver, Opener opener) {
        this.gate = gate;
        this.endpointResolver = endpointResolver;
        this.opener = opener;
    }

    /**
     * Enters the gate for {@code runtimeId}, resolves its endpoint and opens a connection. With
     * {@code waitForResume=false} a paused backend throws {@link RdsBackendGate.ResumingException}
     * instead of being waited for. On any failure the lease is released before the exception leaves.
     *
     * @throws IllegalStateException when the gate refuses the runtime
     * @throws EndpointUnavailableException when the endpoint cannot be resolved
     */
    public BackendConnection connect(String runtimeId, DatabaseEngine engine, String database,
                                     String username, String password, boolean waitForResume)
            throws InterruptedException, SQLException {
        RdsBackendGate.Lease lease = gate.enterRuntime(runtimeId, waitForResume);
        try {
            EndpointInfo endpoint;
            try {
                endpoint = endpointResolver.resolveBackendEndpoint(runtimeId, engine);
            } catch (RuntimeException e) {
                throw new EndpointUnavailableException(runtimeId, e);
            }
            return new BackendConnection(opener.open(engine, endpoint, database, username, password), lease);
        } catch (SQLException | RuntimeException e) {
            lease.close();
            throw e;
        }
    }

    /** Opens a connection with {@link #jdbcUrl} and {@link #connectionProperties}. */
    public static Connection open(DatabaseEngine engine, EndpointInfo endpoint, String database,
                                  String username, String password) throws SQLException {
        return JdbcConnections.open(jdbcUrl(engine, endpoint.host(), endpoint.port(), database),
                connectionProperties(engine, username, password));
    }

    /**
     * The JDBC URL for {@code database}, the name encoded by {@link #databasePath}, as AWS passes the name to
     * the engine as an identifier. A name the engine does not know is then the engine's error.
     *
     * @throws IllegalArgumentException for an engine no in-process client connects to
     */
    public static String jdbcUrl(DatabaseEngine engine, String host, int port, String database) {
        return switch (engine) {
            case MYSQL, MARIADB -> "jdbc:mysql://" + host + ":" + port + "/" + databasePath(database)
                    + "?useSSL=false&allowPublicKeyRetrieval=true";
            case POSTGRES -> "jdbc:postgresql://" + host + ":" + port + "/" + databasePath(database)
                    + "?sslmode=disable";
            case SQLSERVER -> throw new IllegalArgumentException(
                    "In-process JDBC connections are not supported for SQL Server");
        };
    }

    /**
     * The MySQL JDBC URL for {@code database} with TLS required and public key retrieval off, for a client that
     * sends credentials it does not own. The password then travels inside TLS, so {@code caching_sha2_password}
     * needs no unauthenticated RSA key exchange. The MySQL server generates its certificate itself, so there is no
     * trust material to verify it against: the channel is encrypted, not authenticated.
     */
    public static String mysqlJdbcUrlRequiringTls(String host, int port, String database) {
        return "jdbc:mysql://" + host + ":" + port + "/" + databasePath(database)
                + "?sslMode=REQUIRED&allowPublicKeyRetrieval=false";
    }

    /**
     * {@code database} percent-encoded as a JDBC URL path, so that both drivers read back exactly the name given
     * and nothing in it can start, add or override a connection property. {@link URLEncoder} writes a literal
     * {@code +} as {@code %2B} and a space as {@code +}, which is replaced by {@code %20}: both drivers decode a
     * bare {@code +} in the path as a space.
     */
    private static String databasePath(String database) {
        return URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The user, password and connect timeout, in the unit each driver expects. */
    public static Properties connectionProperties(DatabaseEngine engine, String username, String password) {
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", connectTimeout(engine));
        return properties;
    }

    private static String connectTimeout(DatabaseEngine engine) {
        // MySQL Connector/J expects milliseconds; the PostgreSQL driver expects seconds.
        return switch (engine) {
            case MYSQL, MARIADB, SQLSERVER -> "5000";
            case POSTGRES -> "5";
        };
    }
}
