package io.floci.aws.services.redshift.proxy;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Consumer;

/**
 * Autonomous autocommit writer for Redshift monitoring tables ({@code floci_internal.copy_load_errors},
 * {@code floci_internal.copy_load_history}, and {@code floci_internal.query_history}) sharing a single
 * lazy admin connection per client session so failed or rolled-back transactions retain diagnostics.
 */
final class RedshiftMonitoringLog implements Consumer<CopyLoadError>, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RedshiftMonitoringLog.class);
    private static final String UNDEFINED_TABLE_SQLSTATE = "42P01";

    private static final String INSERT_LOAD_ERROR = "INSERT INTO floci_internal.copy_load_errors "
            + "(userid, session, tbl, query, starttime, filename, line_number, colname, type, col_length, "
            + "raw_line, raw_field_value, err_code, err_reason, position) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)";

    private static final String INSERT_LOAD_HISTORY = "INSERT INTO floci_internal.copy_load_history "
            + "(user_id, query_id, transaction_id, session_id, database_name, status, table_name, "
            + "start_time, end_time, duration, data_source, file_format, loaded_rows, loaded_bytes, "
            + "source_file_count, source_file_bytes, error_count) VALUES ("
            + "CASE WHEN ? > 0 THEN ? ELSE COALESCE((SELECT oid::integer FROM pg_catalog.pg_roles WHERE rolname = ?), 0) END, "
            + "?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERT_QUERY_HISTORY = "INSERT INTO floci_internal.query_history "
            + "(user_id, query_id, query_label, transaction_id, session_id, database_name, query_type, status, "
            + "result_cache_hit, start_time, end_time, elapsed_time, queue_time, execution_time, error_message, "
            + "returned_rows, returned_bytes, query_text, redshift_version, usage_limit, compute_type, "
            + "compile_time, planning_time, lock_wait_time, service_class_id, service_class_name, "
            + "query_priority, short_query_accelerated, user_query_hash, generic_query_hash, query_hash_version, "
            + "result_cache_query_id, username, query_uuid) VALUES ("
            + "CASE WHEN ? > 0 THEN ? ELSE COALESCE((SELECT oid::integer FROM pg_catalog.pg_roles WHERE rolname = ?), 0) END, "
            + "?, 'default', 0, ?, ?, ?, ?, false, ?, ?, ?, 0, ?, ?, ?, ?, ?, '1.0.0', '', ?, 0, 0, 0, ?, ?, ?, ?, ?, ?, 1, 0, ?, ?)";

    private final CopyLoadErrorLog.ConnectionFactory connections;
    private Connection connection;
    private PreparedStatement loadErrorStatement;
    private PreparedStatement loadHistoryStatement;
    private PreparedStatement queryHistoryStatement;
    private boolean loadHistoryDisabled;
    private boolean queryHistoryDisabled;
    private boolean closed;

    RedshiftMonitoringLog(CopyLoadErrorLog.ConnectionFactory connections) {
        this.connections = connections;
    }

    @Override
    public synchronized void accept(CopyLoadError error) {
        if (closed) {
            return;
        }
        try {
            if (!ensureConnected()) {
                return;
            }
            if (loadErrorStatement == null) {
                loadErrorStatement = connection.prepareStatement(INSERT_LOAD_ERROR);
            }
            loadErrorStatement.setInt(1, error.context().userId());
            loadErrorStatement.setInt(2, error.context().sessionId());
            loadErrorStatement.setLong(3, error.context().tableId());
            loadErrorStatement.setInt(4, error.context().queryId());
            loadErrorStatement.setObject(5, LocalDateTime.ofInstant(error.context().started(), ZoneOffset.UTC));
            loadErrorStatement.setString(6, error.filename());
            loadErrorStatement.setLong(7, error.lineNumber());
            loadErrorStatement.setString(8, error.column());
            loadErrorStatement.setString(9, error.type());
            loadErrorStatement.setString(10, error.columnLength());
            loadErrorStatement.setString(11, error.rawLine());
            loadErrorStatement.setString(12, error.rawFieldValue());
            loadErrorStatement.setInt(13, error.code());
            loadErrorStatement.setString(14, error.reason());
            loadErrorStatement.executeUpdate();
        } catch (SQLException exception) {
            LOG.warnv(exception, "Unable to record COPY load error for {0} at line {1}",
                    error.filename(), error.lineNumber());
            close();
        }
    }

    synchronized void recordLoad(CopyLoadHistory load) {
        if (closed || loadHistoryDisabled) {
            return;
        }
        try {
            if (!ensureConnected()) {
                return;
            }
            if (loadHistoryStatement == null) {
                loadHistoryStatement = connection.prepareStatement(INSERT_LOAD_HISTORY);
            }
            loadHistoryStatement.setInt(1, load.userId());
            loadHistoryStatement.setInt(2, load.userId());
            loadHistoryStatement.setString(3, load.username());
            loadHistoryStatement.setLong(4, load.queryId());
            loadHistoryStatement.setInt(5, load.sessionId());
            loadHistoryStatement.setString(6, load.databaseName());
            loadHistoryStatement.setString(7, load.status());
            loadHistoryStatement.setString(8, load.tableName());
            loadHistoryStatement.setObject(9, LocalDateTime.ofInstant(load.startTime(), ZoneOffset.UTC));
            loadHistoryStatement.setObject(10, LocalDateTime.ofInstant(load.endTime(), ZoneOffset.UTC));
            loadHistoryStatement.setLong(11, load.durationMicros());
            loadHistoryStatement.setString(12, load.dataSource());
            loadHistoryStatement.setString(13, load.fileFormat());
            loadHistoryStatement.setLong(14, load.loadedRows());
            loadHistoryStatement.setLong(15, load.loadedBytes());
            loadHistoryStatement.setInt(16, load.sourceFileCount());
            loadHistoryStatement.setLong(17, load.sourceFileBytes());
            loadHistoryStatement.setLong(18, load.errorCount());
            loadHistoryStatement.executeUpdate();
        } catch (SQLException exception) {
            if (UNDEFINED_TABLE_SQLSTATE.equals(exception.getSQLState())) {
                LOG.debugv(exception, "floci_internal.copy_load_history unavailable; disabling load history logging");
                loadHistoryDisabled = true;
                closeStatementQuietly(loadHistoryStatement);
                loadHistoryStatement = null;
                return;
            }
            LOG.warnv(exception, "Unable to record COPY load history for {0}", load.tableName());
            close();
        }
    }

    synchronized void recordQuery(QueryHistoryRecord query) {
        if (closed || queryHistoryDisabled) {
            return;
        }
        try {
            if (!ensureConnected()) {
                return;
            }
            if (queryHistoryStatement == null) {
                queryHistoryStatement = connection.prepareStatement(INSERT_QUERY_HISTORY);
            }
            queryHistoryStatement.setInt(1, query.userId());
            queryHistoryStatement.setInt(2, query.userId());
            queryHistoryStatement.setString(3, query.username());
            queryHistoryStatement.setLong(4, query.queryId());
            queryHistoryStatement.setInt(5, query.sessionId());
            queryHistoryStatement.setString(6, query.databaseName());
            queryHistoryStatement.setString(7, query.queryType());
            queryHistoryStatement.setString(8, query.status());
            queryHistoryStatement.setObject(9, LocalDateTime.ofInstant(query.startTime(), ZoneOffset.UTC));
            queryHistoryStatement.setObject(10, LocalDateTime.ofInstant(query.endTime(), ZoneOffset.UTC));
            queryHistoryStatement.setLong(11, query.elapsedMicros());
            queryHistoryStatement.setLong(12, query.elapsedMicros());
            if (query.errorMessage() == null) {
                queryHistoryStatement.setNull(13, Types.VARCHAR);
            } else {
                queryHistoryStatement.setString(13, query.errorMessage());
            }
            queryHistoryStatement.setLong(14, query.returnedRows());
            queryHistoryStatement.setLong(15, query.returnedBytes());
            queryHistoryStatement.setString(16, query.queryText());
            queryHistoryStatement.setString(17, query.serverless() ? "" : "primary");
            queryHistoryStatement.setInt(18, query.serverless() ? -1 : 100);
            queryHistoryStatement.setString(19, query.serverless() ? "" : "Default queue");
            queryHistoryStatement.setString(20, query.serverless() ? "" : "normal");
            queryHistoryStatement.setString(21, query.serverless() ? "" : "false");
            queryHistoryStatement.setString(22, query.userQueryHash());
            queryHistoryStatement.setString(23, query.userQueryHash());
            queryHistoryStatement.setString(24, query.username());
            queryHistoryStatement.setString(25, query.queryUuid());
            queryHistoryStatement.executeUpdate();
        } catch (SQLException exception) {
            if (UNDEFINED_TABLE_SQLSTATE.equals(exception.getSQLState())) {
                LOG.debugv(exception, "floci_internal.query_history unavailable; disabling query history logging");
                queryHistoryDisabled = true;
                closeStatementQuietly(queryHistoryStatement);
                queryHistoryStatement = null;
                return;
            }
            LOG.warnv(exception, "Unable to record query history entry");
            close();
        }
    }

    private boolean ensureConnected() throws SQLException {
        if (connection != null) {
            return true;
        }
        connection = connections.open();
        connection.setAutoCommit(true);
        try (Statement settings = connection.createStatement()) {
            settings.execute("SET lock_timeout = '250ms'");
            settings.execute("SET statement_timeout = '1000ms'");
        }
        return true;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        closeStatementQuietly(loadErrorStatement);
        closeStatementQuietly(loadHistoryStatement);
        closeStatementQuietly(queryHistoryStatement);
        loadErrorStatement = null;
        loadHistoryStatement = null;
        queryHistoryStatement = null;
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException exception) {
                LOG.debugv(exception, "Unable to close Redshift monitoring connection");
            }
            connection = null;
        }
    }

    private static void closeStatementQuietly(PreparedStatement statement) {
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException exception) {
                LOG.debugv(exception, "Unable to close Redshift monitoring statement");
            }
        }
    }
}
