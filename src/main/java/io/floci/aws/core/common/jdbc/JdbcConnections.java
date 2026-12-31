package io.floci.aws.core.common.jdbc;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;

/**
 * Opens JDBC connections to the PostgreSQL and MySQL servers Floci runs, through the driver
 * classes themselves rather than {@link DriverManager}.
 *
 * <p>DriverManager hands a caller only a driver that the caller's own class loader defines, and
 * finds drivers through ServiceLoader once, from whichever loader first asks. When Quarkus loads
 * the application again (each test profile does), the new loader never registers a driver, and
 * every lookup fails with "No suitable driver". Calling the driver directly has no such lookup.
 * Other URLs (H2 in unit tests) still go through DriverManager.
 */
public final class JdbcConnections {

    private JdbcConnections() {
    }

    /** Builds a {@code jdbc:postgresql://} URL with an optional query string. */
    public static String postgresUrl(String host, int port, String database, String query) {
        String base = "jdbc:postgresql://" + host + ":" + port + "/" + database;
        return query == null || query.isBlank() ? base : base + "?" + query;
    }

    /**
     * {@code database} percent-encoded as a JDBC URL path, so that both drivers read back exactly the name given
     * and nothing in it can start, add or override a connection property. {@link URLEncoder} writes a literal
     * {@code +} as {@code %2B} and a space as {@code +}, which is replaced by {@code %20}: both drivers decode a
     * bare {@code +} in the path as a space.
     */
    public static String encodeDatabasePath(String database) {
        return URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A connection to {@code url} with the {@code user} and {@code password} properties. */
    public static Connection open(String url, String user, String password) throws SQLException {
        Properties properties = new Properties();
        if (user != null) {
            properties.setProperty("user", user);
        }
        if (password != null) {
            properties.setProperty("password", password);
        }
        return open(url, properties);
    }

    /** A connection to {@code url}, with any credentials in the URL itself. */
    public static Connection open(String url) throws SQLException {
        return open(url, new Properties());
    }

    /** A connection to {@code url} with {@code properties}. */
    public static Connection open(String url, Properties properties) throws SQLException {
        Driver driver = driverFor(url);
        if (driver == null) {
            return DriverManager.getConnection(url, properties);
        }
        Connection connection = driver.connect(url, properties);
        if (connection == null) {
            throw new SQLException("No suitable driver found for " + url, "08001");
        }
        return connection;
    }

    /** How often {@link #awaitConnection} tries again. */
    public static final Duration READY_INTERVAL = Duration.ofMillis(250);

    /** Opens a connection to a server {@link #awaitConnection} waits for. */
    @FunctionalInterface
    public interface Connector {
        Connection open() throws SQLException;
    }

    /**
     * A connection from {@code connector}, tried again every {@code interval} until {@code timeout}
     * has passed, so a server still starting is waited for. It is tried at least once. With
     * {@code refusedLoginIsFinal}, a refused login (SQLSTATE class 28) is thrown at once, as waiting
     * would not change a wrong password; otherwise it is tried again like any other failure. Past
     * the deadline, the last failure is thrown, with its SQLSTATE, under {@code what}: for example
     * "The database did not let Floci in within 90 s: ...".
     */
    public static Connection awaitConnection(Connector connector, Duration timeout, Duration interval,
                                             boolean refusedLoginIsFinal, String what) throws SQLException {
        Instant deadline = Instant.now().plus(timeout);
        while (true) {
            SQLException last;
            try {
                return connector.open();
            } catch (SQLException e) {
                if (refusedLoginIsFinal && e.getSQLState() != null && e.getSQLState().startsWith("28")) {
                    throw e;
                }
                last = e;
            }
            if (Instant.now().plus(interval).isAfter(deadline)) {
                throw new SQLException(what + " did not let Floci in within " + timeout.toSeconds() + " s: "
                        + last.getMessage(), last.getSQLState(), last);
            }
            try {
                Thread.sleep(interval.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                SQLException stopped = new SQLException("Interrupted while waiting: " + what, interrupted);
                stopped.addSuppressed(last);
                throw stopped;
            }
        }
    }

    private static Driver driverFor(String url) {
        if (url.startsWith("jdbc:postgresql:")) {
            return Postgres.DRIVER;
        }
        if (url.startsWith("jdbc:mysql:")) {
            return MySql.DRIVER;
        }
        return null;
    }

    private static final class Postgres {
        // Qualified: PgJDBC's class is also named Driver, which clashes with the imported java.sql.Driver.
        static final Driver DRIVER = new org.postgresql.Driver();
    }

    private static final class MySql {
        static {
            // Connector/J reads this once, in the static initializer that otherwise starts its
            // abandoned connection cleanup thread, so it is set before the driver class loads.
            System.setProperty("com.mysql.cj.disableAbandonedConnectionCleanup", "true");
        }

        static final Driver DRIVER = newMySqlDriver();

        private static Driver newMySqlDriver() {
            try {
                // Qualified: Connector/J's class is also named Driver, which clashes with the imported java.sql.Driver.
                return new com.mysql.cj.jdbc.Driver();
            } catch (SQLException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }
}
