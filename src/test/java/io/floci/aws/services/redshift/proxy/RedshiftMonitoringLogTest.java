package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.PostgresWire;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

class RedshiftMonitoringLogTest {
    private final RedshiftMonitoringLog.ConnectionFactory connections = mock(RedshiftMonitoringLog.ConnectionFactory.class);
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement errorInsert = mock(PreparedStatement.class);
    private final PreparedStatement loadInsert = mock(PreparedStatement.class);
    private final PreparedStatement queryInsert = mock(PreparedStatement.class);
    private final Statement settings = mock(Statement.class);
    private RedshiftMonitoringLog log;

    @BeforeEach
    void setup() throws Exception {
        when(connections.open()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(settings);
        when(connection.prepareStatement(contains("floci_internal.copy_load_errors"))).thenReturn(errorInsert);
        when(connection.prepareStatement(contains("floci_internal.copy_load_history"))).thenReturn(loadInsert);
        when(connection.prepareStatement(contains("floci_internal.query_history"))).thenReturn(queryInsert);
        log = new RedshiftMonitoringLog(connections);
    }

    @Test
    void sharesSingleLazyAutocommitConnectionAcrossAllThreeMonitoringTables() throws Exception {
        verifyNoInteractions(connections);
        log.accept(sampleError());
        log.recordLoad(sampleLoad(false));
        log.recordQuery(sampleQuery("SELECT 1", QueryHistoryRecord.STATUS_SUCCESS, null, false));

        verify(connections, times(1)).open();
        verify(connection).setAutoCommit(true);
        verify(settings).execute("SET lock_timeout = '250ms'");
        verify(settings).execute("SET statement_timeout = '1000ms'");
        verify(errorInsert).executeUpdate();
        verify(loadInsert).executeUpdate();
        verify(queryInsert).executeUpdate();
        verify(queryInsert).setNull(13, Types.VARCHAR);
        verify(queryInsert).setString(17, "primary");
        verify(queryInsert).setInt(18, 100);
        verify(connection, never()).close();

        log.close();
        log.close();
        verify(errorInsert).close();
        verify(loadInsert).close();
        verify(queryInsert).close();
        verify(connection).close();
    }

    @Test
    void missingNewTableOnUnupgradedClusterDisablesOnlyThatTableAndKeepsLoadErrorsWorking() throws Exception {
        when(queryInsert.executeUpdate()).thenThrow(new SQLException("relation does not exist", "42P01"));
        assertDoesNotThrow(() -> log.recordQuery(sampleQuery("SELECT 1", QueryHistoryRecord.STATUS_SUCCESS, null, true)));
        assertDoesNotThrow(() -> log.recordQuery(sampleQuery("SELECT 2", QueryHistoryRecord.STATUS_SUCCESS, null, true)));
        verify(queryInsert, times(1)).executeUpdate();
        verify(queryInsert).close();
        verify(connection, never()).close();

        log.accept(sampleError());
        verify(errorInsert, times(1)).executeUpdate();
    }

    @Test
    void transientLockTimeoutBacksOffLockedStreamWithoutStallingRepeatedRowsOrBlockingOtherStreams() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        RedshiftMonitoringLog timedLog = new RedshiftMonitoringLog(connections, clock::get, TimeUnit.SECONDS.toNanos(10));
        when(errorInsert.executeUpdate())
                .thenThrow(new SQLException("lock timeout", "55P03"))
                .thenReturn(1);

        // 100 rejected rows against a locked table only hit the DB once during the cooldown window
        for (int i = 0; i < 100; i++) {
            assertDoesNotThrow(() -> timedLog.accept(sampleError()));
        }
        verify(errorInsert, times(1)).executeUpdate();
        verify(connection, never()).close();

        // Other monitoring streams remain immediately active during the locked stream's cooldown
        assertDoesNotThrow(() -> timedLog.recordLoad(sampleLoad(false)));
        assertDoesNotThrow(() -> timedLog.recordQuery(sampleQuery("SELECT 1", QueryHistoryRecord.STATUS_SUCCESS, null, false)));
        verify(loadInsert, times(1)).executeUpdate();
        verify(queryInsert, times(1)).executeUpdate();

        // After cooldown elapses, the previously locked stream automatically resumes
        clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
        assertDoesNotThrow(() -> timedLog.accept(sampleError()));
        verify(errorInsert, times(2)).executeUpdate();
    }

