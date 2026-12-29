package io.floci.aws.core.common.jdbc;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class JdbcConnectionsTest {

    @Test
    void aServerNotYetAcceptingConnectionsIsWaitedFor() throws SQLException {
        Connection server = mock(Connection.class);
        AtomicInteger attempts = new AtomicInteger();

        Connection opened = JdbcConnections.awaitConnection(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new SQLException("the database system is starting up", "57P03");
            }
            return server;
        }, Duration.ofSeconds(10), Duration.ofMillis(1), true, "The server");

        assertSame(server, opened);
        assertEquals(3, attempts.get());
    }

    @Test
    void aRefusedLoginIsNotRetriedWhenItIsFinal() {
        AtomicInteger attempts = new AtomicInteger();
        long started = System.nanoTime();

        SQLException refused = assertThrows(SQLException.class, () -> JdbcConnections.awaitConnection(() -> {
            attempts.incrementAndGet();
            throw new SQLException("password authentication failed for user \"postgres\"", "28P01");
        }, Duration.ofSeconds(90), Duration.ofMillis(250), true, "The server"));

        assertEquals("28P01", refused.getSQLState());
        assertEquals(1, attempts.get());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "it fails at once");
    }

    @Test
    void aRefusedLoginIsTriedAgainWhenItIsNotFinal() throws SQLException {
        // The wait for a container that trusts its connections.
        Connection server = mock(Connection.class);
        AtomicInteger attempts = new AtomicInteger();

        Connection opened = JdbcConnections.awaitConnection(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new SQLException("role \"dbowner\" does not exist", "28000");
            }
            return server;
        }, Duration.ofSeconds(10), Duration.ofMillis(1), false, "The database");

        assertSame(server, opened);
        assertEquals(3, attempts.get());
    }

    @Test
    void aServerThatNeverAnswersFailsAtTheDeadlineWithItsLastError() {
        AtomicInteger attempts = new AtomicInteger();
        SQLException last = new SQLException("Connection refused", "08001");

        SQLException refused = assertThrows(SQLException.class, () -> JdbcConnections.awaitConnection(() -> {
            attempts.incrementAndGet();
            throw last;
        }, Duration.ofMillis(100), Duration.ofMillis(10), true, "The external PostgreSQL server db.example:5432"));

        assertEquals("The external PostgreSQL server db.example:5432 did not let Floci in within 0 s: Connection"
                + " refused", refused.getMessage());
        assertEquals("08001", refused.getSQLState());
        assertSame(last, refused.getCause());
        assertTrue(attempts.get() > 1, "it was tried again");
    }

    @Test
    void aZeroTimeoutStillTriesOnce() {
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(SQLException.class, () -> JdbcConnections.awaitConnection(() -> {
            attempts.incrementAndGet();
            throw new SQLException("Connection refused", "08001");
        }, Duration.ZERO, JdbcConnections.READY_INTERVAL, true, "The server"));

        assertEquals(1, attempts.get());
    }

    @Test
    void itIsTriedEvery250Milliseconds() {
        assertEquals(Duration.ofMillis(250), JdbcConnections.READY_INTERVAL);
    }
}
