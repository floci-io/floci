package io.floci.aws.services.rds.container;

import com.mysql.cj.conf.ConnectionUrl;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.postgresql.Driver;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RdsBackendConnectorTest {

    @Test
    void connectOpensAgainstTheResolvedEndpointAndCloseReleasesConnectionAndLease() throws Exception {
        AtomicInteger released = new AtomicInteger();
        Connection connection = mock(Connection.class);
        EndpointInfo endpoint = new EndpointInfo("backend.internal", 55432);
        RdsBackendConnector connector = new RdsBackendConnector(
                (runtimeId) -> released::incrementAndGet,
                (runtimeId, engine) -> endpoint,
                (engine, resolved, database, username, password) -> {
                    assertSame(endpoint, resolved);
                    assertEquals("orders", database);
                    return connection;
                });

        try (RdsBackendConnector.BackendConnection backend =
                     connector.connect("runtime-1", DatabaseEngine.POSTGRES, "orders", "u", "p", true)) {
            assertSame(connection, backend.connection());
            assertEquals(0, released.get());
        }

        verify(connection).close();
        assertEquals(1, released.get());
    }

    @Test
    void connectReleasesTheLeaseWhenTheEndpointCannotBeResolved() {
        AtomicInteger released = new AtomicInteger();
        IllegalStateException cause = new IllegalStateException("no active container");
        RdsBackendConnector connector = new RdsBackendConnector(
                (runtimeId) -> released::incrementAndGet,
                (runtimeId, engine) -> {
                    throw cause;
                },
                (engine, endpoint, database, username, password) -> mock(Connection.class));

        RdsBackendConnector.EndpointUnavailableException error = assertThrows(
                RdsBackendConnector.EndpointUnavailableException.class,
                () -> connector.connect("runtime-1", DatabaseEngine.POSTGRES, "orders", "u", "p", true));

        assertSame(cause, error.getCause());
        assertEquals(1, released.get());
    }

    @Test
    void connectReleasesTheLeaseWhenTheOpenFails() {
        AtomicInteger released = new AtomicInteger();
        RdsBackendConnector connector = new RdsBackendConnector(
                (runtimeId) -> released::incrementAndGet,
                (runtimeId, engine) -> new EndpointInfo("backend.internal", 3306),
                (engine, endpoint, database, username, password) -> {
                    throw new SQLException("refused", "08001");
                });

        assertThrows(SQLException.class,
                () -> connector.connect("runtime-1", DatabaseEngine.MYSQL, "app", "u", "p", true));

        assertEquals(1, released.get());
    }

    @Test
    void connectionPropertiesUseEachDriversTimeoutUnit() {
        assertEquals("5", RdsBackendConnector.connectionProperties(DatabaseEngine.POSTGRES, "u", "p")
                .getProperty("connectTimeout"));
        assertEquals("5000", RdsBackendConnector.connectionProperties(DatabaseEngine.MYSQL, "u", "p")
                .getProperty("connectTimeout"));
    }

    @Test
    void buildsMysqlUrl() {
        assertEquals(
                "jdbc:mysql://127.0.0.1:3306/app?useSSL=false&allowPublicKeyRetrieval=true",
                RdsBackendConnector.jdbcUrl(DatabaseEngine.MYSQL, "127.0.0.1", 3306, "app"));
    }

    @Test
    void buildsMariadbUrlUsingMysqlDriver() {
        assertEquals(
                "jdbc:mysql://127.0.0.1:3306/app?useSSL=false&allowPublicKeyRetrieval=true",
                RdsBackendConnector.jdbcUrl(DatabaseEngine.MARIADB, "127.0.0.1", 3306, "app"));
    }

    @Test
    void buildsMysqlUrlRequiringTlsWithoutPublicKeyRetrieval() throws Exception {
        String url = RdsBackendConnector.mysqlJdbcUrlRequiringTls("127.0.0.1", 3306, "app?allowPublicKeyRetrieval=true");
        assertEquals("jdbc:mysql://127.0.0.1:3306/app%3FallowPublicKeyRetrieval%3Dtrue"
                + "?sslMode=REQUIRED&allowPublicKeyRetrieval=false", url);
        ConnectionUrl parsed = ConnectionUrl.getConnectionUrlInstance(url, new Properties());
        assertEquals("app?allowPublicKeyRetrieval=true", parsed.getDatabase());
        assertEquals("REQUIRED", parsed.getOriginalProperties().get("sslMode"));
        assertEquals("false", parsed.getOriginalProperties().get("allowPublicKeyRetrieval"));
    }

    @Test
    void buildsPostgresUrl() {
        assertEquals(
                "jdbc:postgresql://127.0.0.1:5432/app?sslmode=disable",
                RdsBackendConnector.jdbcUrl(DatabaseEngine.POSTGRES, "127.0.0.1", 5432, "app"));
    }

    // Catches the connection-property injection: a database name going into the URL as written let
    // `app?allowLoadLocalInfile=true` add a driver property. Each driver must read back the exact name
    // and nothing else.
    @Test
    void everyDriverReadsBackTheExactDatabaseNameAndNoAddedProperty() throws Exception {
        for (String database : List.of("app?allowLoadLocalInfile=true&autoDeserialize=true", "app&sslmode=require",
                "my db", "a+b", "a%b", "other/app", "a#b", "user@app", "app;x=1", "app:1", "a\\b", "caf\u00e9")) {
            ConnectionUrl mysql = ConnectionUrl.getConnectionUrlInstance(
                    RdsBackendConnector.jdbcUrl(DatabaseEngine.MYSQL, "127.0.0.1", 3306, database), new Properties());
            assertEquals(database, mysql.getDatabase(), "MySQL " + database);
            assertNull(mysql.getMainHost().getHostProperties().get("allowLoadLocalInfile"), "MySQL " + database);
            assertEquals("false", mysql.getMainHost().getHostProperties().get("useSSL"), "MySQL " + database);

            Properties postgres = Driver.parseURL(
                    RdsBackendConnector.jdbcUrl(DatabaseEngine.POSTGRES, "127.0.0.1", 5432, database),
                    new Properties());
            assertEquals(database, postgres.getProperty("PGDBNAME"), "PostgreSQL " + database);
            assertEquals("disable", postgres.getProperty("sslmode"), "PostgreSQL " + database);
        }
    }
}
