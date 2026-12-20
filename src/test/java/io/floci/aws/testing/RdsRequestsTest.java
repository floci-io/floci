package io.floci.aws.testing;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RdsRequestsTest {

    @Test
    void whenConnectedRetriesUntilAConnectionAnswers() throws SQLException {
        Connection dropped = mock(Connection.class);
        when(dropped.createStatement()).thenThrow(new SQLException("connection dropped"));
        Connection ready = readyConnection();
        AtomicInteger attempts = new AtomicInteger();

        Connection used = RdsRequests.whenConnected(() -> switch (attempts.incrementAndGet()) {
            case 1 -> throw new SQLException("connection refused");
            case 2 -> dropped;
            default -> ready;
        }, connection -> connection);

        assertSame(ready, used);
        assertEquals(3, attempts.get());
        verify(dropped).close();
        verify(ready).close();
    }

    @Test
    void whenConnectedRunsFailingWorkOnlyOnce() throws SQLException {
        Connection ready = readyConnection();
        AtomicInteger runs = new AtomicInteger();
        SQLException failure = new SQLException("Table 'notes' already exists");

        AssertionError thrown = assertThrows(AssertionError.class,
                () -> RdsRequests.whenConnected(() -> ready, connection -> {
                    runs.incrementAndGet();
                    throw failure;
                }));

        assertSame(failure, thrown.getCause());
        assertEquals(1, runs.get());
        verify(ready).close();
    }

    private static Connection readyConnection() throws SQLException {
        Connection connection = mock(Connection.class);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        return connection;
    }
}
