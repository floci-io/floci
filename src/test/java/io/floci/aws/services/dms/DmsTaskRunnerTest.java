package io.floci.aws.services.dms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dms.migration.DmsMigrationRun;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker;
import io.floci.aws.services.dms.model.DmsResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The replication task lifecycle when a worker supports the task's endpoints: runs are queued rather than started on
 * a thread, so each test decides when a run executes and what its worker reports.
 */
class DmsTaskRunnerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "123456789012";
    private static final TableName ORDERS = new TableName("app", "orders");
    private static final TableName CUSTOMERS = new TableName("app", "customers");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Deque<Runnable> queued = new ArrayDeque<>();
    private final List<Set<TableName>> completedSeen = new ArrayList<>();
    private StorageFactory storageFactory;
    private Ec2Service ec2Service;
    private RegionResolver regionResolver;
    private DmsMigrationWorker worker;
    private DmsService service;
    private DmsTaskRunner runner;
    private WorkerScript script = run -> { };
    private String sourceArn;
    private String targetArn;
    private String instanceArn;

    interface WorkerScript {
        void fullLoad(DmsMigrationRun run) throws Exception;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        storageFactory = mock(StorageFactory.class);
        // One store per file, so a service built again over the same factory sees what the first one stored.
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        when(storageFactory.create(eq("dms"), anyString(), any(TypeReference.class)))
                .thenAnswer(invocation -> stores.computeIfAbsent(invocation.getArgument(1),
                        file -> AccountAwareStorageBackend.inMemory(ACCOUNT_ID)));
        ec2Service = mock(Ec2Service.class);
        when(ec2Service.describeSubnets(eq(REGION), anyList(), anyMap())).thenAnswer(invocation -> {
            List<String> requested = invocation.getArgument(1);
            return requested.stream().map(id -> subnet(id, "subnet-a".equals(id) ? "us-east-1a" : "us-east-1b"))
                    .toList();
        });
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.buildArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:" + invocation.getArgument(0) + ":" + invocation.getArgument(1) + ":" + ACCOUNT_ID + ":"
                        + invocation.getArgument(2));
        worker = new DmsMigrationWorker() {
            @Override
            public boolean supports(String sourceEngine, String targetEngine) {
                return "postgres".equals(sourceEngine) && "redshift".equals(targetEngine);
            }

            @Override
            public void fullLoad(DmsMigrationRun run) throws Exception {
                completedSeen.add(run.completedTables());
                script.fullLoad(run);
            }
        };
        restart();

        sourceArn = endpoint("src", "source", "postgres");
        targetArn = endpoint("tgt", "target", "redshift");
        ObjectNode group = mapper.createObjectNode().put("ReplicationSubnetGroupIdentifier", "group")
                .put("ReplicationSubnetGroupDescription", "group");
        group.putArray("SubnetIds").add("subnet-a").add("subnet-b");
        service.createReplicationSubnetGroup(group, REGION);
        instanceArn = service.createReplicationInstance(mapper.createObjectNode()
                .put("ReplicationInstanceIdentifier", "rep").put("ReplicationInstanceClass", "dms.t3.micro")
                .put("ReplicationSubnetGroupIdentifier", "group"), REGION)
                .getAttributes().path("ReplicationInstanceArn").asString();
    }

    @Test
    void fullLoadTaskStartsRunsAndStopsOnceEveryTableIsLoaded() {
        String task = createTask("full", "full-load", sourceArn);
        script = run -> {
            run.tableQueued(ORDERS);
            run.tableQueued(CUSTOMERS);
            run.tableLoading(ORDERS);
            assertEquals("running", status(task));
            assertEquals(1, stats(task).path("TablesLoading").asInt());
            assertEquals(1, stats(task).path("TablesQueued").asInt());
            run.tableCompleted(ORDERS, 42);
            run.tableLoading(CUSTOMERS);
            run.tableCompleted(CUSTOMERS, 7);
        };

        JsonNode started = start(task, "start-replication").getAttributes();
        assertEquals("starting", started.path("Status").asString());
        assertTrue(started.path("ReplicationTaskStats").has("FreshStartDate"));
        runQueued();

        ObjectNode described = task(task);
        assertEquals("stopped", described.path("Status").asString());
        assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED", described.path("StopReason").asString());
        assertFalse(described.has("LastFailureMessage"));
        JsonNode stats = described.path("ReplicationTaskStats");
        assertEquals(100, stats.path("FullLoadProgressPercent").asInt());
        assertEquals(2, stats.path("TablesLoaded").asInt());
        assertEquals(0, stats.path("TablesQueued").asInt());
        assertEquals(0, stats.path("TablesLoading").asInt());
        assertEquals(0, stats.path("TablesErrored").asInt());
        for (String date : List.of("FreshStartDate", "StartDate", "StopDate", "FullLoadStartDate",
                "FullLoadFinishDate")) {
            assertTrue(stats.has(date), date);
        }
        assertTrue(stats.has("ElapsedTimeMillis"));

        List<ObjectNode> tables = tableStatistics(task, null);
        assertEquals(List.of("customers", "orders"),
                tables.stream().map(table -> table.path("TableName").asString()).toList());
        assertEquals(42L, tables.get(1).path("FullLoadRows").asLong());
        assertEquals("Table completed", tables.get(1).path("TableState").asString());
        assertTrue(tables.get(1).has("FullLoadStartTime"));
        assertTrue(tables.get(1).has("FullLoadEndTime"));
        assertEquals("Not enabled", tables.get(1).path("ValidationState").asString());
    }

    @Test
    void failingTableIsCountedAndTheOtherTablesStillLoad() {
        String task = createTask("errors", "full-load", sourceArn);
        script = run -> {
            run.tableQueued(ORDERS);
            run.tableQueued(CUSTOMERS);
            run.tableLoading(ORDERS);
            run.tableFailed(ORDERS, "value too long for type character varying(5)");
            run.tableLoading(CUSTOMERS);
            run.tableCompleted(CUSTOMERS, 3);
        };

        start(task, "start-replication");
        runQueued();

        JsonNode stats = stats(task);
        assertEquals("stopped", status(task));
        assertEquals(1, stats.path("TablesErrored").asInt());
        assertEquals(1, stats.path("TablesLoaded").asInt());
        assertEquals(50, stats.path("FullLoadProgressPercent").asInt());
        assertEquals(List.of("app.orders"), tableStatistics(task, filter("table-state", "Table error")).stream()
                .map(table -> table.path("SchemaName").asString() + "." + table.path("TableName").asString())
                .toList());
    }

    @Test
    void workerFailureFailsTheTaskWithItsMessage() {
        String task = createTask("fatal", "full-load", sourceArn);
        script = run -> {
            throw new IllegalStateException("Could not connect to the source endpoint");
        };

        start(task, "start-replication");
        runQueued();

        ObjectNode described = task(task);
        assertEquals("failed", described.path("Status").asString());
        assertEquals("Stop Reason FATAL_ERROR", described.path("StopReason").asString());
        assertEquals("Could not connect to the source endpoint", described.path("LastFailureMessage").asString());
        assertTrue(described.path("ReplicationTaskStats").has("StopDate"));
        assertFalse(described.path("ReplicationTaskStats").has("FullLoadFinishDate"));
    }

    @Test
    void invalidTableMappingsFailTheTaskWhenItStarts() {
        String task = createTask("bad-mappings", "full-load", sourceArn,
                "{\"rules\":[{\"rule-type\":\"transformation\",\"rule-id\":\"1\",\"rule-name\":\"1\"}]}");

        start(task, "start-replication");
        runQueued();

        assertEquals("failed", status(task));
        assertThat(task(task).path("LastFailureMessage").asString(), containsString("selection rule"));
    }

    @Test
    void stopDuringTheLoadCancelsTheTableAndEndsNormally() {
        String task = createTask("stop", "full-load", sourceArn);
        script = run -> {
            run.tableQueued(ORDERS);
            run.tableLoading(ORDERS);
            ObjectNode stopping = service.stopReplicationTask(arnRequest(task), REGION).getAttributes();
            assertEquals("stopping", stopping.path("Status").asString());
            assertTrue(run.stopRequested());
            run.tableCancelled(ORDERS);
        };

        start(task, "start-replication");
        runQueued();

        ObjectNode described = task(task);
        assertEquals("stopped", described.path("Status").asString());
        assertEquals("Stop Reason NORMAL", described.path("StopReason").asString());
        assertEquals("Table cancelled", tableStatistics(task, null).getFirst().path("TableState").asString());
    }

    @Test
    void resumeProcessingKeepsTheTablesTheLastRunCompleted() {
        String task = createTask("resume", "full-load", sourceArn);
        script = run -> {
            run.tableQueued(ORDERS);
            run.tableQueued(CUSTOMERS);
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
            throw new IllegalStateException("source went away");
        };
        start(task, "start-replication");
        runQueued();
        double freshStart = stats(task).path("FreshStartDate").asDouble();

        script = run -> {
            run.tableLoading(CUSTOMERS);
            run.tableCompleted(CUSTOMERS, 5);
        };
        start(task, "resume-processing");
        runQueued();

        assertEquals(Set.of(ORDERS), completedSeen.get(1));
        assertEquals("stopped", status(task));
        assertEquals(freshStart, stats(task).path("FreshStartDate").asDouble());
        assertEquals(2, stats(task).path("TablesLoaded").asInt());
        assertEquals(10L, tableStatistics(task, filter("table-name", "orders")).getFirst().path("FullLoadRows")
                .asLong());
    }

    @Test
    void reloadTargetStartsAfresh() {
        String task = createTask("reload", "full-load", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
        };
        start(task, "start-replication");
        runQueued();

        script = run -> { };
        start(task, "reload-target");
        runQueued();

        assertEquals(Set.of(), completedSeen.get(1));
        assertTrue(tableStatistics(task, null).isEmpty());
        assertEquals(0, stats(task).path("TablesLoaded").asInt());
    }

    @Test
    void fullLoadAndCdcTaskKeepsRunningAfterItsFullLoad() {
        String task = createTask("cdc-after", "full-load-and-cdc", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 1);
        };

        start(task, "start-replication");
        runQueued();

        assertEquals("running", status(task));
        assertTrue(stats(task).has("FullLoadFinishDate"));
        assertNull(task(task).get("StopReason"));

        ObjectNode stopped = service.stopReplicationTask(arnRequest(task), REGION).getAttributes();
        assertEquals("stopped", stopped.path("Status").asString());
        assertEquals("Stop Reason NORMAL", stopped.path("StopReason").asString());
    }

    @Test
    void cdcOnlyTaskRunsNoFullLoad() {
        String task = createTask("cdc-only", "cdc", sourceArn);

        start(task, "start-replication");
        runQueued();

        assertEquals("running", status(task));
        assertTrue(completedSeen.isEmpty());
        assertFalse(stats(task).has("FullLoadStartDate"));
    }

    @Test
    void activeTaskCannotBeStartedModifiedOrDeleted() {
        String task = createTask("busy", "full-load", sourceArn);
        start(task, "start-replication");

        for (Runnable call : List.<Runnable>of(
                () -> start(task, "start-replication"),
                () -> service.modifyReplicationTask(arnRequest(task).put("MigrationType", "cdc"), REGION),
                () -> service.deleteReplicationTask(arnRequest(task), REGION))) {
            AwsException error = assertThrows(AwsException.class, call::run);
            assertEquals("InvalidResourceStateFault", error.getErrorCode());
            assertThat(error.getMessage(), containsString("is starting"));
        }
        runQueued();
    }

    @Test
    void taskWithoutWorkerRunsAtOnceAndStopsNormally() {
        String mysqlSource = endpoint("mysql-src", "source", "mysql");
        String task = createTask("no-worker", "full-load", mysqlSource);

        assertEquals("running", start(task, "start-replication").getAttributes().path("Status").asString());
        assertTrue(queued.isEmpty());
        assertFalse(task(task).has("ReplicationTaskStats"));
        assertTrue(tableStatistics(task, null).isEmpty());

        ObjectNode stopped = service.stopReplicationTask(arnRequest(task), REGION).getAttributes();
        assertEquals("stopped", stopped.path("Status").asString());
        assertEquals("Stop Reason NORMAL", stopped.path("StopReason").asString());
    }

    @Test
    void cdcStartPositionAndTimeTogetherAreRejected() {
        String task = createTask("both-cdc", "cdc", sourceArn);

        AwsException error = assertThrows(AwsException.class, () -> service.startReplicationTask(
                arnRequest(task).put("StartReplicationTaskType", "start-replication")
                        .put("CdcStartPosition", "0/16B6C50").put("CdcStartTime", 1_700_000_000), REGION));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void tableStatisticsPageAndRejectAnOutOfRangePageSize() {
        String task = createTask("paged", "full-load", sourceArn);
        script = run -> {
            for (int i = 0; i < 25; i++) {
                TableName table = new TableName("app", String.format("t%02d", i));
                run.tableLoading(table);
                run.tableCompleted(table, i);
            }
        };
        start(task, "start-replication");
        runQueued();

        PaginatedResult<ObjectNode> first = service.describeTableStatistics(
                arnRequest(task).put("MaxRecords", 20), REGION);
        assertEquals(20, first.items().size());
        PaginatedResult<ObjectNode> second = service.describeTableStatistics(
                arnRequest(task).put("MaxRecords", 20).put("Marker", first.nextToken()), REGION);
        assertEquals(5, second.items().size());
        assertNull(second.nextToken());

        assertEquals(25, service.describeTableStatistics(arnRequest(task).put("MaxRecords", 500), REGION)
                .items().size());
        AwsException tooMany = assertThrows(AwsException.class, () -> service.describeTableStatistics(
                arnRequest(task).put("MaxRecords", 501), REGION));
        assertEquals("InvalidParameterValueException", tooMany.getErrorCode());
        AwsException badFilter = assertThrows(AwsException.class, () -> service.describeTableStatistics(
                filter("replication-task-id", "paged").put("ReplicationTaskArn", task), REGION));
        assertEquals("InvalidParameterValueException", badFilter.getErrorCode());
    }

    @Test
    void deletingTheTaskDeletesItsTableStatistics() {
        String task = createTask("deleted", "full-load", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 1);
        };
        start(task, "start-replication");
        runQueued();

        service.deleteReplicationTask(arnRequest(task), REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> service.describeTableStatistics(arnRequest(task), REGION));
        assertEquals("ResourceNotFoundFault", error.getErrorCode());
    }

    @Test
    void resetStopsARunFromRecordingAnything() {
        String task = createTask("reset", "full-load", sourceArn);
        start(task, "start-replication");

        runner.clear();
        service.clear();
        runQueued();

        assertFalse(runner.isActive(task));
    }

    @Test
    void restartResumesALoadAndSettlesAStoppingTask() {
        String loading = createTask("interrupted", "full-load", sourceArn);
        String stopping = createTask("was-stopping", "full-load", sourceArn);
        // Each run is cut off by Floci going down: the reset makes it record nothing more, as a crash would.
        script = run -> {
            run.tableLoading(ORDERS);
            runner.clear();
        };
        start(loading, "start-replication");
        runQueued();
        script = run -> {
            service.stopReplicationTask(arnRequest(stopping), REGION);
            runner.clear();
        };
        start(stopping, "start-replication");
        runQueued();
        assertEquals("running", status(loading));
        assertEquals("stopping", status(stopping));
        completedSeen.clear();

        restart();
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 1);
        };
        service.resumeInterruptedTasks();

        assertEquals("starting", status(loading));
        assertEquals("stopped", status(stopping));
        assertEquals("Stop Reason NORMAL", task(stopping).path("StopReason").asString());
        runQueued();
        assertEquals("stopped", status(loading));
        assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED", task(loading).path("StopReason").asString());
        assertEquals(1, completedSeen.size());
    }

    @Test
    void restartLeavesATaskWithoutWorkerRunning() {
        String mysqlSource = endpoint("mysql-src", "source", "mysql");
        String task = createTask("no-worker-restart", "full-load", mysqlSource);
        start(task, "start-replication");

        restart();
        service.resumeInterruptedTasks();

        assertEquals("running", status(task));
        assertTrue(queued.isEmpty());
    }

    /** A fresh runner and service over the same stores, as after a restart of Floci. */
    private void restart() {
        runner = new DmsTaskRunner(() -> List.of(worker), queued::add);
        service = new DmsService(storageFactory, ec2Service, regionResolver, runner);
    }

    private void runQueued() {
        while (!queued.isEmpty()) {
            queued.poll().run();
        }
    }

    private String endpoint(String identifier, String type, String engine) {
        return service.createEndpoint(mapper.createObjectNode().put("EndpointIdentifier", identifier)
                        .put("EndpointType", type).put("EngineName", engine), REGION)
                .getAttributes().path("EndpointArn").asString();
    }

    private String createTask(String identifier, String migrationType, String source) {
        return createTask(identifier, migrationType, source,
                "{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\","
                        + "\"object-locator\":{\"schema-name\":\"app\",\"table-name\":\"%\"},"
                        + "\"rule-action\":\"include\"}]}");
    }

    private String createTask(String identifier, String migrationType, String source, String mappings) {
        return service.createReplicationTask(mapper.createObjectNode().put("ReplicationTaskIdentifier", identifier)
                        .put("SourceEndpointArn", source).put("TargetEndpointArn", targetArn)
                        .put("ReplicationInstanceArn", instanceArn).put("MigrationType", migrationType)
                        .put("TableMappings", mappings), REGION)
                .getAttributes().path("ReplicationTaskArn").asString();
    }

    private DmsResource start(String task, String startType) {
        return service.startReplicationTask(arnRequest(task).put("StartReplicationTaskType", startType), REGION);
    }

    private ObjectNode task(String task) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject().put("Name", "replication-task-arn");
        filter.putArray("Values").add(task);
        return service.describeReplicationTasks(request, REGION).items().getFirst().getAttributes();
    }

    private String status(String task) {
        return task(task).path("Status").asString();
    }

    private JsonNode stats(String task) {
        return task(task).path("ReplicationTaskStats");
    }

    private List<ObjectNode> tableStatistics(String task, ObjectNode filters) {
        ObjectNode request = filters == null ? mapper.createObjectNode() : filters;
        request.put("ReplicationTaskArn", task);
        return service.describeTableStatistics(request, REGION).items();
    }

    private ObjectNode filter(String name, String value) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject().put("Name", name);
        filter.putArray("Values").add(value);
        return request;
    }

    private ObjectNode arnRequest(String task) {
        return mapper.createObjectNode().put("ReplicationTaskArn", task);
    }

    private static Subnet subnet(String subnetId, String availabilityZone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setVpcId("vpc-0dms");
        subnet.setAvailabilityZone(availabilityZone);
        subnet.setRegion(REGION);
        return subnet;
    }
}
