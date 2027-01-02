package io.floci.aws.services.redshift.proxy;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-database {@code query_id} generator lazily seeded from the highest existing ID across
 * Redshift monitoring tables so adopted containers never reuse prior {@code query_id} values.
 */
final class QueryIdSequence {
    private static final Logger LOG = Logger.getLogger(QueryIdSequence.class);
    private static final String UNDEFINED_TABLE_SQLSTATE = "42P01";
    private static final String[] MAX_ID_QUERIES = {
            "SELECT COALESCE(MAX(query_id), 0) FROM floci_internal.query_history",
            "SELECT COALESCE(MAX(query_id), 0) FROM floci_internal.copy_load_history",
            "SELECT COALESCE(MAX(query)::bigint, 0) FROM floci_internal.copy_load_errors"
    };

    private final RedshiftMonitoringLog.ConnectionFactory connections;
    private final AtomicLong current = new AtomicLong();
    private volatile boolean seeded;

    QueryIdSequence(RedshiftMonitoringLog.ConnectionFactory connections) {
        this.connections = connections;
    }

    long nextId() {
        if (!seeded) {
            seedIfNeeded();
        }
        return current.incrementAndGet();
    }

    private synchronized void seedIfNeeded() {
        if (seeded) {
            return;
        }
        long maxExisting = 0L;
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET lock_timeout = '250ms'");
                statement.execute("SET statement_timeout = '1000ms'");
                for (String sql : MAX_ID_QUERIES) {
                    maxExisting = Math.max(maxExisting, readMaxId(statement, sql));
                }
            }
        } catch (SQLException exception) {
            LOG.debugv(exception, "Unable to seed Redshift query_id sequence from existing monitoring tables");
        }
        if (maxExisting > 0L) {
            current.accumulateAndGet(maxExisting, Math::max);
        }
        seeded = true;
    }

    private static long readMaxId(Statement statement, String sql) {
        try (ResultSet rs = statement.executeQuery(sql)) {
            if (rs.next()) {
                return Math.max(0L, rs.getLong(1));
            }
        } catch (SQLException exception) {
            if (!UNDEFINED_TABLE_SQLSTATE.equals(exception.getSQLState())) {
                LOG.debugv(exception, "Unable to inspect monitoring table for query_id seeding: {0}", sql);
            }
        }
        return 0L;
    }
}
