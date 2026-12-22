package io.floci.aws.services.dms.migration;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/** One connection to the source of a run's changes: its replication slot and the rows of its tables. */
interface ChangeSource extends AutoCloseable {

    /**
     * The next {@code limit} messages of the slot, as {@code pgoutput} writes them, without taking them from the
     * slot: they are returned again until {@link #advance} moves the slot past them.
     */
    List<byte[]> peek(int limit) throws SQLException;

    /** Moves the slot past every change that committed before {@code lsn}. */
    void advance(String lsn) throws SQLException;

    /** The end of the source's log as it is now, which a peek that follows decodes up to. */
    String currentLsn() throws SQLException;

    /** Moves the slot to {@code lsn}, or leaves it where it is when it is already beyond. */
    void advanceToAtLeast(String lsn) throws SQLException;

    /**
     * The text of the read columns of the row of {@code table} whose key is {@code key}, in the order of the table's
     * read columns, or nothing when the source has no such row.
     */
    Optional<List<String>> currentRow(ChangeTable table, List<String> key) throws SQLException;

    @Override
    void close();

    /** Opens a {@link ChangeSource}. */
    @FunctionalInterface
    interface Opener {
        ChangeSource open() throws SQLException, InterruptedException;
    }
}
