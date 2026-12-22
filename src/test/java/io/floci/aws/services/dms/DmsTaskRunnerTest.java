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
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeFeed;
import io.floci.aws.services.dms.migration.DmsMigrationWorker.ChangeStep;
import io.floci.aws.services.dms.model.DmsResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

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
    /** Opens the changes of a run; a worker with none does not replicate changes. */
    private Function<DmsMigrationRun, ChangeFeed> changes;
    private final List<String> events = new ArrayList<>();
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
                events.add("fullLoad");
                completedSeen.add(run.completedTables());
                script.fullLoad(run);
            }

            @Override
            public boolean replicatesChanges() {
                return changes != null;
            }

            @Override
            public ChangeFeed openChanges(DmsMigrationRun run) {
                events.add("open resumed=" + run.resumed() + " position=" + run.cdcStartPosition()
                        + " stop=" + run.cdcStopPosition());
                return changes.apply(run);
            }

            @Override
            public void releaseChanges(DmsMigrationRun run) {
                events.add("release");
            }
        };
        restart();
        createFixture();
    }

    /** The endpoints and replication instance every task here runs between and on. */
    private void createFixture() {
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
    void theRunSignsInWithTheEndpointPasswordsThatNoResponseReturns() {
        JsonNode created = service.createEndpoint(mapper.createObjectNode().put("EndpointIdentifier", "pw-src")
                .put("EndpointType", "source").put("EngineName", "postgres").put("Password", "source-pw"), REGION)
                .getAttributes();
        String source = created.path("EndpointArn").asString();
        JsonNode modified = service.modifyEndpoint(mapper.createObjectNode().put("EndpointArn", targetArn)
                .put("Password", "target-pw"), REGION).getAttributes();
        assertFalse(created.has("Password"));
        assertFalse(modified.has("Password"));
        assertFalse(service.describeEndpoints(mapper.createObjectNode(), REGION).items().stream()
                .anyMatch(endpoint -> endpoint.getAttributes().has("Password")));

        // Rebuilt over the same stores: the passwords survive a restart with the endpoints.
        restart();
        String task = createTask("passwords", "full-load", source);
        List<String> seen = new ArrayList<>();
        script = run -> {
            seen.add(run.sourcePassword());
            seen.add(run.targetPassword());
        };
        start(task, "start-replication");
        runQueued();

        assertEquals(List.of("source-pw", "target-pw"), seen);
    }

    @Test
    void anEndpointWhosePasswordIsNotAStringIsNotCreated() {
        ObjectNode request = mapper.createObjectNode().put("EndpointIdentifier", "bad-pw")
                .put("EndpointType", "source").put("EngineName", "postgres").put("Password", 123);

        AwsException refused = assertThrows(AwsException.class, () -> service.createEndpoint(request, REGION));
        assertEquals("SerializationException", refused.getErrorCode());

        request.put("Password", "now-a-string");
        assertEquals("bad-pw", service.createEndpoint(request, REGION).getAttributes()
                .path("EndpointIdentifier").asString());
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
    void invalidTableMappingsAndSettingsAreRejectedWhenTheTaskIsCreatedOrModified() {
        AwsException mappings = assertThrows(AwsException.class, () -> createTask("bad-mappings", "full-load",
                sourceArn, "{\"rules\":[{\"rule-type\":\"transformation\",\"rule-id\":\"1\",\"rule-name\":\"1\"}]}"));
        assertEquals("InvalidParameterValueException", mappings.getErrorCode());
        assertThat(mappings.getMessage(), containsString("selection rule"));

        String task = createTask("bad-settings", "full-load", sourceArn);
        AwsException settings = assertThrows(AwsException.class, () -> service.modifyReplicationTask(
                arnRequest(task).put("ReplicationTaskSettings", "{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":50}}"),
                REGION));
        assertEquals("InvalidParameterValueException", settings.getErrorCode());
        assertThat(settings.getMessage(), containsString("MaxFullLoadSubTasks"));
    }

    @Test
    void workerErrorFailsTheTaskAndReleasesIt() {
        String task = createTask("error", "full-load", sourceArn);
        script = run -> {
            throw new NoClassDefFoundError("org/postgresql/Driver");
        };

        start(task, "start-replication");
        runQueued();

        assertEquals("failed", status(task));
        assertEquals("org/postgresql/Driver", task(task).path("LastFailureMessage").asString());
        assertFalse(runner.isActive(task));
    }

    @Test
    void workerFailingAfterAStopEndsTheTaskAsAStop() {
        String task = createTask("stop-then-fail", "full-load", sourceArn);
        script = run -> {
            service.stopReplicationTask(arnRequest(task), REGION);
            throw new IllegalStateException("connection closed");
        };

        start(task, "start-replication");
        runQueued();

        ObjectNode described = task(task);
        assertEquals("stopped", described.path("Status").asString());
        assertEquals("Stop Reason NORMAL", described.path("StopReason").asString());
        assertFalse(described.has("LastFailureMessage"));
    }

    @Test
    void stopAcceptedBeforeTheOutcomeIsRecordedWinsOverAnyOutcome() {
        for (DmsTaskRunner.Outcome outcome : List.of(DmsTaskRunner.Outcome.FULL_LOAD_FINISHED,
                DmsTaskRunner.Outcome.FAILED)) {
            String identifier = "race-" + outcome.name().toLowerCase(Locale.ROOT).replace('_', '-');
            String task = createTask(identifier, "full-load", sourceArn);
            start(task, "start-replication");
            DmsTaskRunner.Submission run = new DmsTaskRunner.Submission(ACCOUNT_ID, REGION,
                    REGION + "::" + task.substring(task.lastIndexOf(':') + 1),
                    task, "full-load", mapper.createObjectNode(), mapper.createObjectNode(), null, null, null, null,
                    List.of(), Set.of());
            // The run has chosen its outcome, and a stop arrives before it is recorded.
            service.journal().running(run, () -> true);
            assertEquals("stopping", service.stopReplicationTask(arnRequest(task), REGION).getAttributes()
                    .path("Status").asString());
            service.journal().finished(run, () -> true, outcome, "source went away", () -> { });

            ObjectNode described = task(task);
            assertEquals("stopped", described.path("Status").asString(), outcome.name());
            assertEquals("Stop Reason NORMAL", described.path("StopReason").asString(), outcome.name());
            assertFalse(described.has("LastFailureMessage"), outcome.name());
            assertEquals(outcome == DmsTaskRunner.Outcome.FULL_LOAD_FINISHED,
                    described.path("ReplicationTaskStats").has("FullLoadFinishDate"), outcome.name());
            queued.clear();
            runner.cancelAll();
        }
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
    void resumeProcessingDropsTablesTheMappingsNoLongerSelect() {
        String task = createTask("narrowed", "full-load", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
            run.tableLoading(CUSTOMERS);
            run.tableCompleted(CUSTOMERS, 4);
            throw new IllegalStateException("source went away");
        };
        start(task, "start-replication");
        runQueued();

        service.modifyReplicationTask(arnRequest(task).put("TableMappings", mappings("orders")), REGION);
        script = run -> { };
        start(task, "resume-processing");
        runQueued();

        assertEquals(Set.of(ORDERS), completedSeen.get(1));
        assertEquals(List.of("orders"), tableStatistics(task, null).stream()
                .map(table -> table.path("TableName").asString()).toList());
        assertEquals(1, stats(task).path("TablesLoaded").asInt());
    }

    @Test
    void resumeProcessingIntoAnotherTargetSchemaIsRefused() {
        String task = createTask("moved", "full-load", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
            throw new IllegalStateException("source went away");
        };
        start(task, "start-replication");
        runQueued();

        service.modifyReplicationTask(arnRequest(task).put("ReplicationTaskSettings",
                "{\"TargetMetadata\":{\"TargetSchema\":\"dw\"}}"), REGION);
        AwsException error = assertThrows(AwsException.class, () -> start(task, "resume-processing"));
        assertEquals("InvalidResourceStateFault", error.getErrorCode());
        assertThat(error.getMessage(), containsString("reload-target"));
        assertEquals("failed", status(task));

        script = run -> { };
        assertEquals("starting", start(task, "reload-target").getAttributes().path("Status").asString());
        runQueued();
        assertEquals(Set.of(), completedSeen.get(1));
    }

    @Test
    void resumeProcessingWithChangedTransformationRulesIsRefused() {
        String task = createTask("renamed", "full-load", sourceArn, mappingsRenaming("orders", "purchases"));
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
            throw new IllegalStateException("source went away");
        };
        start(task, "start-replication");
        runQueued();

        start(task, "resume-processing");
        assertEquals("starting", status(task));
        runQueued();

        service.modifyReplicationTask(arnRequest(task).put("TableMappings", mappingsRenaming("orders", "sales")),
                REGION);
        AwsException error = assertThrows(AwsException.class, () -> start(task, "resume-processing"));
        assertEquals("InvalidResourceStateFault", error.getErrorCode());
        assertThat(error.getMessage(), containsString("transformation rules"));
        assertThat(error.getMessage(), containsString("reload-target"));

        script = run -> { };
        assertEquals("starting", start(task, "reload-target").getAttributes().path("Status").asString());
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
    void reloadAskedDuringTheFullLoadLoadsTheTablesAgainAfterIt() {
        String task = createTask("reload-during", "full-load", sourceArn);
        List<Boolean> customersSelected = new ArrayList<>();
        script = run -> {
            customersSelected.add(run.tableMappings().selects("app", "customers", false));
            if (completedSeen.size() == 1) {
                run.tableLoading(ORDERS);
                run.tableCompleted(ORDERS, 10);
                run.tableLoading(CUSTOMERS);
                assertEquals(task, service.reloadTables(reloadRequest(task, ORDERS), REGION));
                ObjectNode orders = tableStatistics(task, filter("table-name", "orders")).getFirst();
                assertEquals("Table is being reloaded", orders.path("TableState").asString());
                assertTrue(orders.path("FullLoadReloaded").asBoolean());
                assertEquals(2, stats(task).path("TablesLoading").asInt());
                run.tableCompleted(CUSTOMERS, 4);
            } else {
                run.tableLoading(ORDERS);
                assertEquals("Table is being reloaded",
                        tableStatistics(task, filter("table-name", "orders")).getFirst().path("TableState")
                                .asString());
                run.tableCompleted(ORDERS, 12);
            }
        };

        start(task, "start-replication");
        runQueued();

        assertEquals(List.of(Set.of(), Set.of()), completedSeen);
        assertEquals(List.of(true, false), customersSelected);
        assertEquals("stopped", status(task));
        assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED", task(task).path("StopReason").asString());
        ObjectNode orders = tableStatistics(task, filter("table-name", "orders")).getFirst();
        assertEquals("Table completed", orders.path("TableState").asString());
        assertEquals(12L, orders.path("FullLoadRows").asLong());
        assertTrue(orders.path("FullLoadReloaded").asBoolean());
        assertFalse(tableStatistics(task, filter("table-name", "customers")).getFirst().path("FullLoadReloaded")
                .asBoolean());
        assertEquals(2, stats(task).path("TablesLoaded").asInt());
        assertEquals(0, stats(task).path("TablesLoading").asInt());
    }

    @Test
    void reloadOfARunningCdcTaskAfterItsFullLoadRunsAPassOfItsOwn() {
        String task = createTask("reload-after", "full-load-and-cdc", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
            run.tableLoading(CUSTOMERS);
            run.tableCompleted(CUSTOMERS, 4);
        };
        start(task, "start-replication");
        runQueued();
        assertEquals("running", status(task));

        script = run -> {
            assertFalse(run.tableMappings().selects("app", "orders", false));
            run.tableLoading(CUSTOMERS);
            run.tableCompleted(CUSTOMERS, 6);
        };
        service.reloadTables(reloadRequest(task, CUSTOMERS), REGION);
        assertEquals("Table is being reloaded",
                tableStatistics(task, filter("table-name", "customers")).getFirst().path("TableState").asString());
        assertEquals(1, stats(task).path("TablesLoading").asInt());
        assertEquals(1, stats(task).path("TablesLoaded").asInt());
        runQueued();

        assertEquals(Set.of(), completedSeen.get(1));
        assertEquals("running", status(task));
        ObjectNode customers = tableStatistics(task, filter("table-name", "customers")).getFirst();
        assertEquals("Table completed", customers.path("TableState").asString());
        assertEquals(6L, customers.path("FullLoadRows").asLong());
        assertEquals(2, stats(task).path("TablesLoaded").asInt());
    }

    @Test
    void stopBeforeAReloadIsLoadedCancelsTheTable() {
        String task = createTask("reload-stop", "full-load", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
            service.reloadTables(reloadRequest(task, ORDERS), REGION);
            service.stopReplicationTask(arnRequest(task), REGION);
        };

        start(task, "start-replication");
        runQueued();

        assertEquals(1, completedSeen.size());
        assertEquals("stopped", status(task));
        assertEquals("Stop Reason NORMAL", task(task).path("StopReason").asString());
        assertEquals("Table cancelled", tableStatistics(task, null).getFirst().path("TableState").asString());
        assertEquals(0, stats(task).path("TablesLoading").asInt());
    }

    @Test
    void restartResumesAnInterruptedReload() {
        String task = createTask("reload-restart", "full-load-and-cdc", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
        };
        start(task, "start-replication");
        runQueued();
        service.reloadTables(reloadRequest(task, ORDERS), REGION);
        queued.clear();

        restart();
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 11);
        };
        service.resumeInterruptedTasks();
        runQueued();

        assertEquals(Set.of(), completedSeen.getLast());
        assertEquals("running", status(task));
        ObjectNode orders = tableStatistics(task, null).getFirst();
        assertEquals("Table completed", orders.path("TableState").asString());
        assertEquals(11L, orders.path("FullLoadRows").asLong());
    }

    @Test
    void reloadTablesIsValidatedAndNeedsARunningTask() {
        String task = createTask("reload-checks", "full-load-and-cdc", sourceArn);
        AwsException notRunning = assertThrows(AwsException.class,
                () -> service.reloadTables(reloadRequest(task, ORDERS), REGION));
        assertEquals("InvalidResourceStateFault", notRunning.getErrorCode());

        start(task, "start-replication");
        runQueued();
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.reloadTables(reloadRequest(task, ORDERS).put("ReloadOption", "everything"), REGION))
                .getErrorCode());
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.reloadTables(arnRequest(task), REGION)).getErrorCode());
        ObjectNode unnamed = arnRequest(task);
        unnamed.putArray("TablesToReload").addObject().put("SchemaName", "app");
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.reloadTables(unnamed, REGION)).getErrorCode());

        assertEquals(task, service.reloadTables(reloadRequest(task, ORDERS).put("ReloadOption", "validate-only"),
                REGION));
        assertTrue(queued.isEmpty());
    }

    @Test
    void reloadTablesRejectsAnEmptyListAndNamesThatAreNotStrings() {
        String task = createTask("reload-input", "full-load-and-cdc", sourceArn);
        start(task, "start-replication");
        runQueued();

        ObjectNode empty = arnRequest(task);
        empty.putArray("TablesToReload");
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.reloadTables(empty, REGION)).getErrorCode());
        ObjectNode numbered = arnRequest(task);
        numbered.putArray("TablesToReload").addObject().put("SchemaName", 123).put("TableName", true);
        assertEquals("SerializationException", assertThrows(AwsException.class,
                () -> service.reloadTables(numbered, REGION)).getErrorCode());
        ObjectNode scalar = arnRequest(task);
        scalar.putArray("TablesToReload").add("app.orders");
        assertEquals("SerializationException", assertThrows(AwsException.class,
                () -> service.reloadTables(scalar, REGION)).getErrorCode());
        for (JsonNode notAList : List.of(mapper.createObjectNode(), mapper.createObjectNode().stringNode("app.orders"),
                mapper.createObjectNode().numberNode(1))) {
            ObjectNode request = arnRequest(task);
            request.set("TablesToReload", notAList);
            assertEquals("SerializationException", assertThrows(AwsException.class,
                    () -> service.reloadTables(request, REGION)).getErrorCode());
        }
        ObjectNode explicitNull = arnRequest(task);
        explicitNull.putNull("TablesToReload");
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.reloadTables(explicitNull, REGION)).getErrorCode());
        assertTrue(queued.isEmpty());
    }

    @Test
    void reloadedTableTheSourceNoLongerHasEndsInError() {
        String task = loadOrders("reload-gone", "full-load-and-cdc");
        script = run -> { };

        service.reloadTables(reloadRequest(task, ORDERS), REGION);
        runQueued();

        assertEquals("running", status(task));
        assertEquals("Table error", tableStatistics(task, null).getFirst().path("TableState").asString());
        assertEquals(0, stats(task).path("TablesLoading").asInt());
        assertEquals(1, stats(task).path("TablesErrored").asInt());
    }

    @Test
    void reloadThatFailsBeforeAnyTableLeavesNoneLoading() {
        String task = loadOrders("reload-fails", "full-load-and-cdc");
        script = run -> {
            throw new IllegalStateException("source went away");
        };

        service.reloadTables(reloadRequest(task, ORDERS), REGION);
        runQueued();

        assertEquals("failed", status(task));
        assertEquals("Table error", tableStatistics(task, null).getFirst().path("TableState").asString());
        assertEquals(0, stats(task).path("TablesLoading").asInt());
    }

    @Test
    void reloadAskedWhileTheTableLoadsSurvivesARestart() {
        String task = createTask("reload-lost", "full-load", sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            service.reloadTables(reloadRequest(task, ORDERS), REGION);
            run.tableCompleted(ORDERS, 10);
            assertEquals("Table is being reloaded",
                    tableStatistics(task, null).getFirst().path("TableState").asString());
            assertEquals(1, stats(task).path("TablesLoading").asInt());
            runner.cancelAll();
        };
        start(task, "start-replication");
        runQueued();

        restart();
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 11);
        };
        service.resumeInterruptedTasks();
        runQueued();

        assertEquals(Set.of(), completedSeen.getLast());
        assertEquals("stopped", status(task));
        ObjectNode orders = tableStatistics(task, null).getFirst();
        assertEquals("Table completed", orders.path("TableState").asString());
        assertEquals(11L, orders.path("FullLoadRows").asLong());
        assertTrue(orders.path("FullLoadReloaded").asBoolean());
    }

    @Test
    void restartResumesAnInterruptedReloadOfACdcTask() {
        String task = createTask("reload-cdc", "cdc", sourceArn);
        start(task, "start-replication");
        runQueued();
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
        };
        service.reloadTables(reloadRequest(task, ORDERS), REGION);
        runQueued();
        service.reloadTables(reloadRequest(task, ORDERS), REGION);
        queued.clear();

        restart();
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 11);
        };
        service.resumeInterruptedTasks();
        runQueued();

        assertEquals("running", status(task));
        ObjectNode orders = tableStatistics(task, null).getFirst();
        assertEquals("Table completed", orders.path("TableState").asString());
        assertEquals(11L, orders.path("FullLoadRows").asLong());
        assertEquals(0, stats(task).path("TablesLoading").asInt());
    }

    @Test
    void restartCancelsTheReloadOfAStoppingTask() {
        String task = loadOrders("reload-stopping", "full-load-and-cdc");
        service.reloadTables(reloadRequest(task, ORDERS), REGION);
        service.stopReplicationTask(arnRequest(task), REGION);
        queued.clear();

        restart();
        service.resumeInterruptedTasks();

        assertEquals("stopped", status(task));
        assertEquals("Table cancelled", tableStatistics(task, null).getFirst().path("TableState").asString());
        assertEquals(0, stats(task).path("TablesLoading").asInt());
    }

    /** A task whose first run loaded {@code app.orders}. */
    private String loadOrders(String identifier, String migrationType) {
        String task = createTask(identifier, migrationType, sourceArn);
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 10);
        };
        start(task, "start-replication");
        runQueued();
        return task;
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
    void tableStatisticsPagesKeepDottedNamesApart() {
        String task = createTask("dotted", "full-load", sourceArn, "{\"rules\":[{\"rule-type\":\"selection\","
                + "\"rule-id\":\"1\",\"rule-name\":\"1\",\"object-locator\":{\"schema-name\":\"%\","
                + "\"table-name\":\"%\"},\"rule-action\":\"include\"}]}");
        script = run -> {
            for (int i = 0; i < 19; i++) {
                run.tableQueued(new TableName("a", String.format("a%02d", i)));
            }
            // Joined with a period, both of these would read a.b.c.
            run.tableQueued(new TableName("a", "b.c"));
            run.tableQueued(new TableName("a.b", "c"));
        };
        start(task, "start-replication");
        runQueued();

        PaginatedResult<ObjectNode> first = service.describeTableStatistics(
                arnRequest(task).put("MaxRecords", 20), REGION);
        assertEquals("b.c", first.items().getLast().path("TableName").asString());
        PaginatedResult<ObjectNode> second = service.describeTableStatistics(
                arnRequest(task).put("MaxRecords", 20).put("Marker", first.nextToken()), REGION);
        assertEquals(List.of("a.b.c"), second.items().stream()
                .map(table -> table.path("SchemaName").asString() + "." + table.path("TableName").asString())
                .toList());
    }

    @Test
    void tableStatisticsFilterWithoutANameIsRejected() {
        String task = createTask("unnamed-filter", "full-load", sourceArn);
        ObjectNode omitted = arnRequest(task);
        omitted.putArray("Filters").addObject().putArray("Values").add("app");
        ObjectNode explicitNull = arnRequest(task);
        ObjectNode filter = explicitNull.putArray("Filters").addObject().putNull("Name");
        filter.putArray("Values").add("app");

        for (ObjectNode request : List.of(omitted, explicitNull)) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.describeTableStatistics(request, REGION));
            assertEquals("InvalidParameterValueException", error.getErrorCode());
        }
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

        service.beforeReset();
        service.clear();
        runQueued();

        assertFalse(runner.isActive(task));
    }

    @Test
    void runCancelledByAResetCannotWriteToATaskCreatedAfterIt() {
        String task = createTask("reset-twin", "full-load", sourceArn);
        List<String> recreated = new ArrayList<>();
        script = run -> {
            run.tableLoading(ORDERS);
            service.beforeReset();
            service.clear();
            createFixture();
            recreated.add(createTask("reset-twin", "full-load", sourceArn));
            run.tableCompleted(ORDERS, 5);
        };

        start(task, "start-replication");
        runQueued();

        String twin = recreated.getFirst();
        ObjectNode described = task(twin);
        assertEquals("ready", described.path("Status").asString());
        assertFalse(described.has("ReplicationTaskStats"));
        assertTrue(tableStatistics(twin, null).isEmpty());
    }

    @Test
    void restartResumesALoadAndSettlesAStoppingTask() {
        String loading = createTask("interrupted", "full-load", sourceArn);
        String stopping = createTask("was-stopping", "full-load", sourceArn);
        // Each run is cut off by Floci going down: the reset makes it record nothing more, as a crash would.
        script = run -> {
            run.tableLoading(ORDERS);
            runner.cancelAll();
        };
        start(loading, "start-replication");
        runQueued();
        script = run -> {
            run.tableLoading(ORDERS);
            service.stopReplicationTask(arnRequest(stopping), REGION);
            runner.cancelAll();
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
        assertEquals("Table cancelled", tableStatistics(stopping, null).getFirst().path("TableState").asString());
        assertEquals(0, stats(stopping).path("TablesLoading").asInt());
        assertEquals(1, stats(stopping).path("TablesQueued").asInt());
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

    /** A feed that plays {@code steps} in order and closes when the run ends. */
    private ChangeFeed feedOf(DmsMigrationRun run, List<ChangeStep> steps, WorkerScript onStep) {
        Deque<ChangeStep> remaining = new ArrayDeque<>(steps);
        return new ChangeFeed() {
            @Override
            public ChangeStep applyNext() throws Exception {
                events.add("applyNext");
                onStep.fullLoad(run);
                return remaining.poll();
            }

            @Override
            public void close() {
                events.add("close");
            }
        };
    }

    @Test
    void aTaskOfFullLoadAndCdcOpensChangesBeforeTheLoadAndReplicatesUntilItsStopPosition() {
        String task = createTask("both", "full-load-and-cdc", sourceArn);
        changes = run -> feedOf(run, List.of(ChangeStep.APPLIED, ChangeStep.STOPPED_AT_COMMIT_TIME), feedRun -> {
            if (events.stream().filter("applyNext"::equals).count() == 1) {
                assertEquals("running", status(task));
                assertTrue(stats(task).has("FullLoadFinishDate"));
                feedRun.tableChanges(ORDERS, 2, 1, 1, "0/1000");
                assertEquals("0/1000", feedRun.changesCountedThrough(ORDERS));
                feedRun.checkpoint("0/16B3748");
            }
        });
        script = run -> {
            run.tableQueued(ORDERS);
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 5);
        };

        service.startReplicationTask(arnRequest(task).put("StartReplicationTaskType", "start-replication")
                .put("CdcStartPosition", "0/16B0000").put("CdcStopPosition", "commit_time:2026-12-22T10:00:00"),
                REGION);
        runQueued();

        assertEquals(List.of("open resumed=false position=0/16B0000 stop=commit_time:2026-12-22T10:00:00",
                "fullLoad", "applyNext", "applyNext", "close"), events);
        ObjectNode described = task(task);
        assertEquals("stopped", described.path("Status").asString());
        assertEquals("Stop Reason STOPPED_AT_COMMIT_TIME", described.path("StopReason").asString());
        assertEquals("0/16B3748", described.path("RecoveryCheckpoint").asString());
        ObjectNode orders = tableStatistics(task, null).getFirst();
        assertEquals("Table completed", orders.path("TableState").asString());
        assertEquals(5L, orders.path("FullLoadRows").asLong());
        assertTrue(orders.path(DmsTaskRunner.CHANGES_COUNTED_THROUGH).isMissingNode(), orders.toString());
        for (String counter : List.of("Inserts", "AppliedInserts")) {
            assertEquals(2L, orders.path(counter).asLong(), counter);
        }
        for (String counter : List.of("Updates", "AppliedUpdates", "Deletes", "AppliedDeletes")) {
            assertEquals(1L, orders.path(counter).asLong(), counter);
        }
        assertEquals(1, stats(task).path("TablesLoaded").asInt());
    }

    @Test
    void aTaskOfCdcSkipsTheLoadAndStopsWhenAskedTo() {
        String task = createTask("changes-only", "cdc", sourceArn);
        changes = run -> feedOf(run, List.of(ChangeStep.IDLE, ChangeStep.APPLIED, ChangeStep.IDLE), feedRun -> {
            if (events.stream().filter("applyNext"::equals).count() == 2) {
                feedRun.tableChanges(CUSTOMERS, 1, 0, 0, "0/1000");
            }
            if (events.stream().filter("applyNext"::equals).count() == 3) {
                service.stopReplicationTask(arnRequest(task), REGION);
            }
        });

        start(task, "start-replication");
        runQueued();

        assertEquals(List.of("open resumed=false position=null stop=null", "applyNext", "applyNext", "applyNext",
                "close"), events);
        assertEquals("stopped", status(task));
        assertEquals("Stop Reason NORMAL", task(task).path("StopReason").asString());
        ObjectNode customers = tableStatistics(task, null).getFirst();
        assertEquals("Table completed", customers.path("TableState").asString());
        assertEquals(1L, customers.path("AppliedInserts").asLong());
        assertFalse(stats(task).has("FullLoadFinishDate"));
    }

    @Test
    void aFailureOfTheChangesFailsTheTaskAndClosesTheFeed() {
        String task = createTask("changes-fail", "cdc", sourceArn);
        changes = run -> feedOf(run, List.of(ChangeStep.APPLIED), feedRun -> {
            throw new IllegalStateException("The replication slot is gone");
        });

        start(task, "start-replication");
        runQueued();

        assertEquals("failed", status(task));
        assertEquals("Stop Reason FATAL_ERROR", task(task).path("StopReason").asString());
        assertEquals("The replication slot is gone", task(task).path("LastFailureMessage").asString());
        assertEquals(List.of("open resumed=false position=null stop=null", "applyNext", "close"), events);
    }

    @Test
    void aFailureToOpenTheChangesFailsTheTaskBeforeItLoadsAnything() {
        String task = createTask("changes-unavailable", "full-load-and-cdc", sourceArn);
        changes = run -> {
            throw new IllegalStateException("The source cannot capture changes");
        };

        start(task, "start-replication");
        runQueued();

        assertEquals("failed", status(task));
        assertEquals("The source cannot capture changes", task(task).path("LastFailureMessage").asString());
        assertEquals(List.of("open resumed=false position=null stop=null"), events);
    }

    @Test
    void aReloadWhileReplicatingChangesLoadsTheTableAgainAndGoesOn() {
        String task = createTask("changes-reload", "cdc", sourceArn);
        changes = run -> feedOf(run, List.of(ChangeStep.IDLE, ChangeStep.IDLE, ChangeStep.STOPPED_AT_SERVER_TIME),
                feedRun -> {
                    long calls = events.stream().filter("applyNext"::equals).count();
                    if (calls == 1) {
                        feedRun.tableChanges(ORDERS, 1, 0, 0, "0/1000");
                    }
                    if (calls == 2) {
                        service.reloadTables(reloadRequest(task, ORDERS), REGION);
                    }
                });
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 9);
        };

        start(task, "start-replication");
        runQueued();

        assertEquals(List.of("open resumed=false position=null stop=null", "applyNext", "applyNext", "fullLoad",
                "applyNext", "close"), events);
        assertEquals("Stop Reason STOPPED_AT_SERVER_TIME", task(task).path("StopReason").asString());
        ObjectNode orders = tableStatistics(task, null).getFirst();
        assertEquals(9L, orders.path("FullLoadRows").asLong());
        assertTrue(orders.path("FullLoadReloaded").asBoolean());
    }

    @Test
    void restartResumesTheChangesOfARunningTaskFromItsCheckpoint() {
        String task = createTask("changes-restart", "full-load-and-cdc", sourceArn);
        changes = run -> feedOf(run, List.of(ChangeStep.IDLE), feedRun -> runner.cancelAll());
        script = run -> {
            run.tableQueued(ORDERS);
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 3);
        };
        start(task, "start-replication");
        runQueued();
        assertEquals("running", status(task));
        assertTrue(stats(task).has("FullLoadFinishDate"));
        events.clear();

        restart();
        changes = run -> feedOf(run, List.of(ChangeStep.STOPPED_AT_SERVER_TIME), feedRun -> { });
        service.resumeInterruptedTasks();
        assertEquals("starting", status(task));
        runQueued();

        assertEquals(List.of("open resumed=true position=null stop=null", "applyNext", "close"), events);
        assertEquals("stopped", status(task));
    }

    @Test
    void restartReloadsAnInterruptedFullLoadBeforeItReplicatesChanges() {
        String task = createTask("changes-restart-load", "full-load-and-cdc", sourceArn);
        changes = run -> feedOf(run, List.of(), feedRun -> { });
        script = run -> {
            run.tableLoading(ORDERS);
            runner.cancelAll();
        };
        start(task, "start-replication");
        runQueued();
        events.clear();

        restart();
        changes = run -> feedOf(run, List.of(ChangeStep.STOPPED_AT_COMMIT_TIME), feedRun -> { });
        script = run -> {
            run.tableLoading(ORDERS);
            run.tableCompleted(ORDERS, 1);
        };
        service.resumeInterruptedTasks();
        runQueued();

        assertEquals(List.of("open resumed=true position=null stop=null", "fullLoad", "applyNext", "close"),
                events);
        assertEquals("Stop Reason STOPPED_AT_COMMIT_TIME", task(task).path("StopReason").asString());
    }

    @Test
    void deletingATaskThatReplicatedChangesReleasesThemOnTheSource() {
        String task = createTask("changes-delete", "cdc", sourceArn);
        changes = run -> feedOf(run, List.of(ChangeStep.STOPPED_AT_SERVER_TIME), feedRun -> { });
        start(task, "start-replication");
        runQueued();
        events.clear();

        service.deleteReplicationTask(arnRequest(task), REGION);
        runQueued();

        assertEquals(List.of("release"), events);
    }

    @Test
    void deletingAFullLoadTaskReleasesNothing() {
        String task = createTask("load-delete", "full-load", sourceArn);
        changes = run -> feedOf(run, List.of(), feedRun -> { });
        start(task, "start-replication");
        runQueued();
        events.clear();

        service.deleteReplicationTask(arnRequest(task), REGION);
        runQueued();

        assertTrue(events.isEmpty());
    }

    /** A fresh runner and service over the same stores, as after a restart of Floci. */
    private void restart() {
        runner = new DmsTaskRunner(() -> List.of(worker), queued::add, Duration.ofMillis(1));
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
        return createTask(identifier, migrationType, source, mappings("%"));
    }

    private static String mappings(String tableName) {
        return "{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\","
                + "\"object-locator\":{\"schema-name\":\"app\",\"table-name\":\"" + tableName + "\"},"
                + "\"rule-action\":\"include\"}]}";
    }

    private static String mappingsRenaming(String tableName, String renamedTo) {
        return "{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\","
                + "\"object-locator\":{\"schema-name\":\"app\",\"table-name\":\"" + tableName + "\"},"
                + "\"rule-action\":\"include\"},{\"rule-type\":\"transformation\",\"rule-id\":\"2\","
                + "\"rule-name\":\"2\",\"rule-target\":\"table\",\"object-locator\":{\"schema-name\":\"app\","
                + "\"table-name\":\"" + tableName + "\"},\"rule-action\":\"rename\",\"value\":\"" + renamedTo
                + "\"}]}";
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

    private ObjectNode reloadRequest(String task, TableName... tables) {
        ObjectNode request = arnRequest(task);
        ArrayNode list = request.putArray("TablesToReload");
        for (TableName table : tables) {
            list.addObject().put("SchemaName", table.schema()).put("TableName", table.table());
        }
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
