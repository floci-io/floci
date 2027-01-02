package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.redshift.RedshiftAuditLogPublisher;
import io.floci.aws.services.redshift.model.Cluster;
import org.awaitility.Awaitility;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedshiftDataAuditTest {

    @ParameterizedTest
    @CsvSource({"COMMIT,false", "END,false", "COMMIT,true", "END,true",
            "/* outer /* inner */ comment */ COMMIT WORK,true"})
    void explicitBatchCommitRejectsCancellationDuringAndAfterCommit(String command, boolean sameEntry) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            PreparedStatement create = mock(PreparedStatement.class);
            PreparedStatement commit = mock(PreparedStatement.class);
            PreparedStatement tail = mock(PreparedStatement.class);
            CountDownLatch committing = new CountDownLatch(1);
            CountDownLatch releaseCommit = new CountDownLatch(1);
            CountDownLatch runningTail = new CountDownLatch(1);
            CountDownLatch releaseTail = new CountDownLatch(1);
            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                return sql.contains("CREATE USER") ? create : sql.contains("SELECT") ? tail : commit;
            });
            when(commit.execute()).thenAnswer(invocation -> {
                committing.countDown();
                assertTrue(releaseCommit.await(5, TimeUnit.SECONDS));
                return false;
            });
            when(tail.execute()).thenAnswer(invocation -> {
                runningTail.countDown();
                assertTrue(releaseTail.await(5, TimeUnit.SECONDS));
                return false;
            });
            ObjectNode request = sameEntry
                    ? fixture.batchRequest("CREATE USER alice", command + "; SELECT 1")
                    : fixture.batchRequest("CREATE USER alice", command, "SELECT 1");
            request.remove("WaitTimeSeconds");
            String id = fixture.service.batchExecuteStatement(request, "us-east-1").path("Id").asString();
            ObjectNode identifier = fixture.mapper.createObjectNode().put("Id", id);
            try {
                assertTrue(committing.await(5, TimeUnit.SECONDS));
                assertFalse(fixture.service.cancelStatement(identifier).path("Status").asBoolean(),
                        "cancellation must be rejected while an explicit commit is running");
                releaseCommit.countDown();
                assertTrue(runningTail.await(5, TimeUnit.SECONDS));
                assertFalse(fixture.service.cancelStatement(identifier).path("Status").asBoolean(),
                        "cancellation must be rejected after an explicit commit succeeds");
            } finally {
                releaseCommit.countDown();
                releaseTail.countDown();
            }
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertEquals("FINISHED", fixture.service.describeStatement(identifier).path("Status").asString()));
            assertEquals(List.of("alice"), fixture.loggedUsers());
        }
    }

    @Test
    void commentedUserDdlProducesUserAndActivityRecords() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.execute("/* migration */ CREATE /* change */ USER alice PASSWORD 'secret'");
            assertTrue(fixture.records("userlog").stream().anyMatch(line -> line.contains(",alice,,Create,")),
                    fixture.events.toString());
            assertTrue(fixture.records("useractivitylog").stream().allMatch(line -> !line.contains("secret")));
        }
    }

    @Test
    void batchPublishesAttemptedSqlAndUserChangesOnlyAfterCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.batch("CREATE USER alice PASSWORD 'secret'", "SELECT 1");
            assertEquals(2, fixture.records("useractivitylog").size());
            assertEquals(1, fixture.records("userlog").size());
            fixture.events.clear();

            fixture.batch("CREATE USER bob PASSWORD 'secret'", "SELECT * FROM missing", "SELECT 3");
            assertEquals(2, fixture.records("useractivitylog").size());
            assertTrue(fixture.records("userlog").isEmpty(), fixture.events.toString());
        }
    }

    @Test
    void batchSavepointRollbackDoesNotLogDiscardedUsers() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            fixture.assertFinished(fixture.batch("SAVEPOINT s", "CREATE USER bob PASSWORD 'secret'", "ROLLBACK TO s"));
            assertTrue(fixture.records("userlog").isEmpty());
            assertEquals(3, fixture.records("useractivitylog").size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ROLLBACK TO s", "ROLLBACK WORK TO SAVEPOINT s", "-- comment\r rOlLbAcK To s"
    })
    void batchSavepointRollbackPreservesEarlierChanges(String rollback) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            fixture.assertFinished(fixture.batch("CREATE USER kept", "SAVEPOINT s", "CREATE USER discarded", rollback));
            assertEquals(List.of("kept"), fixture.loggedUsers());
        }
    }

    @Test
    void batchTracksNestedRepeatedAndReleasedSavepointsInsideOneEntry() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            String sql = "; CREATE USER kept; SAVEPOINT s; CREATE USER discarded; SAVEPOINT s; CREATE USER nested; "
                    + "ROLLBACK TO s; RELEASE SAVEPOINT s; ROLLBACK TO s; "
                    + "CREATE USER repeated; ROLLBACK TO s; CREATE USER after_rollback";
            ObjectNode response = fixture.batch(sql);
            fixture.assertFinished(response);
            assertEquals(List.of("kept", "after_rollback"), fixture.loggedUsers());
            verify(connection).prepareStatement(" CREATE USER kept");
            assertEquals(sql, fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", response.path("Id").asString())).path("SubStatements").get(0).path("QueryString").asString());
        }
    }

    @Test
    void releasingSavepointRetainsChangesForTheFinalCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            fixture.assertFinished(fixture.batch("SAVEPOINT s", "CREATE USER kept", "RELEASE s"));
            assertEquals(List.of("kept"), fixture.loggedUsers());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLLBACK", "ABORT"})
    void batchRollbackDiscardsOnlyChangesSinceTheLastCommit(String rollback) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            fixture.assertFinished(fixture.batch("CREATE USER committed", "COMMIT", "CREATE USER discarded",
                    rollback, "CREATE USER final_commit"));
            assertEquals(List.of("committed", "final_commit"), fixture.loggedUsers());
        }
    }

    @Test
    void failedBatchStillLogsChangesCommittedByAnEarlierStatement() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            when(connection.prepareStatement("SELECT broken")).thenThrow(new SQLException("broken", "42P01"));
            ObjectNode response = fixture.batch("CREATE USER committed", "END", "CREATE USER discarded", "SELECT broken");
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", response.path("Id").asString())).path("Status").asString());
            assertEquals(List.of("committed"), fixture.loggedUsers());
        }
    }

    @Test
    void anAutoCommitBatchLogsTheUserChangesOfEveryEntryThatCommitted() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            when(connection.prepareStatement(" SELECT broken")).thenThrow(new SQLException("broken", "42P01"));
            ObjectNode request = fixture.batchRequest("CREATE USER before", "CREATE USER discarded; SELECT broken",
                    "CREATE USER after").put("ExecutionMode", "AUTO_COMMIT");
            ObjectNode response = fixture.service.batchExecuteStatement(request, "us-east-1");
            assertEquals("Failed SubQueries: [2]", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", response.path("Id").asString())).path("Error").asString());
            assertEquals(List.of("before", "after"), fixture.loggedUsers());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE USER kept", "CREATE USER kept; COMMIT"})
    void anAutoCommitBatchCanBeCancelledBetweenItsCommits(String committed) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            PreparedStatement waiting = mock(PreparedStatement.class);
            CountDownLatch running = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(connection.prepareStatement("SELECT 2")).thenReturn(waiting);
            when(waiting.execute()).thenAnswer(invocation -> {
                running.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                throw new SQLException("canceling statement due to user request", "57014");
            });
            ObjectNode request = fixture.batchRequest(committed, "SELECT 2", "CREATE USER never_run")
                    .put("ExecutionMode", "AUTO_COMMIT");
            request.remove("WaitTimeSeconds");
            ObjectNode identifier = fixture.mapper.createObjectNode().put("Id",
                    fixture.service.batchExecuteStatement(request, "us-east-1").path("Id").asString());
            try {
                assertTrue(running.await(5, TimeUnit.SECONDS));
                assertTrue(fixture.service.cancelStatement(identifier).path("Status").asBoolean());
            } finally {
                release.countDown();
            }
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals("ABORTED",
                    fixture.service.describeStatement(identifier).path("Status").asString()));
            assertEquals(2, fixture.service.describeStatement(identifier).path("SubStatements").size());
            assertEquals(List.of("kept"), fixture.loggedUsers());
        }
    }

    @Test
    void commitBeforeAnErrorInsideTheSameEntryRetainsCommittedAuditRecords() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            when(connection.prepareStatement(" SELECT broken")).thenThrow(new SQLException("broken", "42P01"));
            ObjectNode response = fixture.batch("CREATE USER committed", "COMMIT; SELECT broken");
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", response.path("Id").asString())).path("Status").asString());
            assertEquals(List.of("committed"), fixture.loggedUsers());
        }
    }

    @Test
    void batchSavepointRollbackRetainsPendingChangesFromTheSession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER kept");
            ObjectNode request = fixture.sessionBatchRequest(session, "SAVEPOINT s", "CREATE USER discarded",
                    "ROLLBACK TO s");
            fixture.assertFinished(fixture.service.batchExecuteStatement(request, "us-east-1"));
            assertEquals(List.of("kept"), fixture.loggedUsers());
        }
    }

    @Test
    void batchRollbackCanUseSavepointCreatedByAnEarlierSessionStatement() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER kept");
            fixture.reuse(session, "SAVEPOINT s");
            fixture.reuse(session, "CREATE USER discarded");
            ObjectNode request = fixture.sessionBatchRequest(session, "ROLLBACK TO s");
            fixture.assertFinished(fixture.service.batchExecuteStatement(request, "us-east-1"));
            assertEquals(List.of("kept"), fixture.loggedUsers());
        }
    }

    @Test
    void transactionKeywordsInsideCommentsAndLiteralsDoNotRejectBatch() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode response = fixture.batch("/* ROLLBACK */ SELECT 'SAVEPOINT s; COMMIT'", "SELECT 2");
            ObjectNode description = fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", response.path("Id").asString()));
            assertEquals("FINISHED", description.path("Status").asString(), description.toString());
            assertEquals(2, fixture.records("useractivitylog").size());
        }
    }

    @Test
    void retainedSessionPublishesUserChangesOnCommitAndDiscardsThemOnRollback() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER alice PASSWORD 'secret'");
            assertTrue(fixture.records("userlog").isEmpty());
            fixture.reuse(session, "COMMIT");
            assertEquals(1, fixture.records("userlog").size(), fixture.events.toString());
            fixture.events.clear();
            fixture.reuse(session, "BEGIN");
            fixture.reuse(session, "CREATE USER bob PASSWORD 'secret'");
            fixture.reuse(session, "ROLLBACK");
            assertTrue(fixture.records("userlog").isEmpty());
            fixture.reuse(session, "BEGIN");
            fixture.reuse(session, "CREATE USER carol PASSWORD 'secret'");
            fixture.reuse(session, "SELECT * FROM missing");
            fixture.reuse(session, "COMMIT");
            assertTrue(fixture.records("userlog").isEmpty());
        }
    }

    @Test
    void autoCommitBatchPreservesPendingChangesUntilSessionCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER before");
            ObjectNode request = fixture.sessionBatchRequest(session, "CREATE USER inside")
                    .put("ExecutionMode", "AUTO_COMMIT");
            fixture.assertFinished(fixture.service.batchExecuteStatement(request, "us-east-1"));
            assertEquals(List.of(), fixture.loggedUsers());
            fixture.reuse(session, "COMMIT");
            assertEquals(List.of("before", "inside"), fixture.loggedUsers());
        }
    }

    @Test
    void failedAutoCommitBatchDoesNotPublishPendingUserChanges() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            when(connection.prepareStatement("SELECT broken")).thenThrow(new SQLException("broken", "42P01"));
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER before");
            ObjectNode request = fixture.sessionBatchRequest(session, "CREATE USER inside", "SELECT broken")
                    .put("ExecutionMode", "AUTO_COMMIT");
            ObjectNode response = fixture.service.batchExecuteStatement(request, "us-east-1");
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", response.path("Id").asString())).path("Status").asString());
            assertEquals(List.of(), fixture.loggedUsers());
            fixture.reuse(session, "ROLLBACK");
            assertEquals(List.of(), fixture.loggedUsers());
        }
    }

    @Test
    void retainedAutoCommitBatchHonorsPriorSavepoint() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.mockSuccessfulBackend();
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER kept");
            fixture.reuse(session, "SAVEPOINT s");
            ObjectNode request = fixture.sessionBatchRequest(session, "CREATE USER discarded", "ROLLBACK TO s")
                    .put("ExecutionMode", "AUTO_COMMIT");
            fixture.assertFinished(fixture.service.batchExecuteStatement(request, "us-east-1"));
            assertEquals(List.of(), fixture.loggedUsers());
            fixture.reuse(session, "COMMIT");
            assertEquals(List.of("kept"), fixture.loggedUsers());
        }
    }

    @Test
    void cancelledRetainedAutoCommitBatchCannotPublishPendingUserChanges() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = fixture.mockSuccessfulBackend();
            PreparedStatement waiting = mock(PreparedStatement.class);
            CountDownLatch running = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(connection.prepareStatement("SELECT 2")).thenReturn(waiting);
            when(waiting.execute()).thenAnswer(invocation -> {
                running.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                throw new SQLException("canceling statement due to user request", "57014");
            });
            String session = fixture.service.executeStatement(fixture.request("BEGIN")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "CREATE USER before");
            ObjectNode request = fixture.sessionBatchRequest(session, "CREATE USER inside", "SELECT 2")
                    .put("ExecutionMode", "AUTO_COMMIT");
            request.remove("WaitTimeSeconds");
            ObjectNode id = fixture.mapper.createObjectNode().put("Id",
                    fixture.service.batchExecuteStatement(request, "us-east-1").path("Id").asString());
            try {
                assertTrue(running.await(5, TimeUnit.SECONDS));
                assertTrue(fixture.service.cancelStatement(id).path("Status").asBoolean());
            } finally {
                release.countDown();
            }
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals("ABORTED",
                    fixture.service.describeStatement(id).path("Status").asString()));
            assertEquals(List.of(), fixture.loggedUsers());
            fixture.reuse(session, "COMMIT");
            assertEquals(List.of(), fixture.loggedUsers());
        }
    }

    @Test
    void retainedConnectionLogsAuthenticationOnceAndDisconnectionWhenRetired() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.reuse(session, "SELECT 2");
            assertEquals(1, fixture.records("connectionlog").size(), fixture.events.toString());
            assertTrue(fixture.records("connectionlog").getFirst().startsWith("authenticated,"));
            fixture.service.clear();
            assertEquals(2, fixture.records("connectionlog").size());
            assertTrue(fixture.records("connectionlog").getLast().startsWith("disconnection,"));
        }
    }

    @Test
    void failedBackendAuthenticationProducesAConnectionRecord() throws Exception {
        try (Fixture fixture = new Fixture()) {
            when(fixture.factory.open(any())).thenThrow(new SQLException("bad password", "28P01"));
            fixture.execute("SELECT 1");
            assertEquals(1, fixture.records("connectionlog").size());
            assertTrue(fixture.records("connectionlog").getFirst().startsWith("authentication failure,"));
        }
    }

    @Test
    void activityAndConnectionRecordsUseRequestedIdentityInsteadOfBackendCredentials() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.execute("SELECT 1");
            assertTrue(fixture.records("useractivitylog").getFirst().contains(",analytics,analyst,"));
            assertTrue(fixture.records("connectionlog").stream().allMatch(line -> line.contains(",analytics,analyst,")));
        }
    }

    private record Event(String group, String message) { }

    private static final class Fixture implements AutoCloseable {
        private final ObjectMapper mapper = JacksonConfig.jsonMapper();
        private final List<Event> events = new CopyOnWriteArrayList<>();
        private final RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
        private final RedshiftDataExecutor executor = new RedshiftDataExecutor(2, 8, 1);
        private final RedshiftDataService service;
        private final Connection keeper;

        private Fixture() throws Exception {
            Driver.load();
            String url = "jdbc:h2:mem:" + UUID.randomUUID();
            keeper = JdbcConnections.open(url);
            when(factory.open(any())).thenAnswer(invocation -> JdbcConnections.open(url));
            Cluster cluster = new Cluster();
            cluster.setClusterIdentifier("warehouse");
            cluster.setLoggingEnabled(true);
            cluster.setLoggingDestinationType("cloudwatch");
            cluster.setUserActivityLoggingEnabled(true);
            RedshiftDataResourceResolver resolver = mock(RedshiftDataResourceResolver.class);
            when(resolver.resolve(any(), any(), any())).thenReturn(new RedshiftDataResourceResolver.DatabaseTarget(
                    "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse", "localhost", 5439,
                    "analytics", "admin", "password", null, cluster, "analyst"));
            CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
            doAnswer(invocation -> {
                List<Map<String, Object>> records = invocation.getArgument(3);
                for (Map<String, Object> record : records) {
                    events.add(new Event(invocation.getArgument(1), record.get("message").toString()));
                }
                return null;
            }).when(logs).putLogEventsForAccount(anyString(), anyString(), anyString(), anyList(), anyString());
            service = new RedshiftDataService(resolver, factory, new RedshiftDataStatementStore(24, Clock.systemUTC()),
                    mapper, null, executor, null, null, null,
                    new RedshiftDataIdempotencyStore(AccountAwareStorageBackend.inMemory("000000000000"), Clock.systemUTC()),
                    new RedshiftDataSessions(), new RedshiftAuditLogPublisher(logs));
        }

        private List<String> records(String type) {
            return events.stream().filter(event -> event.group().endsWith("/" + type)).map(Event::message).toList();
        }

        private List<String> loggedUsers() {
            return records("userlog").stream().map(line -> line.split(",", -1)[1]).toList();
        }

        private Connection mockSuccessfulBackend() throws SQLException {
            // H2 user DDL implicitly commits; model successful PostgreSQL responses for transaction audit tests.
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(factory.open(any())).thenReturn(connection);
            return connection;
        }

        private void assertFinished(ObjectNode response) {
            ObjectNode described = service.describeStatement(mapper.createObjectNode().put("Id", response.path("Id").asString()));
            assertEquals("FINISHED", described.path("Status").asString(), described.toString());
        }

        private ObjectNode request(String sql) {
            return mapper.createObjectNode().put("Sql", sql).put("WaitTimeSeconds", 5)
                    .put("ClusterIdentifier", "warehouse").put("Database", "analytics").put("DbUser", "analyst");
        }

        private void execute(String sql) {
            service.executeStatement(request(sql), "us-east-1");
        }

        private void reuse(String session, String sql) {
            service.executeStatement(mapper.createObjectNode().put("Sql", sql).put("SessionId", session)
                    .put("WaitTimeSeconds", 5), "us-east-1");
        }

        private ObjectNode batch(String... sqls) {
            return service.batchExecuteStatement(batchRequest(sqls), "us-east-1");
        }

        private ObjectNode batchRequest(String... sqls) {
            return RedshiftDataRequests.batch(request("unused"), sqls);
        }

        private ObjectNode sessionBatchRequest(String session, String... sqls) {
            return RedshiftDataRequests.batch(mapper.createObjectNode().put("SessionId", session)
                    .put("WaitTimeSeconds", 5), sqls);
        }

        @Override
        public void close() throws SQLException {
            service.clear();
            executor.close();
            keeper.close();
        }
    }
}
