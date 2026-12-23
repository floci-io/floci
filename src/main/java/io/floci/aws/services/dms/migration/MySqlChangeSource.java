package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;

import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** One stream of whole transactions read from a MySQL or MariaDB binary log. */
interface MySqlChangeSource extends AutoCloseable {

    /**
     * One committed transaction (or a standalone {@code TRUNCATE TABLE}).
     *
     * @param endPosition the binlog position immediately after the transaction's commit event
     * @param commitTime  the event timestamp reported by the server, at second precision
     * @param events      the row changes and truncates in commit order
     */
    record MySqlTransaction(MySqlBinlogPosition endPosition, Instant commitTime, List<RowEvent> events) {
    }

    /** One row-level change or truncate inside a transaction, keyed by physical column name. */
    sealed interface RowEvent {

        TableName table();

        record Insert(TableName table, Map<String, Serializable> row) implements RowEvent {
        }

        record Update(TableName table, Map<String, Serializable> before,
                      Map<String, Serializable> after) implements RowEvent {
        }

        record Delete(TableName table, Map<String, Serializable> before) implements RowEvent {
        }

        record Truncate(TableName table) implements RowEvent {
        }
    }

    /**
     * Returns available complete transactions up to approximately {@code maxChanges} events, waiting up to
     * {@code wait} when none are queued yet. Never splits a transaction.
     */
    List<MySqlTransaction> pollTransactions(int maxChanges, Duration wait) throws Exception;

    @Override
    void close();

    /** Opens a {@link MySqlChangeSource} starting at {@code startPosition}. */
    @FunctionalInterface
    interface Opener {
        MySqlChangeSource open(MySqlBinlogPosition startPosition) throws Exception;
    }
}
