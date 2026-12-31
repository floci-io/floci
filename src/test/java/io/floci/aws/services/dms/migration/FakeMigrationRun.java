package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A run that selects every table, stages to {@code stage-bucket} and records what the worker reports. */
final class FakeMigrationRun implements DmsMigrationRun {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final TaskSettings settings;
    private final Set<TableName> completedBefore;
    private final TableMappings mappings;
    final List<TableName> queued = Collections.synchronizedList(new ArrayList<>());
    final List<TableName> completed = Collections.synchronizedList(new ArrayList<>());
    final List<Long> completedRows = Collections.synchronizedList(new ArrayList<>());
    final List<TableName> failed = Collections.synchronizedList(new ArrayList<>());
    final List<TableName> cancelled = Collections.synchronizedList(new ArrayList<>());
    final List<String> changes = Collections.synchronizedList(new ArrayList<>());
    final Map<TableName, String> countedThrough = new HashMap<>();
    final List<String> checkpoints = Collections.synchronizedList(new ArrayList<>());
    volatile boolean stop;
    boolean resumed;
    Set<TableName> errored = Set.of();
    String recoveryCheckpoint;
    ObjectNode sourceEndpoint = MAPPER.createObjectNode();
    String cdcStartPosition;
    Double cdcStartTime;
    String cdcStopPosition;
    String migrationType = "full-load";

    FakeMigrationRun(TaskSettings settings, Set<TableName> completedBefore) {
        this(settings, completedBefore, TableMappings.parse("{\"rules\":[{\"rule-type\":\"selection\","
                + "\"rule-id\":\"1\",\"rule-name\":\"all\",\"object-locator\":{\"schema-name\":\"%\","
                + "\"table-name\":\"%\"},\"rule-action\":\"include\"}]}"));
    }

    FakeMigrationRun(TaskSettings settings, Set<TableName> completedBefore, TableMappings mappings) {
        this.settings = settings;
        this.completedBefore = completedBefore;
        this.mappings = mappings;
    }

    @Override
    public String accountId() {
        return "000000000000";
    }

    @Override
    public String region() {
        return "us-east-1";
    }

    @Override
    public String taskArn() {
        return "arn:aws:dms:us-east-1:000000000000:task:t1";
    }

    @Override
    public String migrationType() {
        return migrationType;
    }

    @Override
    public ObjectNode sourceEndpoint() {
        return sourceEndpoint;
    }

    @Override
    public ObjectNode targetEndpoint() {
        ObjectNode endpoint = MAPPER.createObjectNode();
        endpoint.putObject("RedshiftSettings")
                .put("BucketName", "stage-bucket")
                .put("ServiceAccessRoleArn", "arn:aws:iam::000000000000:role/dms-redshift");
        return endpoint;
    }

    @Override
    public String sourcePassword() {
        return "secret";
    }

    @Override
    public String targetPassword() {
        return "secret";
    }

    @Override
    public TableMappings tableMappings() {
        return mappings;
    }

    @Override
    public TaskSettings settings() {
        return settings;
    }

    @Override
    public Set<TableName> completedTables() {
        return completedBefore;
    }

    @Override
    public boolean stopRequested() {
        return stop;
    }

    @Override
    public void tableQueued(TableName table) {
        queued.add(table);
    }

    @Override
    public void tableLoading(TableName table) {
    }

    @Override
    public void tableCompleted(TableName table, long rows) {
        completed.add(table);
        completedRows.add(rows);
    }

    @Override
    public void tableFailed(TableName table, String message) {
        failed.add(table);
    }

    @Override
    public void tableCancelled(TableName table) {
        cancelled.add(table);
    }

    @Override
    public Set<TableName> erroredTables() {
        return errored;
    }

    @Override
    public String recoveryCheckpoint() {
        return recoveryCheckpoint;
    }

    @Override
    public boolean resumed() {
        return resumed;
    }

    @Override
    public String cdcStartPosition() {
        return cdcStartPosition;
    }

    @Override
    public Double cdcStartTime() {
        return cdcStartTime;
    }

    @Override
    public String cdcStopPosition() {
        return cdcStopPosition;
    }

    @Override
    public void tableChanges(TableName table, long inserts, long updates, long deletes, String through) {
        changes.add(table.schema() + "." + table.table() + " +" + inserts + " ~" + updates + " -" + deletes);
        countedThrough.put(table, through);
    }

    @Override
    public String changesCountedThrough(TableName table) {
        return countedThrough.get(table);
    }

    @Override
    public void checkpoint(String checkpoint) {
        checkpoints.add(checkpoint);
    }
}
