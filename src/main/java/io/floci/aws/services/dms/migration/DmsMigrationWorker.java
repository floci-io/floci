package io.floci.aws.services.dms.migration;

/**
 * Moves the data of a replication task between one kind of source endpoint and one kind of target endpoint. A
 * worker is a CDI bean; the task runner picks the first that {@link #supports} the task's two engines, and a task no
 * worker supports is left {@code running} without moving data.
 */
public interface DmsMigrationWorker {

    /** What one {@link ChangeFeed#applyNext} did. */
    enum ChangeStep {
        /** A batch of changes reached the target. */
        APPLIED,
        /** The source had no change to apply. */
        IDLE,
        /** The run reached its {@code server_time} stop position. */
        STOPPED_AT_SERVER_TIME,
        /** The run reached its {@code commit_time} stop position. */
        STOPPED_AT_COMMIT_TIME
    }

    /** The source's changes of one run, which the run applies to the target one batch at a time. */
    interface ChangeFeed extends AutoCloseable {

        /**
         * Applies the next batch of whole transactions to the target and records where the source resumes after it.
         * A batch the target applied and the source did not acknowledge is applied again by the next run, so applying
         * a change twice leaves the same rows.
         *
         * @throws Exception when the task cannot go on, such as a source that lost its replication slot
         */
        ChangeStep applyNext() throws Exception;

        @Override
        void close();
    }

    /**
     * Whether this worker moves data from an endpoint of {@code sourceEngine} to one of {@code targetEngine}, both
     * the {@code EngineName} DMS reports, such as {@code postgres} and {@code redshift}.
     */
    boolean supports(String sourceEngine, String targetEngine);

    /**
     * Runs the full load of {@code run} on the calling thread, reporting each table through {@code run}. It returns
     * once every selected table is completed, failed or cancelled; a table that fails is reported with
     * {@link DmsMigrationRun#tableFailed} and the others still load. It returns early, reporting the table it was
     * on as cancelled, once {@link DmsMigrationRun#stopRequested()} is true.
     *
     * @throws Exception when the task as a whole cannot go on, such as an unreachable source; the task then fails
     *                   with the exception's message
     */
    void fullLoad(DmsMigrationRun run) throws Exception;

    /**
     * Whether this worker also replicates the changes made to the source, for a task of type {@code cdc} or
     * {@code full-load-and-cdc}. A worker that does not leaves such a task {@code running} once its full load is
     * done, without moving a change.
     */
    default boolean replicatesChanges() {
        return false;
    }

    /**
     * Starts capturing the changes of the source for {@code run}, before the full load so that no change made while
     * it runs is lost. A run that {@linkplain DmsMigrationRun#resumed() resumes} carries on from where the capture
     * of the last run stopped.
     *
     * @throws Exception when changes cannot be captured, such as a source without logical replication; the task then
     *                   fails with the exception's message
     */
    default ChangeFeed openChanges(DmsMigrationRun run) throws Exception {
        throw new UnsupportedOperationException("This worker does not replicate changes.");
    }

    /**
     * Stops capturing the changes of the source for {@code run} for good, which releases what the capture holds on the
     * source: the task has been deleted.
     */
    default void releaseChanges(DmsMigrationRun run) throws Exception {
    }
}
