package io.floci.aws.services.redshift.proxy;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Autonomous autocommit writer for Redshift monitoring tables ({@code floci_internal.copy_load_errors},
 * {@code floci_internal.copy_load_history}, and {@code floci_internal.query_history}) sharing a single
 * lazy admin connection per client session so failed or rolled-back transactions retain diagnostics.
 */
final class RedshiftMonitoringLog implements Consumer<CopyLoadError>, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RedshiftMonitoringLog.class);
    private static final String UNDEFINED_TABLE_SQLSTATE = "42P01";
    private static final int ASYNC_QUEUE_CAPACITY = 256;
    private static final long ASYNC_SHUTDOWN_WAIT_MS = 2000L;
    static final long DEFAULT_TRANSIENT_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final Runnable POISON_PILL = () -> { };

    private static final String INSERT_LOAD_ERROR = "INSERT INTO floci_internal.copy_load_errors "
            + "(userid, session, tbl, query, starttime, filename, line_number, colname, type, col_length, "
            + "raw_line, raw_field_value, err_code, err_reason, position, copy_job_id) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)";

    private static final String INSERT_LOAD_HISTORY = "INSERT INTO floci_internal.copy_load_history "
            + "(user_id, query_id, transaction_id, session_id, database_name, status, table_name, "
            + "start_time, end_time, duration, data_source, file_format, loaded_rows, loaded_bytes, "
            + "source_file_count, source_file_bytes, file_count_scanned, file_bytes_scanned, error_count, copy_job_id) VALUES ("
            + "CASE WHEN ? > 0 THEN ? ELSE COALESCE((SELECT oid::integer FROM pg_catalog.pg_roles WHERE rolname = ?), 0) END, "
            + "?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERT_QUERY_HISTORY = "INSERT INTO floci_internal.query_history "
            + "(user_id, query_id, query_label, transaction_id, session_id, database_name, query_type, status, "
            + "result_cache_hit, start_time, end_time, elapsed_time, queue_time, execution_time, error_message, "
            + "returned_rows, returned_bytes, query_text, redshift_version, usage_limit, compute_type, "
            + "compile_time, planning_time, lock_wait_time, service_class_id, service_class_name, "
            + "query_priority, short_query_accelerated, user_query_hash, generic_query_hash, query_hash_version, "
            + "result_cache_query_id, username, query_uuid) VALUES ("
            + "CASE WHEN ? > 0 THEN ? ELSE COALESCE((SELECT oid::integer FROM pg_catalog.pg_roles WHERE rolname = ?), 0) END, "
            + "?, 'default', 0, ?, ?, ?, ?, false, ?, ?, ?, 0, ?, ?, ?, ?, ?, '1.0.0', '', ?, 0, 0, 0, ?, ?, ?, ?, ?, ?, 1, 0, ?, ?)";

    private final ConnectionFactory connections;
    private final LongSupplier nanoClock;
    private final long transientBackoffNanos;
    private final TableSlot loadErrorSlot = new TableSlot("floci_internal.copy_load_errors", INSERT_LOAD_ERROR);
    private final TableSlot loadHistorySlot = new TableSlot("floci_internal.copy_load_history", INSERT_LOAD_HISTORY);
    private final TableSlot queryHistorySlot = new TableSlot("floci_internal.query_history", INSERT_QUERY_HISTORY);
    private final ArrayBlockingQueue<Runnable> asyncQueue;
    private final Thread writerThread;
    private Connection connection;
    private volatile boolean accepting = true;
    private volatile boolean closed;

    RedshiftMonitoringLog(ConnectionFactory connections) {
        this(connections, false, System::nanoTime, DEFAULT_TRANSIENT_BACKOFF_NANOS);
    }

    RedshiftMonitoringLog(ConnectionFactory connections,
                          LongSupplier nanoClock, long transientBackoffNanos) {
        this(connections, false, nanoClock, transientBackoffNanos);
    }

    static RedshiftMonitoringLog async(ConnectionFactory connections) {
        return new RedshiftMonitoringLog(connections, true, System::nanoTime, DEFAULT_TRANSIENT_BACKOFF_NANOS);
    }

    private RedshiftMonitoringLog(ConnectionFactory connections, boolean async,
                                  LongSupplier nanoClock, long transientBackoffNanos) {
        this.connections = connections;
        this.nanoClock = nanoClock;
        this.transientBackoffNanos = Math.max(0L, transientBackoffNanos);
        if (async) {
            this.asyncQueue = new ArrayBlockingQueue<>(ASYNC_QUEUE_CAPACITY);
            this.writerThread = Thread.ofVirtual().name("redshift-monitoring-writer").start(this::drainAsyncQueue);
        } else {
            this.asyncQueue = null;
            this.writerThread = null;
        }
    }

    @Override
    public void accept(CopyLoadError error) {
        writeLoadError(error);
    }

    void recordLoad(CopyLoadHistory load) {
        writeLoadHistory(load);
    }

    void recordQuery(QueryHistoryRecord query) {
        if (!accepting || closed) {
            return;
        }
        if (asyncQueue != null) {
            if (!asyncQueue.offer(() -> writeQueryHistory(query))) {
                LOG.debug("Redshift monitoring queue full; dropping query history entry");
            }
            return;
        }
        writeQueryHistory(query);
    }

    private synchronized void writeLoadError(CopyLoadError error) {
        executeInsert(loadErrorSlot, ps -> {
            ps.setInt(1, error.context().userId());
            ps.setInt(2, error.context().sessionId());
            ps.setLong(3, error.context().tableId());
            ps.setInt(4, (int) error.context().queryId());
            ps.setObject(5, LocalDateTime.ofInstant(error.context().started(), ZoneOffset.UTC));
            ps.setString(6, error.filename());
            ps.setLong(7, error.lineNumber());
            ps.setString(8, error.column());
            ps.setString(9, error.type());
            ps.setString(10, error.columnLength());
            ps.setString(11, error.rawLine());
            ps.setString(12, error.rawFieldValue());
            ps.setInt(13, error.code());
            ps.setString(14, error.reason());
            ps.setLong(15, error.context().copyJobId());
        }, "COPY load error for " + error.filename() + " at line " + error.lineNumber());
    }

    private synchronized void writeLoadHistory(CopyLoadHistory load) {
        executeInsert(loadHistorySlot, ps -> {
            ps.setInt(1, load.userId());
            ps.setInt(2, load.userId());
            ps.setString(3, load.username());
            ps.setLong(4, load.queryId());
            ps.setInt(5, load.sessionId());
            ps.setString(6, load.databaseName());
            ps.setString(7, load.status());
            ps.setString(8, load.tableName());
            ps.setObject(9, LocalDateTime.ofInstant(load.startTime(), ZoneOffset.UTC));
            ps.setObject(10, LocalDateTime.ofInstant(load.endTime(), ZoneOffset.UTC));
            ps.setLong(11, load.durationMicros());
            ps.setString(12, load.dataSource());
            ps.setString(13, load.fileFormat());
            ps.setLong(14, load.loadedRows());
            ps.setLong(15, load.loadedBytes());
            ps.setInt(16, load.sourceFileCount());
            ps.setLong(17, load.sourceFileBytes());
            ps.setInt(18, load.sourceFileCount());
            ps.setLong(19, load.sourceFileBytes());
            ps.setLong(20, load.errorCount());
            ps.setLong(21, load.copyJobId());
        }, "COPY load history for " + load.tableName());
    }

    private synchronized void writeQueryHistory(QueryHistoryRecord query) {
        executeInsert(queryHistorySlot, ps -> {
            ps.setInt(1, query.userId());
            ps.setInt(2, query.userId());
            ps.setString(3, query.username());
            ps.setLong(4, query.queryId());
            ps.setInt(5, query.sessionId());
            ps.setString(6, query.databaseName());
            ps.setString(7, query.queryType());
            ps.setString(8, query.status());
            ps.setObject(9, LocalDateTime.ofInstant(query.startTime(), ZoneOffset.UTC));
            ps.setObject(10, LocalDateTime.ofInstant(query.endTime(), ZoneOffset.UTC));
            ps.setLong(11, query.elapsedMicros());
            ps.setLong(12, query.elapsedMicros());
            if (query.errorMessage() == null) {
                ps.setNull(13, Types.VARCHAR);
            } else {
                ps.setString(13, query.errorMessage());
            }
            ps.setLong(14, query.returnedRows());
            ps.setLong(15, query.returnedBytes());
            ps.setString(16, query.queryText());
            ps.setString(17, query.serverless() ? "" : "primary");
            ps.setInt(18, query.serverless() ? -1 : 100);
            ps.setString(19, query.serverless() ? "" : "Default queue");
            ps.setString(20, query.serverless() ? "" : "normal");
            ps.setString(21, query.serverless() ? "" : "false");
            ps.setString(22, query.userQueryHash());
            ps.setString(23, query.genericQueryHash());
            ps.setString(24, query.username());
            ps.setString(25, query.queryUuid());
        }, "query history entry");
    }

    private void executeInsert(TableSlot slot, StatementBinder binder, String description) {
        if (closed || slot.disabled) {
            return;
        }
        long now = nanoClock.getAsLong();
        if (slot.coolingDown && now - slot.retryAfterNanos < 0) {
            return;
        }
        slot.coolingDown = false;
        try {
            if (!ensureConnected()) {
                return;
            }
            if (slot.statement == null) {
                slot.statement = connection.prepareStatement(slot.sql);
            }
            binder.bind(slot.statement);
            slot.statement.executeUpdate();
        } catch (SQLException exception) {
            String sqlState = exception.getSQLState();
            if (UNDEFINED_TABLE_SQLSTATE.equals(sqlState)) {
                LOG.debugv(exception, "{0} unavailable; disabling that monitoring stream", slot.tableName);
                slot.disabled = true;
                slot.closeStatement();
                return;
            }
            LOG.warnv(exception, "Unable to record {0}", description);
            if (transientBackoffNanos > 0) {
                slot.retryAfterNanos = nanoClock.getAsLong() + transientBackoffNanos;
                slot.coolingDown = true;
            }
            if (isConnectionFailure(sqlState)) {
                resetConnection();
            }
        }
    }

    private boolean isConnectionFailure(String sqlState) {
        if (sqlState != null && sqlState.startsWith("08")) {
            return true;
        }
        if (connection == null) {
            return true;
        }
        try {
            return connection.isClosed();
        } catch (SQLException ignored) {
            return true;
        }
    }

    private boolean ensureConnected() throws SQLException {
        if (connection != null) {
            return true;
        }
        Connection opened = connections.open();
        try {
            opened.setAutoCommit(true);
            try (Statement settings = opened.createStatement()) {
                settings.execute("SET lock_timeout = '250ms'");
                settings.execute("SET statement_timeout = '1000ms'");
            }
        } catch (SQLException | RuntimeException exception) {
            try {
                opened.close();
            } catch (SQLException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
        connection = opened;
        return true;
    }

    private void resetConnection() {
        loadErrorSlot.closeStatement();
        loadHistorySlot.closeStatement();
        queryHistorySlot.closeStatement();
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException exception) {
                LOG.debugv(exception, "Unable to close Redshift monitoring connection");
            }
            connection = null;
        }
    }

    private void drainAsyncQueue() {
        while (true) {
            try {
                Runnable task = asyncQueue.take();
                if (task == POISON_PILL) {
                    return;
                }
                task.run();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException exception) {
                LOG.debugv(exception, "Unexpected failure while writing Redshift monitoring entry");
            }
        }
    }

    @Override
    public void close() {
        if (!accepting && closed) {
            return;
        }
        accepting = false;
        if (asyncQueue != null && writerThread != null) {
            if (!asyncQueue.offer(POISON_PILL)) {
                try {
                    asyncQueue.offer(POISON_PILL, 250L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                writerThread.join(ASYNC_SHUTDOWN_WAIT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            resetConnection();
        }
    }

    @FunctionalInterface
    interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private static final class TableSlot {
        final String tableName;
        final String sql;
        PreparedStatement statement;
        boolean disabled;
        boolean coolingDown;
        long retryAfterNanos;

        TableSlot(String tableName, String sql) {
            this.tableName = tableName;
            this.sql = sql;
        }

        void closeStatement() {
            if (statement != null) {
                try {
                    statement.close();
                } catch (SQLException exception) {
                    LOG.debugv(exception, "Unable to close Redshift monitoring statement");
                }
                statement = null;
            }
        }
    }
}
