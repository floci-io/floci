package io.floci.aws.services.dms.migration;

import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * One run of a replication task, as its worker sees it: the endpoints and settings it reads, where to report
 * progress, and whether the task has been asked to stop. Every progress call is recorded at once, so
 * {@code DescribeTableStatistics} and {@code DescribeReplicationTasks} follow the load as it happens.
 */
public interface DmsMigrationRun {

    String accountId();

    String region();

    String taskArn();

    /** {@code full-load}, {@code cdc} or {@code full-load-and-cdc}. */
    String migrationType();

    /** The source endpoint as {@code DescribeEndpoints} returns it. */
    ObjectNode sourceEndpoint();

    /** The target endpoint as {@code DescribeEndpoints} returns it. */
    ObjectNode targetEndpoint();

    /** The {@code Password} the source endpoint was created or last modified with, which no describe returns. */
    String sourcePassword();

    /** The {@code Password} the target endpoint was created or last modified with, which no describe returns. */
    String targetPassword();

    TableMappings tableMappings();

    TaskSettings settings();

    /**
     * The tables an earlier run of the task completed, which a run started with {@code resume-processing} does not
     * load again; empty for a run that starts afresh.
     */
    Set<TableName> completedTables();

    boolean stopRequested();

    /**
     * Whether this run carries on from an earlier one of the task, which a restart or {@code resume-processing}
     * starts, rather than starting afresh.
     */
    boolean resumed();

    /** The {@code CdcStartPosition} the run starts replicating changes at, or {@code null}. */
    String cdcStartPosition();

    /** The {@code CdcStartTime} the run starts replicating changes at, in seconds since the epoch, or {@code null}. */
    Double cdcStartTime();

    /** The {@code CdcStopPosition} the run stops replicating changes at, or {@code null}. */
    String cdcStopPosition();

    /**
     * The changes a batch applied to the table, which add to its {@code Inserts}, {@code Updates} and {@code Deletes}
     * and to the matching {@code Applied} counters. A table the run has not reported before is {@code Table completed}.
     * The counters and {@code countedThrough} are saved together, so no change is counted twice or left out.
     *
     * @param countedThrough the end of the last transaction the counts include
     */
    void tableChanges(TableName table, long inserts, long updates, long deletes, String countedThrough);

    /** The end of the last transaction whose changes the table's counters include, or {@code null}. */
    String changesCountedThrough(TableName table);

    /** The tables that ended in {@code Table error}, whose changes a run does not apply. */
    Set<TableName> erroredTables();

    /** The checkpoint an earlier run recorded, or {@code null} when none applied a change. */
    String recoveryCheckpoint();

    /** Where the source resumes replicating changes after the last batch applied: the task's recovery checkpoint. */
    void checkpoint(String checkpoint);

    /** The table is selected and waits to be loaded: {@code Before load}. */
    void tableQueued(TableName table);

    /** The table is being loaded: {@code Full load}. */
    void tableLoading(TableName table);

    /** The table is loaded with {@code rows} rows: {@code Table completed}. */
    void tableCompleted(TableName table, long rows);

    /** The table could not be loaded: {@code Table error}. The run goes on with the other tables. */
    void tableFailed(TableName table, String message);

    /** The run stopped while the table was loading: {@code Table cancelled}. */
    void tableCancelled(TableName table);

    /** A source table, by the schema and name the source reports. */
    record TableName(String schema, String table) {
    }
}
