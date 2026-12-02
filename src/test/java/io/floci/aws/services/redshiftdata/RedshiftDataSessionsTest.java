package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ResourceLock(ParallelLocks.PORTS)
class RedshiftDataSessionsTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final RedshiftDataSessions.Scope OWNER = new RedshiftDataSessions.Scope("000000000000", "us-east-1", "caller");
    private static final RedshiftDataResourceResolver.DatabaseTarget TARGET = new RedshiftDataResourceResolver.DatabaseTarget(
            "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse", "localhost", 5439, "dev", "admin", "password");

    @Test
    void snapshotsKeepSessionsRetiredDuringTheLiveScan() throws Exception {
        Clock clock = mock(Clock.class);
        Instant now = Instant.parse("2026-10-29T00:00:00Z");
        when(clock.instant()).thenReturn(now);
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(clock)) {
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenAnswer(invocation -> mock(Connection.class));
            List<RedshiftDataSessions.Reservation> closing = new ArrayList<>();
            for (int n = 0; n < 64; n++) {
                RedshiftDataSessions.Reservation first = sessions.reserve(OWNER,
                        request().put("SessionKeepAliveSeconds", 60), TARGET);
                first.admitted();
                first.connection(factory);
                first.finish();
                RedshiftDataSessions.Reservation last = sessions.reserve(OWNER,
                        MAPPER.createObjectNode().put("SessionId", first.id()).put("SessionKeepAliveSeconds", 0), TARGET);
                last.admitted();
                closing.add(last);
            }
            AtomicInteger reads = new AtomicInteger();
            when(clock.instant()).thenAnswer(invocation -> {
                // The sweep reads each live session's deadline. Close them at the first live metadata read,
                // after the original implementation copied history but before it finishes scanning live sessions.
                if (reads.incrementAndGet() == closing.size() + 1) {
                    closing.forEach(RedshiftDataSessions.Reservation::finish);
                }
                return now;
            });

            List<RedshiftDataSessions.SessionInfo> snapshot = sessions.snapshots();

            assertEquals(closing.size(), snapshot.size(), "Retirement must not hide a session from both maps");
            assertTrue(snapshot.stream().allMatch(info -> "CLOSED".equals(info.status())));
            assertEquals(closing.size(), sessions.snapshots().size());
        }
    }

    @Test
    void failedConnectionOpeningCannotAdmitAReplacementReservation() throws Exception {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC());
             ExecutorService workers = Executors.newFixedThreadPool(2)) {
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenThrow(new SQLException("connection refused", "08001"));
            for (int attempt = 0; attempt < 2000; attempt++) {
                RedshiftDataSessions.Reservation first = sessions.reserve(OWNER,
                        request().put("SessionKeepAliveSeconds", 60), TARGET);
                first.admitted();
                assertThrows(SQLException.class, () -> first.connection(factory));
                ObjectNode reuse = MAPPER.createObjectNode().put("SessionId", first.id());
                CountDownLatch start = new CountDownLatch(1);
                Future<?> finishing = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    first.finish();
                    return null;
                });
                Future<Boolean> admitted = workers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    while (!Thread.currentThread().isInterrupted()) {
                        try {
                            sessions.reserve(OWNER, reuse, TARGET);
                            return true;
                        } catch (AwsException expected) {
                            if ("ResourceNotFoundException".equals(expected.getErrorCode())) {
                                return false;
                            }
                            assertEquals("ValidationException", expected.getErrorCode());
                            Thread.onSpinWait();
                        }
                    }
                    return false;
                });
                start.countDown();
                try {
                    assertFalse(admitted.get(5, TimeUnit.SECONDS), "A failed session admitted a new query at attempt " + attempt);
                    finishing.get(5, TimeUnit.SECONDS);
                } finally {
                    admitted.cancel(true);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clearSurfacesUnexpectedCleanupFailuresAndStillClosesOtherConnections(boolean unchecked) throws Exception {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC())) {
            Connection broken = mock(Connection.class);
            Connection healthy = mock(Connection.class);
            Throwable failure = unchecked ? new IllegalStateException("close failed") : new SQLException("close failed", "08006");
            doThrow(failure).when(broken).close();
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(broken, healthy);
            for (int n = 0; n < 2; n++) {
                RedshiftDataSessions.Reservation reservation = sessions.reserve(OWNER,
                        request().put("SessionKeepAliveSeconds", 60), TARGET);
                reservation.admitted();
                reservation.connection(factory);
                reservation.finish();
            }
            RuntimeException observed = assertThrows(RuntimeException.class, sessions::clear);
            assertSame(failure, observed.getCause());
            verify(healthy).close();
        }
    }

    @Test
    void alreadyClosedConnectionIsABenignCleanupOutcome() throws Exception {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC())) {
            Connection connection = mock(Connection.class);
            doThrow(new SQLException("connection already closed", "08003")).when(connection).close();
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(connection);
            RedshiftDataSessions.Reservation reservation = sessions.reserve(OWNER,
                    request().put("SessionKeepAliveSeconds", 60), TARGET);
            reservation.admitted();
            reservation.connection(factory);
            reservation.finish();
            assertDoesNotThrow(sessions::clear);
            verify(connection).close();
        }
    }

    @Test
    void clearClosesAConnectionThatFinishesOpeningAfterReset() throws Exception {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC());
             ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Connection connection = mock(Connection.class);
            CountDownLatch opening = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenAnswer(invocation -> {
                opening.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return connection;
            });
            RedshiftDataSessions.Reservation reservation = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            reservation.admitted();
            Future<Connection> late = worker.submit(() -> reservation.connection(factory));
            try {
                assertTrue(opening.await(5, TimeUnit.SECONDS));
                sessions.clear();
                release.countDown();
                assertThrows(ExecutionException.class, () -> late.get(5, TimeUnit.SECONDS));
                verify(connection).close();
                assertThrows(AwsException.class, () -> sessions.find(OWNER, reservation.id()));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void idleDeadlineStartsAfterCompletionAndUnspecifiedTimeoutIsRetained() throws Exception {
        ManualClock clock = new ManualClock(Instant.parse("2026-10-24T00:00:00Z"));
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(clock)) {
            Connection connection = mock(Connection.class);
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(connection);
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            first.admitted();
            first.connection(factory);
            clock.advance(Duration.ofSeconds(20));
            sessions.sweep();
            verify(connection, never()).close();
            first.finish();
            clock.advance(Duration.ofSeconds(9));
            ObjectNode reuse = MAPPER.createObjectNode().put("SessionId", first.id());
            RedshiftDataSessions.Reservation next = sessions.reserve(OWNER, reuse, TARGET);
            next.admitted();
            assertSame(connection, next.connection(factory));
            next.finish();
            clock.advance(Duration.ofSeconds(9));
            assertNotNull(sessions.find(OWNER, first.id()));
            clock.advance(Duration.ofSeconds(1));
            sessions.sweep();
            verify(connection).close();
            assertThrows(AwsException.class, () -> sessions.find(OWNER, first.id()));
        }
    }

    @Test
    void busySessionsRejectNewWorkAndFailedAdmissionDoesNotExtendIdleTime() throws Exception {
        ManualClock clock = new ManualClock(Instant.parse("2026-10-24T00:00:00Z"));
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(clock)) {
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(mock(Connection.class));
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            first.admitted();
            first.connection(factory);
            ObjectNode reuse = MAPPER.createObjectNode().put("SessionId", first.id());
            assertThrows(AwsException.class, () -> sessions.reserve(OWNER, reuse, TARGET));
            first.finish();
            clock.advance(Duration.ofSeconds(9));
            RedshiftDataSessions.Reservation rejected = sessions.reserve(OWNER, reuse.put("SessionKeepAliveSeconds", 100), TARGET);
            rejected.abort();
            clock.advance(Duration.ofSeconds(1));
            assertThrows(AwsException.class, () -> sessions.find(OWNER, first.id()));
        }
    }

    @Test
    void sessionsAreScopedToAccountRegionAndCaller() throws Exception {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC())) {
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            for (RedshiftDataSessions.Scope foreign : new RedshiftDataSessions.Scope[]{
                    new RedshiftDataSessions.Scope("111111111111", "us-east-1", "caller"),
                    new RedshiftDataSessions.Scope("000000000000", "us-west-2", "caller"),
                    new RedshiftDataSessions.Scope("000000000000", "us-east-1", "another-caller")}) {
                assertThrows(AwsException.class, () -> sessions.find(foreign, first.id()));
            }
            assertNotNull(sessions.find(OWNER, first.id()));
            first.abort();
        }
    }

    @Test
    void anOpenSessionGivesItsOwnerTheTargetItRunsOn() throws Exception {
        ManualClock clock = new ManualClock(Instant.parse("2026-10-24T00:00:00Z"));
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(clock)) {
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(mock(Connection.class));
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            first.admitted();
            first.connection(factory);
            first.finish();
            assertEquals(Optional.of(TARGET.arn()), sessions.targetArn(OWNER, first.id()));
            assertEquals(Optional.empty(), sessions.targetArn(
                    new RedshiftDataSessions.Scope("000000000000", "us-east-1", "another-caller"), first.id()));
            assertEquals(Optional.empty(), sessions.targetArn(OWNER, "00000000-0000-0000-0000-000000000000"));
            clock.advance(Duration.ofSeconds(11));
            assertEquals(Optional.empty(), sessions.targetArn(OWNER, first.id()));
        }
    }

    @Test
    void zeroTimeoutClosesTheSessionAfterItsLastQuery() throws Exception {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC())) {
            Connection connection = mock(Connection.class);
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(connection);
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            first.admitted();
            first.connection(factory);
            first.finish();
            RedshiftDataSessions.Reservation last = sessions.reserve(OWNER,
                    MAPPER.createObjectNode().put("SessionId", first.id()).put("SessionKeepAliveSeconds", 0), TARGET);
            last.admitted();
            last.connection(factory);
            last.finish();
            verify(connection).close();
            assertThrows(AwsException.class, () -> sessions.find(OWNER, first.id()));
        }
    }

    @Test
    void absoluteDeadlineClosesAnActiveConnectionAndCannotBeExtended() throws Exception {
        ManualClock clock = new ManualClock(Instant.parse("2026-10-24T00:00:00Z"));
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(clock)) {
            Connection connection = mock(Connection.class);
            RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
            when(factory.open(any())).thenReturn(connection);
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 86400), TARGET);
            first.admitted();
            RedshiftDataExecution execution = new RedshiftDataExecution(0);
            first.bind(execution);
            first.connection(factory);
            clock.advance(Duration.ofHours(24));
            sessions.sweep();
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(connection).close());
            execution.completed();
            assertThrows(AwsException.class, () -> sessions.find(OWNER, first.id()));
        }
    }

    @Test
    void sessionLimitIsSharedAcrossCallersAndAbortedReservationsReleaseCapacity() {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC())) {
            RedshiftDataSessions.Reservation first = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET);
            for (int n = 1; n < 500; n++) {
                sessions.reserve(new RedshiftDataSessions.Scope("000000000000", "us-east-1", "caller-" + n),
                        request().put("SessionKeepAliveSeconds", 10), TARGET);
            }
            AwsException full = assertThrows(AwsException.class, () -> sessions.reserve(OWNER,
                    request().put("SessionKeepAliveSeconds", 10), TARGET));
            assertEquals("ActiveSessionsExceededException", full.getErrorCode());
            first.abort();
            assertNotNull(sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 10), TARGET));
        }
    }

    private static ObjectNode request() {
        return MAPPER.createObjectNode().put("ClusterIdentifier", "warehouse").put("Database", "dev").put("DbUser", "admin");
    }

    @Test
    void failedAdmissionCreatesNoHistoryAndClosedHistoryDoesNotConsumeCapacity() {
        try (RedshiftDataSessions sessions = new RedshiftDataSessions(Clock.systemUTC())) {
            RedshiftDataSessions.Reservation rejected = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 60), TARGET);
            rejected.abort();
            assertTrue(sessions.snapshots().isEmpty());
            for (int n = 0; n < 501; n++) {
                RedshiftDataSessions.Reservation reservation = sessions.reserve(OWNER,
                        request().put("SessionKeepAliveSeconds", 60), TARGET);
                reservation.admitted();
                reservation.finish();
            }
            assertEquals(501, sessions.snapshots().size());
            assertTrue(sessions.snapshots().stream().allMatch(info -> "CLOSED".equals(info.status())));
            RedshiftDataSessions.Reservation next = sessions.reserve(OWNER, request().put("SessionKeepAliveSeconds", 60), TARGET);
            next.abort();
            sessions.clear();
            assertTrue(sessions.snapshots().isEmpty());
        }
    }
}
