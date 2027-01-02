package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamService;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RedshiftDataSessionServiceTest {

    @Test
    void sessionOnlyRequestsShareTemporaryTablesAndReportSessionMetadata() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode created = fixture.service.executeStatement(fixture.request(
                    "CREATE LOCAL TEMPORARY TABLE staging(id integer)").put("SessionKeepAliveSeconds", 60), "us-east-1");
            assertTrue(created.path("SessionId").isString(), "A retained session must have an id");
            String session = created.path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO staging VALUES (42)"), "us-east-1");
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging"), "us-east-1");
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));

            assertEquals("FINISHED", described.path("Status").asString(), described.toString());
            assertEquals(session, described.path("SessionId").asString());
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(42, result.path("Records").get(0).get(0).path("longValue").asInt());
            assertEquals(session, fixture.service.listStatements(fixture.mapper.createObjectNode())
                    .path("Statements").get(0).path("SessionId").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void hashTemporaryTablesCanBeReadAcrossRetainedSessionCalls() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode created = fixture.service.executeStatement(fixture.request("CREATE TABLE #Staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1");
            assertEquals("FINISHED", created.path("Status").asString(), created.toString());
            String session = created.path("SessionId").asString();
            ObjectNode inserted = fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO #STAGING VALUES (42)"),
                    "us-east-1");
            assertEquals("FINISHED", inserted.path("Status").asString(), inserted.toString());
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM #staging"), "us-east-1");
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode()
                    .put("Id", query.path("Id").asString()));
            assertEquals(42, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void hashTemporaryTablesCanBeTruncatedAndReusedAcrossRetainedSessionCalls() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode created = fixture.service.executeStatement(fixture.request("CREATE TABLE #Staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1");
            assertEquals("FINISHED", created.path("Status").asString(), created.toString());
            String session = created.path("SessionId").asString();
            // H2 requires TABLE; the rewriter tests also cover its optional use in Redshift.
            for (String command : List.of("TRUNCATE TABLE #STAGING", "truncate table #Staging")) {
                ObjectNode inserted = fixture.service.executeStatement(fixture.reuse(session,
                        "INSERT INTO #staging VALUES (42)"), "us-east-1");
                assertEquals("FINISHED", inserted.path("Status").asString(), inserted.toString());
                ObjectNode truncated = fixture.service.executeStatement(fixture.reuse(session, command), "us-east-1");
                assertEquals("FINISHED", truncated.path("Status").asString(), truncated.toString());
                ObjectNode query = fixture.service.executeStatement(fixture.reuse(session,
                        "SELECT COUNT(*) FROM #staging"), "us-east-1");
                ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode()
                        .put("Id", query.path("Id").asString()));
                assertEquals(0, result.path("Records").get(0).get(0).path("longValue").asInt());
            }
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void batchAndSingleStatementCanShareOneSession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode request = fixture.batchRequest("CREATE LOCAL TEMPORARY TABLE staging(id integer)",
                    "INSERT INTO staging VALUES (7)").put("SessionKeepAliveSeconds", 60);
            ObjectNode batch = fixture.service.batchExecuteStatement(request, "us-east-1");
            String session = batch.path("SessionId").asString();
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging"), "us-east-1");
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));

            assertEquals(7, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void clientTokenRetryKeepsTheOriginalSessionAndExecutesOnce() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode request = fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60).put("ClientToken", "retained-session");
            ObjectNode first = fixture.service.executeStatement(request, "us-east-1");
            ObjectNode retry = fixture.service.executeStatement(request, "us-east-1");

            assertTrue(first.path("SessionId").isString());
            assertEquals(first.path("SessionId"), retry.path("SessionId"));
            assertEquals(first.path("Id"), retry.path("Id"));
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void explicitTransactionCanBeRolledBackAcrossCalls() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN TRANSACTION"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (2)"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1");
            assertEquals(1, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (3)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (4)");
            fixture.service.batchExecuteStatement(batch, "us-east-1");
            assertEquals(3, fixture.count("changes"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void truncateEndsRetainedTransaction(boolean batch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = spy(JdbcConnections.open(fixture.url));
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "CREATE TABLE staging(id integer)"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO staging VALUES (9)"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
            String sql = "TRUNCATE TABLE staging";
            String id = (batch ? fixture.service.batchExecuteStatement(
                    fixture.sessionBatchRequest(session, sql).put("ExecutionMode", "AUTO_COMMIT"), "us-east-1")
                    : fixture.service.executeStatement(fixture.reuse(session, sql), "us-east-1")).path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            // H2 commits TRUNCATE itself; assert the retained JDBC state as well as the SQL effects.
            assertTrue(connection.getAutoCommit(), "TRUNCATE must end the retained explicit transaction");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (2)"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1");
            assertEquals(2, fixture.count("changes"));
            assertEquals(0, fixture.count("staging"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedTruncateDoesNotCommitRetainedTransaction(boolean batch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            String sql = "TRUNCATE TABLE missing_table";
            String id = (batch ? fixture.service.batchExecuteStatement(
                    fixture.sessionBatchRequest(session, sql).put("ExecutionMode", "AUTO_COMMIT"), "us-east-1")
                    : fixture.service.executeStatement(fixture.reuse(session, sql), "us-east-1")).path("Id").asString();
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
        }
    }

    @Test
    void failedExplicitTransactionCannotAccidentallyCommitLaterStatements() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN -- keep this transaction open"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO missing_table VALUES (2)"), "us-east-1");
            ObjectNode later = fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (3)"), "us-east-1");
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", later.path("Id").asString())).path("Status").asString());
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (9)");
            String batchId = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", batchId)).path("Status").asString());
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (4)"), "us-east-1");
            assertEquals(1, fixture.count("changes"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void connectionFailureRetiresTheSessionWithoutReportingCancellation(boolean batch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = spy(JdbcConnections.open(fixture.url));
            doThrow(new SQLException("broken connection", "08006")).when(connection).prepareStatement("SELECT broken");
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            ObjectNode request = batch ? fixture.sessionBatchRequest(session, "SELECT broken")
                    : fixture.reuse(session, "SELECT broken");
            String failed = (batch ? fixture.service.batchExecuteStatement(request, "us-east-1")
                    : fixture.service.executeStatement(request, "us-east-1")).path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", failed));
            assertEquals("FAILED", described.path("Status").asString());
            assertTrue(connection.isClosed());
            assertThrows(AwsException.class, () -> fixture.service.executeStatement(fixture.reuse(session, "SELECT 2"), "us-east-1"));
        }
    }

    @Test
    void unsupportedTransactionModesFailInsteadOfSilentlyCommitting() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            for (String sql : new String[]{"BEGIN ISOLATION LEVEL SERIALIZABLE", "START TRANSACTION READ ONLY", "COMMIT AND CHAIN"}) {
                ObjectNode response = fixture.service.executeStatement(fixture.reuse(session, sql), "us-east-1");
                ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", response.path("Id").asString()));
                assertEquals("FAILED", described.path("Status").asString());
                assertTrue(described.path("Error").asString().contains("not supported"));
            }
        }
    }

    @Test
    void failedBatchRollsBackWithoutClosingTheReusableConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO staging VALUES (42)",
                    "INSERT INTO missing_table VALUES (1)");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT COUNT(*) FROM staging"), "us-east-1");
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(0, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void anAutoCommitBatchRefusesVacuumAndAbortsTheSessionsOpenTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "VACUUM", "INSERT INTO changes VALUES (2)")
                    .put("ExecutionMode", "AUTO_COMMIT");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("Failed SubQueries: [1, 2]", described.path("Error").asString());
            assertEquals("Statement cannot run inside a transaction block",
                    described.path("SubStatements").get(0).path("Error").asString());
            assertTrue(described.path("SubStatements").get(1).path("Error").asString().contains("transaction is aborted"));
            fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1");
            assertEquals(0, fixture.count("changes"), "commit of an aborted transaction must roll back");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (3)"), "us-east-1");
            assertEquals(1, fixture.count("changes"));
        }
    }

    @Test
    void vacuumThenCommitInAnAutoCommitBatchRollsBackThePriorInsert() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "VACUUM", "COMMIT")
                    .put("ExecutionMode", "AUTO_COMMIT");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("FAILED", described.path("Status").asString());
            assertEquals("Failed SubQueries: [1]", described.path("Error").asString());
            assertEquals(List.of("FAILED", "FINISHED"),
                    described.path("SubStatements").valueStream().map(sub -> sub.path("Status").asString()).toList());
            assertEquals(0, fixture.count("changes"), "COMMIT must end the aborted transaction without persisting the insert");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (2)"), "us-east-1");
            assertEquals(1, fixture.count("changes"), "the transaction has ended and the session is reusable");
        }
    }

    @Test
    void autoCommitBatchDoesNotCommitTheSessionsOpenTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (20)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (21)",
                    "INSERT INTO missing_table VALUES (22)").put("ExecutionMode", "AUTO_COMMIT");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("FAILED", described.path("Status").asString());
            assertEquals("Failed SubQueries: [2]", described.path("Error").asString());
            assertEquals(List.of("FINISHED", "FAILED"),
                    described.path("SubStatements").valueStream().map(sub -> sub.path("Status").asString()).toList());
            assertEquals(0, fixture.count("changes"), "a retained transaction must stay uncommitted");
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1");
            assertEquals(0, fixture.count("changes"), "both writes must roll back");
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void successfulAutoCommitBatchRemainsPendingUntilAnExplicitCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (2)")
                    .put("ExecutionMode", "AUTO_COMMIT");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1");
            assertEquals(2, fixture.count("changes"));
        }
    }

    @Test
    void abortedTransactionBatchRecordsTheFailedFirstChild() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (30)"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO missing_table VALUES (31)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (32)");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            String error = "ERROR: current transaction is aborted, commands ignored until end of transaction block";
            assertEquals("FAILED", described.path("Status").asString());
            assertEquals("Query #1 failed with " + error, described.path("Error").asString());
            assertEquals(1, described.path("SubStatements").size());
            assertEquals("FAILED", described.path("SubStatements").get(0).path("Status").asString());
            assertEquals(error, described.path("SubStatements").get(0).path("Error").asString());
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", id + ":1")).path("Status").asString());
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1");
            assertEquals(0, fixture.count("changes"));
        }
    }

    @Test
    void transactionBatchReportsTheFailingQueryNumber() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (1)",
                    "INSERT INTO missing_table VALUES (2)").put("ExecutionMode", "TRANSACTION");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("FAILED", described.path("Status").asString());
            assertEquals("Query #2 failed with " + described.path("SubStatements").get(1).path("Error").asString(),
                    described.path("Error").asString());
            assertEquals(0, fixture.count("changes"));
        }
    }

    @Test
    void explicitCommitInsideJoinedAutoCommitBatchEndsTheTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO changes VALUES (2)", "COMMIT",
                    "INSERT INTO changes VALUES (3)").put("ExecutionMode", "AUTO_COMMIT");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            assertEquals(3, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1");
            assertEquals(3, fixture.count("changes"));
        }
    }

    @Test
    void repeatedTransactionControlsInOneEntryDoNotCommitAnAutoCommitConnection() throws Exception {
        try (Fixture fixture = new Fixture(); Connection connection = spy(JdbcConnections.open(fixture.url))) {
            // PgJDBC rejects commit/rollback on an autocommitting connection; H2 allows it.
            doAnswer(invocation -> {
                if (connection.getAutoCommit()) {
                    throw new SQLException("Cannot commit when autoCommit is enabled");
                }
                return invocation.callRealMethod();
            }).when(connection).commit();
            doAnswer(invocation -> {
                if (connection.getAutoCommit()) {
                    throw new SQLException("Cannot rollback when autoCommit is enabled");
                }
                return invocation.callRealMethod();
            }).when(connection).rollback();
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1");
            ObjectNode batch = fixture.sessionBatchRequest(session, "COMMIT; COMMIT; ROLLBACK")
                    .put("ExecutionMode", "AUTO_COMMIT");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1").path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            assertEquals(1, fixture.count("changes"));
        }
    }

    @Test
    void explicitSessionTerminationStillAllowsIdempotentReplay() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            ObjectNode request = fixture.reuse(session, "SELECT 2").put("SessionKeepAliveSeconds", 0).put("ClientToken", "last");
            ObjectNode first = fixture.service.executeStatement(request, "us-east-1");
            ObjectNode retry = fixture.service.executeStatement(request, "us-east-1");
            assertEquals(first.path("Id"), retry.path("Id"));
            AwsException gone = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "SELECT 3"), "us-east-1"));
            assertEquals("ResourceNotFoundException", gone.getErrorCode());
        }
    }

    @Test
    void busySessionRejectsNewQueriesButAllowsClientTokenRetriesAndQueuedCancellation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            for (int n = 0; n < 2; n++) {
                fixture.executor.submit("000000000000", "us-east-1", "block-" + n, execution -> {
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException expected) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                ObjectNode request = fixture.reuse(session, "SELECT 2").put("ClientToken", "queued");
                request.remove("WaitTimeSeconds");
                ObjectNode queued = fixture.service.executeStatement(request, "us-east-1");
                assertEquals(queued.path("Id"), fixture.service.executeStatement(request, "us-east-1").path("Id"));
                AwsException busy = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "SELECT 3"), "us-east-1"));
                assertEquals("ValidationException", busy.getErrorCode());
                assertTrue(fixture.service.cancelStatement(fixture.mapper.createObjectNode()
                        .put("Id", queued.path("Id").asString())).path("Status").asBoolean());
            } finally {
                release.countDown();
            }
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT 4"), "us-east-1");
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", query.path("Id").asString())).path("Status").asString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serverlessSessionAcceptsBothNamesAndArnsWithoutChangingItsTarget(boolean startWithArn) throws Exception {
        try (Fixture fixture = new Fixture()) {
            String arn = "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/12345678-1234-1234-1234-123456789012";
            String name = "analytics";
            RedshiftDataResourceResolver.DatabaseTarget target = new RedshiftDataResourceResolver.DatabaseTarget(
                    arn, "localhost", 5439, "dev", "admin", "password", null, null, "admin", name);
            doReturn(target).when(fixture.resolver).resolve(any(), any(), any());
            ObjectNode create = fixture.mapper.createObjectNode().put("Database", "dev")
                    .put("WorkgroupName", startWithArn ? arn : name)
                    .put("Sql", "CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("WaitTimeSeconds", 5).put("SessionKeepAliveSeconds", 60);
            String session = fixture.service.executeStatement(create, "us-east-1").path("SessionId").asString();

            // A different spelling of the same workgroup must retain the existing connection and its local state.
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO staging VALUES (42)")
                    .put("WorkgroupName", startWithArn ? name : arn);
            ObjectNode inserted = fixture.service.batchExecuteStatement(batch, "us-east-1");
            assertEquals(session, inserted.path("SessionId").asString());

            for (String mismatched : List.of("another-workgroup",
                    arn.replace("000000000000", "111111111111"),
                    arn.replace("us-east-1", "us-west-2"),
                    arn.replace("12345678-1234-1234-1234-123456789012", "87654321-1234-1234-1234-123456789012"))) {
                AwsException error = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "INSERT INTO staging VALUES (99)").put("WorkgroupName", mismatched),
                        "us-east-1"));
                assertEquals("ValidationException", error.getErrorCode());
            }
            AwsException wrongDatabase = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "INSERT INTO staging VALUES (99)").put("WorkgroupName", name)
                            .put("Database", "other"), "us-east-1"));
            assertEquals("ValidationException", wrongDatabase.getErrorCode());
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging")
                    .put("WorkgroupName", startWithArn ? name : arn), "us-east-1");
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(1, result.path("TotalNumRows").asInt());
            assertEquals(42, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.resolver).resolve(any(), any(), any());
            verify(fixture.factory).open(target);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"omitted", "null", "", " "})
    void provisionedSessionRejectsClusterArnAsWorkgroup(String initialField) throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode create = fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60);
            if ("null".equals(initialField)) {
                create.putNull("WorkgroupName");
            } else if (!"omitted".equals(initialField)) {
                create.put("WorkgroupName", initialField);
            }
            String session = fixture.service.executeStatement(create, "us-east-1").path("SessionId").asString();
            String clusterArn = "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse";
            ObjectNode single = fixture.reuse(session, "INSERT INTO staging VALUES (99)")
                    .put("WorkgroupName", clusterArn);
            ObjectNode batch = fixture.sessionBatchRequest(session, "INSERT INTO staging VALUES (99)")
                    .put("WorkgroupName", clusterArn);
            assertAll(
                    () -> assertEquals("ValidationException", assertThrows(AwsException.class,
                            () -> fixture.service.executeStatement(single, "us-east-1")).getErrorCode()),
                    () -> assertEquals("ValidationException", assertThrows(AwsException.class,
                            () -> fixture.service.batchExecuteStatement(batch, "us-east-1")).getErrorCode()));
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT COUNT(*) FROM staging"), "us-east-1");
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(0, result.path("Records").get(0).get(0).path("longValue").asInt());
        }
    }

    @Test
    void mismatchedTargetsAndResetSessionsAreRejected() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            for (String field : new String[]{"Database", "DbUser", "ClusterIdentifier", "WorkgroupName", "SecretArn"}) {
                assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "SELECT 2").put(field, "different"), "us-east-1"));
            }
            fixture.service.clear();
            assertThrows(AwsException.class, () -> fixture.service.executeStatement(fixture.reuse(session, "SELECT 2"), "us-east-1"));
        }
    }

    @Test
    void fullExecutorQueueDoesNotLeaveTheSessionBusy() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            List<RedshiftDataExecution> executions = new ArrayList<>();
            for (int n = 0; n < 2; n++) {
                executions.add(fixture.executor.submit("000000000000", "us-east-1", "block-" + n, execution -> {
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException expected) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                for (int n = 0; n < 8; n++) {
                    executions.add(fixture.executor.submit("000000000000", "us-east-1", "queued-" + n, execution -> { }));
                }
                AwsException full = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "SELECT 2"), "us-east-1"));
                assertEquals("ActiveStatementsExceededException", full.getErrorCode());
            } finally {
                release.countDown();
            }
            for (RedshiftDataExecution execution : executions) {
                execution.await(Duration.ofSeconds(5));
                assertTrue(execution.isDone());
            }
            String query = fixture.service.executeStatement(fixture.reuse(session, "SELECT 3"), "us-east-1").path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", query)).path("Status").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void rejectedAdmissionReleasesAnExistingSessionWithoutOpeningAnotherConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            doThrow(new IllegalStateException("statement storage unavailable")).when(fixture.statements)
                    .putForAccount(any(), any());
            assertThrows(IllegalStateException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "SELECT 2"), "us-east-1"));
            doCallRealMethod().when(fixture.statements).putForAccount(any(), any());
            doThrow(new IllegalStateException("receipt storage unavailable")).when(fixture.receipts).put(any(), any(), any());
            assertThrows(IllegalStateException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "SELECT 2").put("ClientToken", "rejected"), "us-east-1"));
            doCallRealMethod().when(fixture.receipts).put(any(), any(), any());
            ObjectNode retried = fixture.service.executeStatement(fixture.reuse(session, "SELECT 2")
                    .put("ClientToken", "rejected"), "us-east-1");
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", retried.path("Id").asString())).path("Status").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void receiptReplaysAfterLosingLiveSessionsAndEvictingStatementResults() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            ObjectNode request = fixture.reuse(session, "SELECT 2").put("ClientToken", "restart-replay");
            ObjectNode first = fixture.service.executeStatement(request, "us-east-1");
            fixture.statements.deleteForAccount("000000000000", first.path("Id").asString());
            RedshiftDataService restarted = new RedshiftDataService(fixture.resolver, fixture.factory, fixture.statements,
                    fixture.mapper, null, fixture.executor, null, null, null, fixture.receipts);

            ObjectNode replay = restarted.executeStatement(request, "us-east-1");
            assertEquals(first.path("Id"), replay.path("Id"));
            assertEquals(first.path("SessionId"), replay.path("SessionId"));
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void uncheckedFailureAfterSqlExecutionAbortsTheExplicitTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = spy(JdbcConnections.open(fixture.url));
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            PreparedStatement insert = spy(connection.prepareStatement("INSERT INTO changes VALUES (1)"));
            doAnswer(invocation -> {
                invocation.callRealMethod();
                throw new IllegalStateException("result conversion failed");
            }).when(insert).execute();
            doReturn(insert).when(connection).prepareStatement("INSERT INTO changes VALUES (1)");
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1");
            String failed = fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1")
                    .path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", failed));
            assertEquals("FAILED", described.path("Status").asString());
            assertTrue(described.path("Error").asString().contains("result conversion failed"), described.toString());
            String committed = fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1").path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", committed))
                    .path("Status").asString());
            assertEquals(0, fixture.count("changes"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedSessionIdentifiersFailBeforeTargetLookup(boolean batch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (String raw : new String[]{"\"malformed\"", "7", "true", "null", "[]", "{}"}) {
                ObjectNode request = batch ? fixture.batchRequest("SELECT 1") : fixture.request("SELECT 1");
                JsonNode invalid = fixture.mapper.readTree(raw);
                request.set("SessionId", invalid);
                AwsException error = assertThrows(AwsException.class, () -> {
                    if (batch) {
                        fixture.service.batchExecuteStatement(request, "us-east-1");
                    } else {
                        fixture.service.executeStatement(request, "us-east-1");
                    }
                });
                assertEquals("ValidationException", error.getErrorCode());
            }
            verifyNoInteractions(fixture.factory, fixture.resolver);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryRequestsDoNotResolveSessionCaller(boolean batch) throws Exception {
        RequestContext context = new RequestContext();
        context.setAccessKeyId("caller-key");
        IamService iam = mock(IamService.class);
        when(iam.resolveCallerArn("caller-key")).thenReturn(Optional.of("caller-arn"));
        try (Fixture fixture = new Fixture(context, iam)) {
            for (boolean token : new boolean[]{false, true}) {
                ObjectNode request = (batch ? fixture.batchRequest("SELECT 1") : fixture.request("SELECT 1"))
                        .put("SessionKeepAliveSeconds", 0);
                if (token) {
                    request.put("ClientToken", "ordinary");
                }
                if (batch) {
                    fixture.service.batchExecuteStatement(request, "us-east-1");
                } else {
                    fixture.service.executeStatement(request, "us-east-1");
                }
            }
            verifyNoInteractions(iam);
        }
    }

    @Test
    void cleanupFailureIsReportedWithoutSkippingResetOfStatementAndReceiptState() throws Exception {
        try (Fixture fixture = new Fixture(); Connection connection = spy(JdbcConnections.open(fixture.url))) {
            when(fixture.factory.open(any())).thenReturn(connection);
            ObjectNode request = fixture.request("SELECT 1").put("ClientToken", "cleanup-reset").put("SessionKeepAliveSeconds", 60);
            String id = fixture.service.executeStatement(request, "us-east-1").path("Id").asString();
            doThrow(new IllegalStateException("unexpected close failure")).doCallRealMethod().when(connection).close();

            assertThrows(IllegalStateException.class, fixture.service::clear);

            assertNull(fixture.statements.getForAccount("000000000000", id));
            assertNull(fixture.receipts.find(new RedshiftDataIdempotencyStore.Scope("000000000000", "us-east-1",
                    "ExecuteStatement", "cleanup-reset")));
        }
    }

    @Test
    void terminatingSessionReportsUnexpectedConnectionCleanupFailure() throws Exception {
        try (Fixture fixture = new Fixture(); Connection connection = spy(JdbcConnections.open(fixture.url))) {
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1").path("SessionId").asString();
            doThrow(new IllegalStateException("unexpected close failure")).doCallRealMethod().when(connection).close();
            String id = fixture.service.executeStatement(fixture.reuse(session, "SELECT 2")
                    .put("SessionKeepAliveSeconds", 0), "us-east-1").path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("FAILED", described.path("Status").asString());
            assertTrue(described.path("Error").asString().contains("unexpected close failure"), described.toString());
        }
    }

    @Test
    void replayWithoutSessionFieldsStillChecksRetainedReceiptOwnership() throws Exception {
        RequestContext context = new RequestContext();
        context.setAccessKeyId("owner");
        IamService iam = mock(IamService.class);
        when(iam.resolveCallerArn("owner")).thenReturn(Optional.of("owner-principal"));
        when(iam.resolveCallerArn("other")).thenReturn(Optional.of("other-principal"));
        try (Fixture fixture = new Fixture(context, iam)) {
            ObjectNode request = fixture.request("SELECT 1").put("ClientToken", "retained-replay")
                    .put("SessionKeepAliveSeconds", 60);
            String id = fixture.service.executeStatement(request, "us-east-1").path("Id").asString();
            request.remove("SessionKeepAliveSeconds");
            context.setAccessKeyId("other");
            AwsException denied = assertThrows(AwsException.class, () -> fixture.service.executeStatement(request, "us-east-1"));
            assertEquals("ResourceNotFoundException", denied.getErrorCode());
            context.setAccessKeyId("owner");
            assertEquals(id, fixture.service.executeStatement(request, "us-east-1").path("Id").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void malformedKeepAliveValuesAreRejectedBeforeOpeningAConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (int seconds : new int[]{-1, 86401}) {
                AwsException error = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.request("SELECT 1").put("SessionKeepAliveSeconds", seconds), "us-east-1"));
                assertEquals("ValidationException", error.getErrorCode());
            }
            assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.request("SELECT 1").put("SessionKeepAliveSeconds", "60"), "us-east-1"));
            assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.request("SELECT 1").put("SessionKeepAliveSeconds", 0.5), "us-east-1"));
            verifyNoInteractions(fixture.factory);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ObjectMapper mapper = JacksonConfig.jsonMapper();
        private final RedshiftDataResourceResolver resolver = mock(RedshiftDataResourceResolver.class);
        private final RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
        private final RedshiftDataExecutor executor = new RedshiftDataExecutor(2, 8, 1);
        private final RedshiftDataStatementStore statements = spy(new RedshiftDataStatementStore(24, Clock.systemUTC()));
        private final RedshiftDataIdempotencyStore receipts = spy(new RedshiftDataIdempotencyStore(
                AccountAwareStorageBackend.inMemory("000000000000"), Clock.systemUTC()));
        private final RedshiftDataService service;
        private final String url = "jdbc:h2:mem:" + UUID.randomUUID();

        private Fixture() throws Exception {
            this(null, null);
        }

        private Fixture(RequestContext context, IamService iam) throws Exception {
            Driver.load();
            when(resolver.resolve(any(), any(), any())).thenAnswer(invocation -> {
                ObjectNode request = invocation.getArgument(0);
                if (!request.has("Database")) {
                    throw new AwsException("ValidationException", "Database is required", 400);
                }
                return new RedshiftDataResourceResolver.DatabaseTarget(
                        "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse", "localhost", 5439,
                        "dev", "admin", "password");
            });
            when(factory.open(any())).thenAnswer(invocation -> JdbcConnections.open(url));
            service = new RedshiftDataService(resolver, factory, statements, mapper, null, executor, null,
                    context, iam, receipts);
        }

        private ObjectNode request(String sql) {
            return mapper.createObjectNode().put("Sql", sql).put("WaitTimeSeconds", 5)
                    .put("ClusterIdentifier", "warehouse").put("Database", "dev").put("DbUser", "admin");
        }

        private ObjectNode reuse(String session, String sql) {
            return mapper.createObjectNode().put("Sql", sql).put("SessionId", session).put("WaitTimeSeconds", 5);
        }

        private ObjectNode batchRequest(String... sqls) {
            return RedshiftDataRequests.batch(request("unused"), sqls);
        }

        private ObjectNode sessionBatchRequest(String session, String... sqls) {
            return RedshiftDataRequests.batch(reuse(session, "unused"), sqls);
        }

        private int count(String table) throws Exception {
            try (Connection connection = JdbcConnections.open(url);
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }

        @Override
        public void close() {
            service.clear();
            executor.close();
        }
    }
}
