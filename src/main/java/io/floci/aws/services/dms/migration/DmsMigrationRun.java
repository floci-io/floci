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
