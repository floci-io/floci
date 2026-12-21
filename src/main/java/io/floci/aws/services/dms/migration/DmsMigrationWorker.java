package io.floci.aws.services.dms.migration;

/**
 * Moves the data of a replication task between one kind of source endpoint and one kind of target endpoint. A
 * worker is a CDI bean; the task runner picks the first that {@link #supports} the task's two engines, and a task no
 * worker supports is left {@code running} without moving data.
 */
public interface DmsMigrationWorker {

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
}