    @Test
    void connectionFailureResetsAndReconnectsAfterBackoff() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        RedshiftMonitoringLog timedLog = new RedshiftMonitoringLog(connections, clock::get, TimeUnit.SECONDS.toNanos(10));
        when(queryInsert.executeUpdate())
                .thenThrow(new SQLException("connection broken", "08006"))
                .thenReturn(1);
        assertDoesNotThrow(() -> timedLog.recordQuery(sampleQuery("SELECT 1", QueryHistoryRecord.STATUS_SUCCESS, null, false)));
        verify(connection, times(1)).close();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
        assertDoesNotThrow(() -> timedLog.recordQuery(sampleQuery("SELECT 2", QueryHistoryRecord.STATUS_SUCCESS, null, false)));
        verify(connections, times(2)).open();
        verify(queryInsert, times(2)).executeUpdate();
    }

    @Test
    void asyncWriterDrainsQueuedQueriesBeforeClose() throws Exception {
        try (RedshiftMonitoringLog asyncLog = RedshiftMonitoringLog.async(connections)) {
            asyncLog.recordQuery(sampleQuery("SELECT 1", QueryHistoryRecord.STATUS_SUCCESS, null, false));
            asyncLog.recordQuery(sampleQuery("SELECT 2", QueryHistoryRecord.STATUS_SUCCESS, null, false));
        }
        verify(queryInsert, times(2)).executeUpdate();
        verify(connection).close();
    }

    @Test
    void redactsSecretsInErrorMessagesAndMapsQueryCanceledSqlState() {
        QueryHistoryRecord rec = sampleQuery("COPY t FROM 's3://b/k'", QueryHistoryRecord.STATUS_FAILED,
                "invalid credentials aws_secret_access_key=SUPERSECRET999 and PASSWORD 'pw123'", false);
        assertFalse(rec.errorMessage().contains("SUPERSECRET999"));
        assertFalse(rec.errorMessage().contains("pw123"));
        assertTrue(rec.errorMessage().contains("[REDACTED]"));
        assertEquals(QueryHistoryRecord.STATUS_CANCELED, QueryHistoryRecord.statusForError("57014"));
        assertEquals(QueryHistoryRecord.STATUS_FAILED, QueryHistoryRecord.statusForError("42P01"));
    }

    @Test
    void recordsServerlessColumnsAndErrorMessageForFailedQueries() throws Exception {
        QueryHistoryRecord failed = sampleQuery(
                "COPY events FROM 's3://b/k' CREDENTIALS 'aws_access_key_id=AKIA;aws_secret_access_key=SECRET'",
                QueryHistoryRecord.STATUS_FAILED, "relation \"events\" does not exist", true);
        assertEquals("COPY", failed.queryType());
        assertFalse(failed.queryText().contains("SECRET"));
        assertTrue(failed.queryText().contains("[REDACTED]"));
        assertEquals(40, failed.userQueryHash().length());
        assertEquals(36, failed.queryUuid().length());

        log.recordQuery(failed);
        verify(queryInsert).setString(13, "relation \"events\" does not exist");
        verify(queryInsert).setString(17, "");
        verify(queryInsert).setInt(18, -1);
        verify(queryInsert).setString(19, "");
        verify(queryInsert).setString(20, "");
        verify(queryInsert).setString(21, "");
    }

    @Test
    void classifiesCommonRedshiftQueryTypesSkippingLeadingComments() {
        assertEquals("SELECT", QueryHistoryRecord.classifyQueryType("/* note */ -- line\nSELECT 1"));
        assertEquals("SELECT", QueryHistoryRecord.classifyQueryType("WITH cte AS (SELECT 1) SELECT * FROM cte"));
        assertEquals("INSERT", QueryHistoryRecord.classifyQueryType("INSERT INTO t VALUES (1)"));
        assertEquals("UPDATE", QueryHistoryRecord.classifyQueryType("UPDATE t SET a = 1"));
        assertEquals("DELETE", QueryHistoryRecord.classifyQueryType("DELETE FROM t"));
        assertEquals("COPY", QueryHistoryRecord.classifyQueryType("COPY t FROM 's3://b/k'"));
        assertEquals("UNLOAD", QueryHistoryRecord.classifyQueryType("UNLOAD ('SELECT 1') TO 's3://b/p'"));
        assertEquals("CTAS", QueryHistoryRecord.classifyQueryType("CREATE TEMP TABLE t2 AS SELECT 1"));
        assertEquals("DDL", QueryHistoryRecord.classifyQueryType("CREATE TABLE t2 (id int)"));
        assertEquals("DDL", QueryHistoryRecord.classifyQueryType("DROP TABLE t2"));
        assertEquals("UTILITY", QueryHistoryRecord.classifyQueryType("BEGIN"));
        assertEquals("UTILITY", QueryHistoryRecord.classifyQueryType("SET search_path TO public"));
        assertEquals("OTHER", QueryHistoryRecord.classifyQueryType("   "));
    }

    @Test
    void extractsPrimaryMessageFromPostgresErrorResponsePayload() throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write('S');
        body.write(PostgresWire.cStringBytes("ERROR"));
        body.write('C');
        body.write(PostgresWire.cStringBytes("42P01"));
        body.write('M');
        body.write(PostgresWire.cStringBytes("relation \"missing\" does not exist"));
        body.write(0);

        assertEquals("relation \"missing\" does not exist",
                QueryHistoryRecord.extractErrorMessage(body.toByteArray()));
        assertEquals("42P01", QueryHistoryRecord.extractSqlState(body.toByteArray()));
        assertNull(QueryHistoryRecord.extractErrorMessage(new byte[0]));
        assertNull(QueryHistoryRecord.extractSqlState(new byte[0]));
    }

    @Test
    void copyLoadHistoryZeroesLoadedCountersWhenAbortedAndDetectsFormats() {
        CopyLoadError.Context ctx = new CopyLoadError.Context(10, 42, 99, 7, Instant.EPOCH);
        CopyStatementParser.S3CopyFrom csv = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.csv' CSV");
        CopyStatementParser.S3CopyFrom json = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.json' FORMAT JSON 'auto'");
        CopyStatementParser.S3CopyFrom parquet = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.parquet' FORMAT AS PARQUET");
        CopyStatementParser.S3CopyFrom txt = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.txt'");

        CopyLoadHistory completed = CopyLoadHistory.of(ctx, csv, "dev", "admin", false,
                Instant.EPOCH.plusMillis(25), 10, 512, 2, 1024, 1);
        assertEquals("completed", completed.status());
        assertEquals("csv", completed.fileFormat());
        assertEquals(25_000L, completed.durationMicros());
        assertEquals(10L, completed.loadedRows());
        assertEquals(512L, completed.loadedBytes());
        assertEquals(1L, completed.errorCount());

        CopyLoadHistory aborted = CopyLoadHistory.of(ctx, json, "dev", "admin", true,
                Instant.EPOCH.plusMillis(5), 10, 512, 1, 200, 1);
        assertEquals("aborted", aborted.status());
        assertEquals("json", aborted.fileFormat());
        assertEquals(0L, aborted.loadedRows());
        assertEquals(0L, aborted.loadedBytes());
        assertEquals(1L, aborted.errorCount());

        assertEquals("parquet", CopyLoadHistory.fileFormat(parquet));
        assertEquals("txt", CopyLoadHistory.fileFormat(txt));
    }

    @Test
    void settingFailureClosesConnectionAndDoesNotInsert() throws Exception {
        when(settings.execute(anyString())).thenThrow(new SQLException("settings failed"));
        assertDoesNotThrow(() -> log.accept(sampleError()));
        verify(connection).close();
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    void closeWithoutWritesDoesNotConnect() {
        log.close();
        verifyNoInteractions(connections);
    }

    @Test
    void genericQueryHashExcludesLiteralsWhilePreservingIdentifiersAndBinaryOperators() throws Exception {
        QueryHistoryRecord first = sampleQuery(
                "SELECT * FROM t2 WHERE col1 = 1 AND name = 'a''b' AND note = $$x$$ AND v = -3.14e-2 AND mask = 0xFF",
                QueryHistoryRecord.STATUS_SUCCESS, null, false);
        QueryHistoryRecord second = sampleQuery(
                "SELECT * FROM t2 WHERE col1 = 999 AND name = 'other' AND note = $tag$y$tag$ AND v = 42 AND mask = 0X01",
                QueryHistoryRecord.STATUS_SUCCESS, null, false);
        assertEquals(first.genericQueryHash(), second.genericQueryHash());
        assertNotEquals(first.userQueryHash(), second.userQueryHash());
        assertNotEquals(first.userQueryHash(), first.genericQueryHash());

        QueryHistoryRecord minus = sampleQuery("SELECT col1, \"col1\" FROM t2 WHERE col1 - 5 > 0",
                QueryHistoryRecord.STATUS_SUCCESS, null, false);
        QueryHistoryRecord plus = sampleQuery("SELECT col1, \"col1\" FROM t2 WHERE col1 + 5 > 0",
                QueryHistoryRecord.STATUS_SUCCESS, null, false);
        assertNotEquals(minus.genericQueryHash(), plus.genericQueryHash());

        QueryHistoryRecord col1 = sampleQuery("SELECT col1 FROM t1", QueryHistoryRecord.STATUS_SUCCESS, null, false);
        QueryHistoryRecord col2 = sampleQuery("SELECT col2 FROM t1", QueryHistoryRecord.STATUS_SUCCESS, null, false);
        assertNotEquals(col1.genericQueryHash(), col2.genericQueryHash());

        log.recordQuery(first);
        verify(queryInsert).setString(22, first.userQueryHash());
        verify(queryInsert).setString(23, first.genericQueryHash());
    }

    @Test
    void bindsRealCopyJobIdOnLoadHistoryAndLoadErrors() throws Exception {
        CopyLoadError.Context jobCtx = new CopyLoadError.Context(10, 20, 30, 40, Instant.EPOCH, 77L);
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.csv' CSV");
        CopyLoadHistory load = CopyLoadHistory.of(jobCtx, spec, "dev", "admin", false,
                Instant.EPOCH.plusMillis(10), 5, 100, 1, 100, 0);
        CopyLoadError err = new CopyLoadError(jobCtx,
                "s3://bucket/data.csv", 2, "id", "int4", "", "bad", "bad", 1207, "Invalid digit");

        log.recordLoad(load);
        log.accept(err);

        verify(loadInsert).setLong(21, 77L);
        verify(errorInsert).setLong(15, 77L);
    }

    @Test
    void queryIdSequenceSeedsOnceFromHighestExistingIdAcrossMonitoringTables() throws Exception {
        ResultSet qh = mock(ResultSet.class);
        when(qh.next()).thenReturn(true);
        when(qh.getLong(1)).thenReturn(12L);
        ResultSet lh = mock(ResultSet.class);
        when(lh.next()).thenReturn(true);
        when(lh.getLong(1)).thenReturn(40L);
        ResultSet le = mock(ResultSet.class);
        when(le.next()).thenReturn(true);
        when(le.getLong(1)).thenReturn(25L);
        when(settings.executeQuery(contains("floci_internal.query_history"))).thenReturn(qh);
        when(settings.executeQuery(contains("floci_internal.copy_load_history"))).thenReturn(lh);
        when(settings.executeQuery(contains("floci_internal.copy_load_errors"))).thenReturn(le);

        QueryIdSequence sequence = new QueryIdSequence(connections);
        assertEquals(41L, sequence.nextId());
        assertEquals(42L, sequence.nextId());
        verify(connections, times(1)).open();
        verify(connection, times(1)).close();
    }

    @Test
    void queryIdSequenceToleratesMissingTablesDuringSeeding() throws Exception {
        ResultSet le = mock(ResultSet.class);
        when(le.next()).thenReturn(true);
        when(le.getLong(1)).thenReturn(18L);
        when(settings.executeQuery(contains("floci_internal.query_history")))
                .thenThrow(new SQLException("missing", "42P01"));
        when(settings.executeQuery(contains("floci_internal.copy_load_history")))
                .thenThrow(new SQLException("missing", "42P01"));
        when(settings.executeQuery(contains("floci_internal.copy_load_errors"))).thenReturn(le);

        QueryIdSequence sequence = new QueryIdSequence(connections);
        assertEquals(19L, sequence.nextId());
        assertEquals(20L, sequence.nextId());
    }

    private static CopyLoadError sampleError() {
        return new CopyLoadError(new CopyLoadError.Context(10, 20, 30, 40, Instant.EPOCH),
                "s3://bucket/key", 7, "id", "int4", "", "bad", "bad", 1207, "Invalid digit");
    }

    private static CopyLoadHistory sampleLoad(boolean aborted) {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.csv' CSV");
        return CopyLoadHistory.of(new CopyLoadError.Context(10, 20, 30, 40, Instant.EPOCH),
                spec, "dev", "admin", aborted, Instant.EPOCH.plusMillis(10), 5, 100, 1, 100, aborted ? 1 : 0);
    }

    private static QueryHistoryRecord sampleQuery(String sql, String status, String error, boolean serverless) {
        return QueryHistoryRecord.of(10, 40, 20, "dev", "admin", sql, status,
                Instant.EPOCH, Instant.EPOCH.plusMillis(5), error, 1, 24, serverless);
    }
}
