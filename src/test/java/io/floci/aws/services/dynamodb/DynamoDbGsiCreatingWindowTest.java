package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbGsiCreatingWindowTest {

    private static final String REGION = "us-east-1";
    private static final long ALLOCATION_MS = 1_000;
    private static final long BACKFILL_MS = 2_000;
    private static final String IN_USE = "Attempt to change a resource which is still in use: ";
    private static final String LIMIT = "Subscriber limit exceeded: Only 1 online index can be created or "
            + "deleted simultaneously per table";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private ManualWindowTimer timer;
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        useWindows(ALLOCATION_MS, BACKFILL_MS, 0);
        create("Tbl");
    }

    private void useWindows(long allocationMs, long backfillMs, long updatingMs) {
        timer = new ManualWindowTimer();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(0, 0, updatingMs, allocationMs, backfillMs, timer));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
    }

    private Response handle(NativeDynamoDbJsonHandler target, String action, String request) {
        try {
            return target.handle(action, mapper.readTree(request), REGION);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode call(String action, String request) {
        return mapper.convertValue(handle(handler, action, request).getEntity(), JsonNode.class);
    }

    private AwsException refused(String action, String request) {
        return assertThrows(AwsException.class, () -> handle(handler, action, request));
    }

    private void assertRefused(AwsException e, String code, String message) {
        assertThat(e.getErrorCode(), is(code));
        assertThat(e.getMessage(), is(message));
    }

    private static String createRequest(String name) {
        return """
                {"TableName": "%s",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                 "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}
                """.formatted(name);
    }

    private void create(String name) {
        call("CreateTable", createRequest(name));
    }

    private static String addIndex(String index, String attribute) {
        return """
                {"TableName": "Tbl",
                 "AttributeDefinitions": [{"AttributeName": "%2$s", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Create": {"IndexName": "%1$s",
                   "KeySchema": [{"AttributeName": "%2$s", "KeyType": "HASH"}],
                   "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}}]}
                """.formatted(index, attribute);
    }

    private static String deleteIndex(String index) {
        return "{\"TableName\": \"Tbl\", \"GlobalSecondaryIndexUpdates\": [{\"Delete\": {\"IndexName\": \""
                + index + "\"}}]}";
    }

    private static String updateIndex(String index) {
        return "{\"TableName\": \"Tbl\", \"GlobalSecondaryIndexUpdates\": [{\"Update\": {\"IndexName\": \""
                + index + "\", \"ProvisionedThroughput\": {\"ReadCapacityUnits\": 5, \"WriteCapacityUnits\": 6}}}]}";
    }

    private JsonNode build() {
        return call("UpdateTable", addIndex("byG", "g")).path("TableDescription");
    }

    private JsonNode describe() {
        return call("DescribeTable", "{\"TableName\": \"Tbl\"}").path("Table");
    }

    private static Optional<JsonNode> findIndex(JsonNode table, String name) {
        for (JsonNode index : table.path("GlobalSecondaryIndexes")) {
            if (name.equals(index.path("IndexName").asText())) {
                return Optional.of(index);
            }
        }
        return Optional.empty();
    }

    private JsonNode index(JsonNode table, String name) {
        return findIndex(table, name).orElseThrow(() -> new AssertionError("no index " + name));
    }

    private boolean hasIndex(JsonNode table, String name) {
        return findIndex(table, name).isPresent();
    }

    private String tableStatus() {
        return describe().path("TableStatus").asText();
    }

    private void assertPhase(JsonNode table, String status, boolean backfilling, String warmStatus) {
        JsonNode index = index(table, "byG");
        assertThat(index.path("IndexStatus").asText(), is(status));
        assertThat(index.path("IndexSizeBytes").asLong(), is(0L));
        assertThat(index.path("ItemCount").asLong(), is(0L));
        if (!status.equals("CREATING")) {
            assertThat(index.has("Backfilling"), is(false));
        } else {
            assertThat(index.path("Backfilling").asBoolean(), is(backfilling));
        }
        if (warmStatus == null) {
            assertThat(index.has("WarmThroughput"), is(false));
        } else {
            assertThat(index.path("WarmThroughput").path("Status").asText(), is(warmStatus));
        }
    }

    private static String queryIndex() {
        return "{\"TableName\": \"Tbl\", \"IndexName\": \"byG\", \"KeyConditionExpression\": \"g = :g\", "
                + "\"ExpressionAttributeValues\": {\":g\": {\"S\": \"x\"}}}";
    }

    private static String scanIndex() {
        return "{\"TableName\": \"Tbl\", \"IndexName\": \"byG\"}";
    }

    private static String partiql(String index) {
        return "{\"Statement\": \"SELECT * FROM \\\"Tbl\\\".\\\"" + index + "\\\" WHERE g = 'x'\"}";
    }

    private void put(String pk, String g) {
        call("PutItem", "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"" + pk + "\"}, \"g\": " + g + "}}");
    }

    @Test
    void updateTable_answersAllocationThenBackfillThenActive() {
        JsonNode answer = build();

        assertThat(answer.path("TableStatus").asText(), is("UPDATING"));
        assertPhase(answer, "CREATING", false, null);
        assertPhase(describe(), "CREATING", false, null);
        assertThat(timer.delays(), is(List.of(ALLOCATION_MS)));

        timer.endWindow(0);
        assertThat(tableStatus(), is("ACTIVE"));
        assertPhase(describe(), "CREATING", true, "UPDATING");
        assertThat(timer.delays(), is(List.of(ALLOCATION_MS, BACKFILL_MS)));

        timer.endWindow(1);
        assertPhase(describe(), "ACTIVE", false, "ACTIVE");
        assertThat(service.pendingWindowCount(), is(0));
    }

    @Test
    void updateTable_zeroAllocation_startsBackfillingWithTheTableActive() {
        useWindows(0, BACKFILL_MS, 0);
        create("Tbl");

        JsonNode answer = build();

        assertThat(answer.path("TableStatus").asText(), is("ACTIVE"));
        assertPhase(answer, "CREATING", true, "UPDATING");
        assertThat(timer.delays(), is(List.of(BACKFILL_MS)));
        timer.endWindows();
        assertPhase(describe(), "ACTIVE", false, "ACTIVE");
    }

    @Test
    void updateTable_zeroBackfill_endsAllocationActive() {
        useWindows(ALLOCATION_MS, 0, 0);
        create("Tbl");

        build();
        timer.endWindow(0);

        assertThat(tableStatus(), is("ACTIVE"));
        assertPhase(describe(), "ACTIVE", false, "ACTIVE");
        assertThat(timer.delays(), is(List.of(ALLOCATION_MS)));
    }

    @Test
    void updateTable_zeroWindows_keepTodaysBehavior() {
        useWindows(0, 0, 0);
        create("Tbl");

        JsonNode answer = build();

        assertThat(answer.path("TableStatus").asText(), is("ACTIVE"));
        assertPhase(answer, "ACTIVE", false, "ACTIVE");
        assertThat(timer.delays().isEmpty(), is(true));
        put("a", "{\"S\": \"x\"}");
        assertThat(call("Query", queryIndex()).path("Count").asInt(), is(1));
    }

    @Test
    void internalUpdateTable_staysImmediate() {
        service.updateTable("Tbl", null, null,
                List.of(new GlobalSecondaryIndex("byG", List.of(new KeySchemaElement("g", "HASH")), null, "ALL",
                        List.of())),
                List.of(), List.of(new AttributeDefinition("g", "S")), REGION);

        assertPhase(describe(), "ACTIVE", false, "ACTIVE");
        assertThat(tableStatus(), is("ACTIVE"));
        assertThat(timer.delays().isEmpty(), is(true));
    }

    @Test
    void query_refusesTheIndexInEachPhase() {
        build();
        for (String action : List.of("Query", "Scan")) {
            String request = action.equals("Query") ? queryIndex() : scanIndex();
            assertRefused(refused(action, request), "ValidationException",
                    "The table does not have the specified index: byG");
        }
        assertRefused(refused("ExecuteStatement", partiql("byG")), "ValidationException",
                "The table does not have the specified index");

        timer.endWindow(0);
        String backfilling = "Cannot read from backfilling global secondary index: byG";
        assertRefused(refused("Query", queryIndex()), "ValidationException", backfilling);
        assertRefused(refused("Scan", scanIndex()), "ValidationException", backfilling);
        assertRefused(refused("ExecuteStatement", partiql("byG")), "ValidationException", backfilling);

        timer.endWindow(1);
        put("a", "{\"S\": \"x\"}");
        assertThat(call("Query", queryIndex()).path("Count").asInt(), is(1));
        assertThat(call("Scan", scanIndex()).path("Count").asInt(), is(1));
        assertThat(call("ExecuteStatement", partiql("byG")).path("Items").size(), is(1));
    }

    @Test
    void writes_skipTheKeyCheckOfAnIndexInAllocationOnly() {
        build();
        put("a", "{\"N\": \"1\"}");
        put("b", "{\"S\": \"\"}");

        timer.endWindow(0);
        AwsException wrongType = refused("PutItem",
                "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"c\"}, \"g\": {\"N\": \"1\"}}}");
        assertThat(wrongType.getErrorCode(), is("ValidationException"));
        AwsException empty = refused("PutItem",
                "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"d\"}, \"g\": {\"S\": \"\"}}}");
        assertThat(empty.getErrorCode(), is("ValidationException"));
        put("e", "{\"S\": \"x\"}");
    }

    @Test
    void writes_reportTheCapacityOfANewIndexOnlyOnceItBackfills() {
        build();
        String write = "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"%s\"}, \"g\": {\"S\": \"x\"}}, "
                + "\"ReturnConsumedCapacity\": \"INDEXES\"}";

        JsonNode allocation = call("PutItem", write.formatted("a")).path("ConsumedCapacity");
        timer.endWindow(0);
        JsonNode backfill = call("PutItem", write.formatted("b")).path("ConsumedCapacity");

        assertThat(allocation.path("CapacityUnits").asDouble(), is(1.0));
        assertThat(allocation.has("GlobalSecondaryIndexes"), is(false));
        assertThat(backfill.path("CapacityUnits").asDouble(), is(2.0));
        assertThat(backfill.path("GlobalSecondaryIndexes").path("byG").path("CapacityUnits").asDouble(), is(1.0));
    }

    @Test
    void itemsWrittenInAllocation_withAWrongKeyAreLeftOutOfTheIndexOnceActive() {
        build();
        put("a", "{\"N\": \"1\"}");
        put("b", "{\"S\": \"\"}");
        put("c", "{\"S\": \"x\"}");
        timer.endWindows();
        timer.endWindows();

        assertThat(call("Query", queryIndex()).path("Count").asInt(), is(1));
        assertThat(call("Scan", scanIndex()).path("Count").asInt(), is(1));
        assertThat(call("GetItem", "{\"TableName\": \"Tbl\", \"Key\": {\"pk\": {\"S\": \"a\"}}}")
                .path("Item").path("g").path("N").asText(), is("1"));
        assertThat(call("Scan", "{\"TableName\": \"Tbl\"}").path("Count").asInt(), is(3));
    }

    @Test
    void membership_leavesOutItemsWhoseKeyHasTheWrongTypeOrIsEmpty() {
        useWindows(0, 0, 0);
        create("Tbl");
        put("a", "{\"N\": \"1\"}");
        put("b", "{\"S\": \"\"}");
        put("c", "{\"S\": \"x\"}");
        build();

        assertThat(call("Query", queryIndex()).path("Count").asInt(), is(1));
        assertThat(call("Scan", scanIndex()).path("Count").asInt(), is(1));
        assertThat(call("ExecuteStatement", partiql("byG")).path("Items").size(), is(1));
        assertThat(call("Scan", "{\"TableName\": \"Tbl\"}").path("Count").asInt(), is(3));
    }

    @Test
    void updateTable_refusesAnIndexNamedLikeOneBeingCreatedBeforeTheCount() {
        build();
        String message = IN_USE + "Index is being created.  Table: Tbl Index: byG";

        assertRefused(refused("UpdateTable", addIndex("byG", "g")), "ResourceInUseException", message);
        timer.endWindow(0);
        assertRefused(refused("UpdateTable", addIndex("byG", "g")), "ResourceInUseException", message);
    }

    @Test
    void updateTable_refusesDeletingAnIndexInAllocationBeforeTheCount() {
        build();
        String message = IN_USE + "Index creation is in resource allocation phase. Retry deletion during "
                + "backfilling phase or when the index is active. Table: Tbl Index: byG";

        assertRefused(refused("UpdateTable", deleteIndex("byG")), "ResourceInUseException", message);
        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "AttributeDefinitions": [{"AttributeName": "h", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "byG"}}, {"Create": {"IndexName": "byH",
                   "KeySchema": [{"AttributeName": "h", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}}]}
                """), "ResourceInUseException", message);
    }

    @Test
    void updateTable_countsOnlineOperationsBeforeLookingUpTheNamedIndexes() {
        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "GlobalSecondaryIndexUpdates":
                 [{"Delete": {"IndexName": "nope1"}}, {"Delete": {"IndexName": "nope2"}}]}
                """), "LimitExceededException", LIMIT);
        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "AttributeDefinitions": [{"AttributeName": "h", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Create": {"IndexName": "byH",
                   "KeySchema": [{"AttributeName": "h", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}},
                  {"Delete": {"IndexName": "nope"}}]}
                """), "LimitExceededException", LIMIT);
        build();
        assertRefused(refused("UpdateTable", deleteIndex("nope")), "LimitExceededException", LIMIT);
        assertRefused(refused("UpdateTable", addIndex("byH", "h")), "LimitExceededException", LIMIT);
        timer.endWindow(0);
        assertRefused(refused("UpdateTable", addIndex("byH", "h")), "LimitExceededException", LIMIT);
    }

    @Test
    void updateTable_deletingABackfillingIndexIsAcceptedAndDropsItsWindow() {
        build();
        timer.endWindow(0);
        assertThat(service.pendingWindowCount(), is(1));

        JsonNode answer = call("UpdateTable", deleteIndex("byG")).path("TableDescription");

        assertThat(hasIndex(answer, "byG"), is(false));
        assertThat(service.pendingWindowCount(), is(0));
        timer.endWindow(1);
        assertThat(hasIndex(describe(), "byG"), is(false));
    }

    @Test
    void updateTable_refusesTwoUpdatesOfOneIndexBeforeLookingUpTheTable() {
        build();
        timer.endWindow(0);
        String twice = """
                {"TableName": "%s", "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "byG"}},
                  {"Delete": {"IndexName": "byG"}}]}
                """;
        String message = "One or more parameter values were invalid: Only one global secondary index update per "
                + "index is allowed simultaneously. Index: byG";

        assertRefused(refused("UpdateTable", twice.formatted("Tbl")), "ValidationException", message);
        assertRefused(refused("UpdateTable", twice.formatted("Missing")), "ValidationException", message);
        assertPhase(describe(), "CREATING", true, "UPDATING");
    }

    @Test
    void updateTable_anIndexCreatedAgainIsNotAdvancedByTheWindowOfTheDeletedOne() {
        build();
        timer.endWindow(0);
        call("UpdateTable", deleteIndex("byG"));
        build();

        timer.endWindow(1);

        assertThat(tableStatus(), is("UPDATING"));
        assertPhase(describe(), "CREATING", false, null);
        timer.endWindow(2);
        assertPhase(describe(), "CREATING", true, "UPDATING");
    }

    @Test
    void updateTable_updatingAnIndexInAllocationIsRefusedAndAcceptedWhileBackfilling() {
        build();
        assertRefused(refused("UpdateTable", updateIndex("byG")), "ResourceInUseException",
                IN_USE + "Index is being created but is not backfilling yet.  Table: Tbl Index: byG");

        timer.endWindow(0);
        call("UpdateTable", updateIndex("byG"));
    }

    @Test
    void updateTable_refusesTableChangesWhileAnIndexIsInAllocation() {
        build();
        String suffix = " Table: Tbl Indexes: [byG]";

        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "ProvisionedThroughput": {"ReadCapacityUnits": 6, "WriteCapacityUnits": 6}}
                """), "ResourceInUseException", IN_USE + "Can't change table IOPS when an index is being created."
                + suffix);
        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "ProvisionedThroughput": {"ReadCapacityUnits": 6, "WriteCapacityUnits": 6},
                 "GlobalSecondaryIndexUpdates": [{"Update": {"IndexName": "nope",
                   "ProvisionedThroughput": {"ReadCapacityUnits": 6, "WriteCapacityUnits": 6}}}]}
                """), "ResourceInUseException", IN_USE + "Can't change table IOPS when an index is being created."
                + suffix);
        assertRefused(refused("UpdateTable", "{\"TableName\": \"Tbl\", \"BillingMode\": \"PAY_PER_REQUEST\"}"),
                "ResourceInUseException", IN_USE + "Can't change table IOPS when an index is being created." + suffix);
        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "OnDemandThroughput": {"MaxReadRequestUnits": 10}}
                """), "ResourceInUseException", IN_USE + "OnDemandThroughput cannot be updated while index creation "
                + "is in progress for indexes: [byG]");
        assertRefused(refused("UpdateTable", """
                {"TableName": "Tbl", "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}}
                """), "ResourceInUseException", IN_USE + "Can't change stream status when an index is being created."
                + suffix);
        assertRefused(refused("UpdateTable", "{\"TableName\": \"Tbl\", \"TableClass\": \"STANDARD_INFREQUENT_ACCESS\"}"),
                "ResourceInUseException", IN_USE + "Can't update table class when an index is being created." + suffix);
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"DeletionProtectionEnabled\": true}");
    }

    @Test
    void updateTable_acceptsTableChangesWhileAnIndexIsBackfilling() {
        build();
        timer.endWindow(0);

        call("UpdateTable", """
                {"TableName": "Tbl", "ProvisionedThroughput": {"ReadCapacityUnits": 6, "WriteCapacityUnits": 6}}
                """);
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"TableClass\": \"STANDARD_INFREQUENT_ACCESS\"}");
        call("UpdateTable", """
                {"TableName": "Tbl", "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}}
                """);
    }

    @Test
    void deleteTable_isRefusedInBothPhases() {
        build();
        String message = IN_USE + "Cannot delete table while indexes are being created, updated, or deleted.";

        assertRefused(refused("DeleteTable", "{\"TableName\": \"Tbl\"}"), "ResourceInUseException", message);
        timer.endWindow(0);
        assertRefused(refused("DeleteTable", "{\"TableName\": \"Tbl\"}"), "ResourceInUseException", message);
        timer.endWindow(1);
        call("DeleteTable", "{\"TableName\": \"Tbl\"}");
    }

    @Test
    void endOfAllocation_keepsTheTableUpdatingWhileATableWindowIsPending() {
        useWindows(ALLOCATION_MS, BACKFILL_MS, 5_000);
        create("Tbl");
        call("UpdateTable", """
                {"TableName": "Tbl", "TableClass": "STANDARD_INFREQUENT_ACCESS"}
                """);
        build();
        assertThat(timer.delays(), is(List.of(5_000L, ALLOCATION_MS)));

        timer.endWindow(1);
        assertThat(tableStatus(), is("UPDATING"));
        timer.endWindow(0);
        assertThat(tableStatus(), is("ACTIVE"));
    }

    @Test
    void endOfTableWindow_keepsTheTableUpdatingWhileAnIndexIsInAllocation() {
        useWindows(ALLOCATION_MS, BACKFILL_MS, 5_000);
        create("Tbl");
        call("UpdateTable", """
                {"TableName": "Tbl", "TableClass": "STANDARD_INFREQUENT_ACCESS"}
                """);
        build();

        timer.endWindow(0);
        assertThat(tableStatus(), is("UPDATING"));
        timer.endWindow(1);
        assertThat(tableStatus(), is("ACTIVE"));
    }

    @Test
    void restart_makesAnIndexLeftCreatingActive() {
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        AccountAwareStorageBackend<TableDefinition> tables =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        DynamoDbService before = new DynamoDbService(tables, new InMemoryStorage<>(), resolver, null, null,
                new DynamoDbService.TableStateWindows(0, 0, 0, ALLOCATION_MS, BACKFILL_MS, new ManualWindowTimer()));
        NativeDynamoDbJsonHandler beforeHandler = new NativeDynamoDbJsonHandler(before, null, null, mapper);
        handle(beforeHandler, "CreateTable", createRequest("Tbl"));
        handle(beforeHandler, "UpdateTable", addIndex("byG", "g"));
        assertThat(before.describeTable("Tbl", REGION).getTableStatus(), is("UPDATING"));

        DynamoDbService restarted = new DynamoDbService(tables, new InMemoryStorage<>(), resolver, null, null,
                DynamoDbService.TableStateWindows.NONE);

        TableDefinition table = restarted.describeTable("Tbl", REGION);
        assertThat(table.getTableStatus(), is("ACTIVE"));
        assertThat(table.findGsi("byG").orElseThrow().creating(), is(false));
    }

    @Test
    void reset_suspendedWindowsEndAtOnce() {
        build();
        service.suspendTableStateWindows();
        assertThat(service.pendingWindowCount(), is(0));

        service.finishSuspendedTableStateWindows();

        assertThat(tableStatus(), is("ACTIVE"));
        assertPhase(describe(), "CREATING", true, "UPDATING");
        assertThat(service.pendingWindowCount(), is(1));
    }

    @Test
    void reset_aWindowEndingDuringTheResetWaitsForTheResetToFinish() {
        service.suspendTableStateWindows();
        build();

        timer.endWindow(0);

        assertThat(tableStatus(), is("UPDATING"));
        assertPhase(describe(), "CREATING", false, null);
        service.finishSuspendedTableStateWindows();
        assertThat(tableStatus(), is("ACTIVE"));
        assertPhase(describe(), "CREATING", true, "UPDATING");
    }

    @Test
    void reset_aTableCreatedAgainKeepsItsOwnIndexWindows() {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        timer = new ManualWindowTimer();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        service = new DynamoDbService(tables, new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"),
                streams, null, new DynamoDbService.TableStateWindows(0, 0, 0, ALLOCATION_MS, BACKFILL_MS, timer));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        create("Tbl");
        build();
        service.suspendTableStateWindows();
        tables.clear();
        service.clearProcessState();
        create("Tbl");
        build();

        service.finishSuspendedTableStateWindows();
        timer.endWindow(0);

        assertThat(tableStatus(), is("UPDATING"));
        assertPhase(describe(), "CREATING", false, null);
        assertThat(service.pendingWindowCount(), is(1));
    }

    @Test
    void updateTable_failingAfterItStoredTheIndex_stillStartsItsWindow() {
        AtomicInteger putsBeforeFailure = new AtomicInteger(-1);
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, TableDefinition table) {
                if (putsBeforeFailure.getAndDecrement() == 0) {
                    throw new IllegalStateException("write failed");
                }
                super.put(key, table);
            }
        };
        timer = new ManualWindowTimer();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        service = new DynamoDbService(tables, new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"),
                streams, null, new DynamoDbService.TableStateWindows(0, 0, 0, ALLOCATION_MS, BACKFILL_MS, timer));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        create("Tbl");
        putsBeforeFailure.set(1);

        assertThrows(IllegalStateException.class, () -> handle(handler, "UpdateTable", addIndex("byG", "g")));

        assertThat(timer.delays(), is(List.of(ALLOCATION_MS)));
        timer.endWindows();
        timer.endWindows();
        assertThat(tableStatus(), is("ACTIVE"));
        assertPhase(describe(), "ACTIVE", false, "ACTIVE");
    }
}
