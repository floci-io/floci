package io.floci.aws.core.common.jdbc;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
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
