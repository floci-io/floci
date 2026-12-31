package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.DynamoDbServiceConfig.NativeEngine;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.services.dynamodb.DynamoDbResourcePolicyFixture.policyOn;
import static io.floci.aws.services.dynamodb.DynamoDbResourcePolicyFixture.request;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.oneOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DynamoDbTableStateWindowTest {

    private static final String REGION = "us-east-1";
    private static final long WINDOW_MS = 60_000;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private ManualWindowTimer timer;
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;
    private NativeDynamoDbStreamsJsonHandler streamsHandler;

    @BeforeEach
    void setUp() {
        useWindows(0, 0, 0);
    }

    private void useWindows(long creatingMs, long deletingMs, long updatingMs) {
        timer = new ManualWindowTimer();
        useWindows(creatingMs, deletingMs, updatingMs, timer);
    }

    private void useWindows(long creatingMs, long deletingMs, long updatingMs,
                            DynamoDbService.WindowTimer windowTimer) {
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(creatingMs, deletingMs, updatingMs, windowTimer));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        streamsHandler = new NativeDynamoDbStreamsJsonHandler(streams, service,
                new RegionResolver(REGION, "000000000000"), mapper);
    }

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    private Response handle(String action, String request) {
        try {
            return handler.handle(action, json(request), REGION);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode call(String action, String request) {
        return mapper.convertValue(handle(action, request).getEntity(), JsonNode.class);
    }

    private AwsException refused(String action, String request) {
        return assertThrows(AwsException.class, () -> handle(action, request));
    }

    private JsonNode describeStream(String streamArn) {
        try {
            return mapper.convertValue(streamsHandler.handle("DescribeStream",
                    json("{\"StreamArn\": \"" + streamArn + "\"}"), REGION).getEntity(), JsonNode.class)
                    .path("StreamDescription");
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String createRequest(String name, String extra) {
        return """
                {"TableName": "%s",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}%s],
                 "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}%s}
                """.formatted(name, extra.contains("byG") ? ", {\"AttributeName\": \"g\", \"AttributeType\": \"S\"}" : "", extra);
    }

    private static final String GSI = """
            , "GlobalSecondaryIndexes": [{"IndexName": "byG",
                "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                "Projection": {"ProjectionType": "ALL"},
                "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}]
            """;

    private static final String VECTOR_TABLE = """
            {"TableName": "Vec", "BillingMode": "PAY_PER_REQUEST",
             "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
             "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
             "VectorIndexes": [{"IndexName": "vix", "VectorAttribute": {"AttributeName": "embedding"},
               "Dimensions": 3, "DistanceFunction": "COSINE", "Projection": {"ProjectionType": "KEYS_ONLY"}}]}
            """;

    private static String search(String indexName) {
        return "{\"TableName\": \"Vec\", \"IndexName\": \"" + indexName
                + "\", \"SearchVector\": [{\"N\": \"1\"}, {\"N\": \"0\"}, {\"N\": \"0\"}], \"TopK\": 1}";
    }

    private static String named(String name) {
        return "{\"TableName\": \"" + name + "\"}";
    }

    private String statusOf(String name) {
        return service.describeTable(name, REGION).getTableStatus();
    }

    private void awaitStatus(String name, String status) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(25))
                .until(() -> status.equals(statusOf(name)));
    }

    private void putItem(String table) {
        call("PutItem", "{\"TableName\": \"" + table + "\", \"Item\": {\"pk\": {\"S\": \"a\"}}}");
    }

    @Test
    void createTable_creatingWindow_answersCreatingThenActive() {
        useWindows(WINDOW_MS, 0, 0);

        JsonNode answer = call("CreateTable", createRequest("Tbl", ""));

        assertThat(answer.path("TableDescription").path("TableStatus").asText(), is("CREATING"));
        assertThat(call("DescribeTable", named("Tbl")).path("Table").path("TableStatus").asText(), is("CREATING"));
        assertThat(timer.delays(), is(List.of(WINDOW_MS)));
        timer.endWindows();
        assertThat(statusOf("Tbl"), is("ACTIVE"));
        putItem("Tbl");
    }

    @Test
    void createTable_creatingWindow_reportsGsiCreatingWithoutBackfilling() {
        useWindows(WINDOW_MS, 0, 0);

        JsonNode created = call("CreateTable", createRequest("Tbl", GSI)).path("TableDescription");
        JsonNode described = call("DescribeTable", named("Tbl")).path("Table");

        for (JsonNode table : List.of(created, described)) {
            JsonNode index = table.path("GlobalSecondaryIndexes").get(0);
            assertThat(index.path("IndexStatus").asText(), is("CREATING"));
            assertThat(index.has("Backfilling"), is(false));
        }
    }

    @Test
    void createTable_creatingWindow_reportsVectorIndexCreatingUntilTheTableIsActive() {
        useWindows(WINDOW_MS, 0, 0);

        JsonNode created = call("CreateTable", VECTOR_TABLE).path("TableDescription");
        JsonNode index = created.path("VectorIndexes").get(0);
        assertThat(index.path("IndexStatus").asText(), is("CREATING"));
        assertThat(index.has("Backfilling"), is(false));

        timer.endWindows();
        assertThat(statusOf("Vec"), is("ACTIVE"));
        JsonNode active = call("DescribeTable", named("Vec")).path("Table").path("VectorIndexes").get(0);
        assertThat(active.path("IndexStatus").asText(), is("ACTIVE"));
        assertThat(active.has("Backfilling"), is(false));
    }

    @Test
    void createTable_creatingWindow_refusesItemCallsAndTableChanges() {
        useWindows(WINDOW_MS, 0, 0);
        call("CreateTable", createRequest("Tbl", ""));

        assertThat(refused("PutItem", "{\"TableName\": \"Tbl\", \"Item\": {\"pk\": {\"S\": \"a\"}}}").getMessage(),
                is("Requested resource not found"));
        assertThat(refused("DeleteTable", named("Tbl")).getMessage(),
                is("Attempt to change a resource which is still in use: Table is being created: Tbl"));
        assertThat(refused("CreateTable", createRequest("Tbl", "")).getMessage(), is("Table already exists: Tbl"));
        assertThat(refused("DescribeTimeToLive", named("Tbl")).getMessage(),
                is("Cannot describe time to live while table is in CREATING state: "
                        + "Current table state is CREATING"));
    }

    @Test
    void createTable_creatingWindow_describeStreamAnswersEnablingWithNoShards() {
        useWindows(WINDOW_MS, 0, 0);
        String streamArn = call("CreateTable", createRequest("Tbl", """
                , "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}
                """)).path("TableDescription").path("LatestStreamArn").asText();

        JsonNode creating = describeStream(streamArn);

        assertThat(creating.path("StreamStatus").asText(), is("ENABLING"));
        assertThat(creating.path("Shards").size(), is(0));
    }

    @Test
    void createTable_creatingWindow_describeStreamShowsShardsOnceActive() {
        useWindows(WINDOW_MS, 0, 0);
        String streamArn = call("CreateTable", createRequest("Tbl", """
                , "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}
                """)).path("TableDescription").path("LatestStreamArn").asText();
        timer.endWindows();

        JsonNode active = describeStream(streamArn);

        assertThat(active.path("StreamStatus").asText(), is("ENABLED"));
        assertThat(active.path("Shards").size(), is(1));
    }

    @Test
    void deleteTable_deletingWindow_keepsTableDeletingThenRemovesIt() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        putItem("Tbl");

        JsonNode answer = call("DeleteTable", named("Tbl")).path("TableDescription");

        assertThat(answer.path("TableStatus").asText(), is("DELETING"));
        assertThat(timer.delays(), is(List.of(WINDOW_MS)));
        timer.endWindows();
        assertThat(service.findTable("Tbl", REGION).isPresent(), is(false));
        assertThat(refused("DescribeTable", named("Tbl")).getErrorCode(), is("ResourceNotFoundException"));
        call("CreateTable", createRequest("Tbl", ""));
        assertThat(call("Scan", named("Tbl")).path("Count").asInt(), is(0));
    }

    @Test
    void deleteTable_deletingWindow_describeTableAnswersTheDeletedShape() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", GSI));
        JsonNode deleted = call("DeleteTable", named("Tbl")).path("TableDescription");

        JsonNode described = call("DescribeTable", named("Tbl")).path("Table");

        assertThat(described, is(deleted));
        assertThat(described.path("TableStatus").asText(), is("DELETING"));
        assertThat(described.has("KeySchema"), is(false));
        assertThat(described.has("GlobalSecondaryIndexes"), is(false));
    }

    @Test
    void deleteTable_deletingWindow_refusesRepeatedAndConflictingCalls() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        call("DeleteTable", named("Tbl"));

        assertThat(refused("DeleteTable", named("Tbl")).getMessage(),
                is("Attempt to change a resource which is still in use: Table is being deleted: Tbl"));
        assertThat(refused("UpdateTable", "{\"TableName\": \"Tbl\", \"DeletionProtectionEnabled\": true}")
                .getMessage(),
                is("Attempt to change a resource which is still in use: Table is being deleted: Tbl"));
        assertThat(refused("CreateTable", createRequest("Tbl", "")).getMessage(), is("Table already exists: Tbl"));
        assertThat(refused("UpdateTimeToLive", "{\"TableName\": \"Tbl\", \"TimeToLiveSpecification\": "
                + "{\"AttributeName\": \"ttl\", \"Enabled\": true}}").getMessage(),
                is("Attempt to change a resource which is still in use: Table Tbl is being deleted"));
        assertThat(refused("DescribeTimeToLive", named("Tbl")).getMessage(),
                is("Cannot describe time to live while table is in DELETING state: "
                        + "Current table state is DELETING"));
        assertThat(refused("CreateBackup", "{\"TableName\": \"Tbl\", \"BackupName\": \"backup\"}").getMessage(),
                is("Table not found: Tbl"));
        assertThat(refused("DescribeContinuousBackups", named("Tbl")).getMessage(), is("Table not found: Tbl"));
    }

    @Test
    void deleteTable_deletingWindow_refusesEveryItemCallWithTheBareMessage() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        call("DeleteTable", named("Tbl"));
        String key = "{\"pk\": {\"S\": \"a\"}}";

        List<String[]> calls = List.of(
                new String[] {"GetItem", "{\"TableName\": \"Tbl\", \"Key\": " + key + "}"},
                new String[] {"PutItem", "{\"TableName\": \"Tbl\", \"Item\": " + key + "}"},
                new String[] {"UpdateItem", "{\"TableName\": \"Tbl\", \"Key\": " + key
                        + ", \"UpdateExpression\": \"SET x = :v\", "
                        + "\"ExpressionAttributeValues\": {\":v\": {\"S\": \"1\"}}}"},
                new String[] {"DeleteItem", "{\"TableName\": \"Tbl\", \"Key\": " + key + "}"},
                new String[] {"Query", "{\"TableName\": \"Tbl\", \"KeyConditionExpression\": \"pk = :p\", "
                        + "\"ExpressionAttributeValues\": {\":p\": {\"S\": \"a\"}}}"},
                new String[] {"Scan", named("Tbl")},
                new String[] {"BatchGetItem", "{\"RequestItems\": {\"Tbl\": {\"Keys\": [" + key + "]}}}"},
                new String[] {"BatchWriteItem", "{\"RequestItems\": {\"Tbl\": [{\"PutRequest\": {\"Item\": "
                        + key + "}}]}}"},
                new String[] {"TransactGetItems", "{\"TransactItems\": [{\"Get\": {\"TableName\": \"Tbl\", "
                        + "\"Key\": " + key + "}}]}"},
                new String[] {"TransactWriteItems", "{\"TransactItems\": [{\"Put\": {\"TableName\": \"Tbl\", "
                        + "\"Item\": " + key + "}}]}"},
                new String[] {"ExecuteStatement", "{\"Statement\": \"SELECT * FROM \\\"Tbl\\\"\"}"});
        for (String[] item : calls) {
            AwsException error = assertThrows(AwsException.class, () -> handle(item[0], item[1]), item[0]);
            assertThat(item[0], error.getMessage(), is("Requested resource not found"));
        }
    }

    @Test
    void deleteTable_deletingWindow_batchExecuteStatementReportsNotFoundPerStatement() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        call("DeleteTable", named("Tbl"));

        JsonNode error = call("BatchExecuteStatement", "{\"Statements\": [{\"Statement\": "
                + "\"SELECT * FROM \\\"Tbl\\\" WHERE pk = 'a'\"}]}").path("Responses").get(0).path("Error");

        assertThat(error.path("Code").asText(), is("ResourceNotFound"));
        assertThat(error.path("Message").asText(), is("Requested resource not found"));
    }

    @Test
    void deleteTable_deletingWindow_executeTransactionCancelsWithResourceNotFound() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        call("DeleteTable", named("Tbl"));

        Response response = handle("ExecuteTransaction", "{\"TransactStatements\": [{\"Statement\": "
                + "\"SELECT * FROM \\\"Tbl\\\" WHERE pk = 'a'\"}]}");
        JsonNode reason = mapper.convertValue(response.getEntity(), JsonNode.class)
                .path("CancellationReasons").get(0);

        assertThat(response.getStatus(), is(400));
        assertThat(reason.path("Code").asText(), is("ResourceNotFound"));
        assertThat(reason.path("Message").asText(), is("Requested resource not found"));
    }

    @Test
    void deleteTable_deletingWindow_keepsListTablesListingTheTable() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        call("DeleteTable", named("Tbl"));

        assertThat(call("ListTables", "{}").path("TableNames").get(0).asText(), is("Tbl"));
    }

    @Test
    void deleteTable_deletingWindow_stillRefusesAProtectedTable() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ", \"DeletionProtectionEnabled\": true"));

        assertThat(refused("DeleteTable", named("Tbl")).getErrorCode(), is("ValidationException"));
        assertThat(statusOf("Tbl"), is("ACTIVE"));
    }

    @Test
    void updateTable_updatingWindow_throughputChangeAnswersUpdatingThenActive() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));

        JsonNode answer = call("UpdateTable", "{\"TableName\": \"Tbl\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 6, \"WriteCapacityUnits\": 6}}").path("TableDescription");

        assertThat(answer.path("TableStatus").asText(), is("UPDATING"));
        assertThat(timer.delays(), is(List.of(WINDOW_MS)));
        timer.endWindows();
        assertThat(statusOf("Tbl"), is("ACTIVE"));
    }

    @Test
    void updateTable_updatingWindow_billingStreamAndClassChangesAnswerUpdating() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Stream", ""));
        call("CreateTable", createRequest("Class", ""));

        assertThat(call("UpdateTable", "{\"TableName\": \"Stream\", \"StreamSpecification\": "
                + "{\"StreamEnabled\": true, \"StreamViewType\": \"KEYS_ONLY\"}}")
                .path("TableDescription").path("TableStatus").asText(), is("UPDATING"));
        assertThat(call("UpdateTable", "{\"TableName\": \"Class\", \"TableClass\": "
                + "\"STANDARD_INFREQUENT_ACCESS\"}").path("TableDescription").path("TableStatus").asText(),
                is("UPDATING"));
    }

    @Test
    void updateTable_updatingWindow_disassociationWaitsForTheProtectionChange() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"ReplicaUpdates\": "
                + "[{\"Create\": {\"RegionName\": \"eu-west-1\"}}]}");
        String disassociation = "{\"TableName\": \"Tbl\", \"ReplicaUpdates\": [{\"Disassociate\": "
                + "{\"RegionName\": \"" + REGION + "\", \"DisassociationMode\": \"WAIT_FOR_REPLICATION\"}}]}";

        assertThat(call("UpdateTable", "{\"TableName\": \"Tbl\", \"DisassociationProtectionEnabled\": false}")
                .path("TableDescription").path("TableStatus").asText(), is("UPDATING"));
        AwsException refused = refused("UpdateTable", disassociation);
        assertThat(refused.getErrorCode(), is("ResourceInUseException"));
        assertThat(refused.getMessage(), is("Attempt to change a resource which is still in use: "
                + "Table: Tbl is in the process of being updated."));
        timer.endWindows();
        assertThat(call("UpdateTable", disassociation)
                .path("TableDescription").path("TableStatus").asText(), is("UPDATING"));
        timer.endWindows();
        assertThat(statusOf("Tbl"), is("ACTIVE"));
    }

    @Test
    void updateTable_updatingWindow_protectionOnlyAndSameClassStayActive() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));

        assertThat(call("UpdateTable", "{\"TableName\": \"Tbl\", \"DeletionProtectionEnabled\": true}")
                .path("TableDescription").path("TableStatus").asText(), is("ACTIVE"));
        assertThat(call("UpdateTable", "{\"TableName\": \"Tbl\", \"TableClass\": \"STANDARD\"}")
                .path("TableDescription").path("TableStatus").asText(), is("ACTIVE"));
    }

    @Test
    void updateTable_updatingWindow_refusesOnlyDeleteTable() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 6, \"WriteCapacityUnits\": 6}}");

        assertThat(refused("DeleteTable", named("Tbl")).getMessage(),
                is("Attempt to change a resource which is still in use: Table: Tbl is in the process of being "
                        + "updated."));
        putItem("Tbl");
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"DeletionProtectionEnabled\": false}");
        call("UpdateTimeToLive", "{\"TableName\": \"Tbl\", \"TimeToLiveSpecification\": "
                + "{\"AttributeName\": \"ttl\", \"Enabled\": true}}");
        assertThat(call("DescribeTimeToLive", named("Tbl")).path("TimeToLiveDescription")
                .path("TimeToLiveStatus").asText(), is("ENABLED"));
    }

    @Test
    void updateTable_newerWindow_replacesTheHeldToken() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"StreamSpecification\": "
                + "{\"StreamEnabled\": true, \"StreamViewType\": \"NEW_IMAGE\"}}");
        Object first = service.pendingWindowToken("Tbl", REGION);
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"TableClass\": \"STANDARD_INFREQUENT_ACCESS\"}");
        Object second = service.pendingWindowToken("Tbl", REGION);

        assertNotNull(first);
        assertNotNull(second);
        assertNotSame(first, second);
        assertThat(service.pendingWindowCount(), is(1));
        assertThat(statusOf("Tbl"), is("UPDATING"));
        timer.endWindow(0);
        assertThat(statusOf("Tbl"), is("UPDATING"));
        timer.endWindows();
        assertThat(statusOf("Tbl"), is("ACTIVE"));
    }

    private static String throughputUpdate(long read, long write) {
        return "{\"TableName\": \"Tbl\", \"ProvisionedThroughput\": {\"ReadCapacityUnits\": " + read
                + ", \"WriteCapacityUnits\": " + write + "}}";
    }

    private JsonNode described() {
        return call("DescribeTable", named("Tbl")).path("Table");
    }

    private void assertShows(JsonNode table, long read, long write, long warmRead, long warmWrite) {
        assertThat(table.path("ProvisionedThroughput").path("ReadCapacityUnits").asLong(), is(read));
        assertThat(table.path("ProvisionedThroughput").path("WriteCapacityUnits").asLong(), is(write));
        assertThat(table.path("WarmThroughput").path("ReadUnitsPerSecond").asLong(), is(warmRead));
        assertThat(table.path("WarmThroughput").path("WriteUnitsPerSecond").asLong(), is(warmWrite));
    }

    private void assertIopsRefused(String request, String message) {
        AwsException e = refused("UpdateTable", request);
        assertThat(e.getErrorCode(), is("ResourceInUseException"));
        assertThat(e.getMessage(), is("Attempt to change a resource which is still in use: " + message
                + " Table: Tbl"));
    }

    @Test
    void updateTable_updatingWindow_showsTheOldCapacityUntilTheWindowEnds() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));

        assertShows(call("UpdateTable", throughputUpdate(6, 7)).path("TableDescription"), 5, 5, 5, 5);
        assertShows(described(), 5, 5, 5, 5);
        timer.endWindows();
        assertShows(described(), 6, 7, 6, 7);
    }

    @Test
    void updateTable_updatingWindow_keepsTheWarmThroughputOnADecrease() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));

        call("UpdateTable", throughputUpdate(1, 1));
        timer.endWindows();

        assertShows(described(), 1, 1, 5, 5);
    }

    @Test
    void updateTable_iopsUpdating_refusesThroughputBillingStreamAndClassChanges() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", GSI));
        call("UpdateTable", throughputUpdate(6, 7));

        assertIopsRefused(throughputUpdate(5, 5), "Table IOPS are currently being updated.");
        assertIopsRefused("{\"TableName\": \"Tbl\", \"BillingMode\": \"PAY_PER_REQUEST\"}",
                "Table IOPS are currently being updated.");
        String streamMessage = "Can't enable or disable stream while table IOPS are being updated.";
        assertIopsRefused("{\"TableName\": \"Tbl\", \"StreamSpecification\": {\"StreamEnabled\": false}}",
                streamMessage);
        assertIopsRefused("{\"TableName\": \"Tbl\", \"StreamSpecification\": "
                + "{\"StreamEnabled\": true, \"StreamViewType\": \"NEW_IMAGE\"}}", streamMessage);
        assertIopsRefused("{\"TableName\": \"Tbl\", \"TableClass\": \"STANDARD\"}",
                "Can't update table class while table IOPS are being updated.");
        String indexMessage = "Can't create or delete indexes while table IOPS are being updated.";
        assertIopsRefused("{\"TableName\": \"Tbl\", \"GlobalSecondaryIndexUpdates\": "
                + "[{\"Delete\": {\"IndexName\": \"byG\"}}]}", indexMessage);
        assertIopsRefused("""
                {"TableName": "Tbl",
                 "AttributeDefinitions": [{"AttributeName": "h", "AttributeType": "S"}],
                 "GlobalSecondaryIndexUpdates": [{"Create": {"IndexName": "byH",
                   "KeySchema": [{"AttributeName": "h", "KeyType": "HASH"}],
                   "Projection": {"ProjectionType": "ALL"},
                   "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}}}]}
                """, indexMessage);

        call("UpdateTable", "{\"TableName\": \"Tbl\", \"GlobalSecondaryIndexUpdates\": [{\"Update\": "
                + "{\"IndexName\": \"byG\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 6, \"WriteCapacityUnits\": 6}}}]}");
        call("UpdateTable", "{\"TableName\": \"Tbl\", \"DeletionProtectionEnabled\": true}");

        timer.endWindows();
        call("UpdateTable", throughputUpdate(8, 8));
    }

    @Test
    void updateTable_billingSwitchToOnDemand_waitsForTheWarmThroughputRaise() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));

        JsonNode answer = call("UpdateTable", "{\"TableName\": \"Tbl\", \"BillingMode\": \"PAY_PER_REQUEST\"}")
                .path("TableDescription");
        assertThat(answer.path("BillingModeSummary").path("BillingMode").asText(), is("PAY_PER_REQUEST"));
        assertShows(described(), 0, 0, 5, 5);
        assertIopsRefused("{\"TableName\": \"Tbl\", \"StreamSpecification\": {\"StreamEnabled\": false}}",
                "Can't enable or disable stream while table IOPS are being updated.");

        timer.endWindows();
        assertShows(described(), 0, 0, 12000, 4000);
    }

    @Test
    void updateTable_billingSwitchToProvisioned_showsTheNewCapacityAtOnce() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", """
                {"TableName": "Tbl", "BillingMode": "PAY_PER_REQUEST",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}]}
                """);

        assertShows(call("UpdateTable", "{\"TableName\": \"Tbl\", \"BillingMode\": \"PROVISIONED\", "
                + "\"ProvisionedThroughput\": {\"ReadCapacityUnits\": 3, \"WriteCapacityUnits\": 4}}")
                .path("TableDescription"), 3, 4, 12000, 4000);
        assertIopsRefused(throughputUpdate(5, 5), "Table IOPS are currently being updated.");

        timer.endWindows();
        assertShows(described(), 3, 4, 12000, 4000);
        call("UpdateTable", throughputUpdate(5, 5));
    }

    @Test
    void restart_appliesThePendingThroughputOfAStoredTable() {
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        AccountAwareStorageBackend<TableDefinition> tables =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        DynamoDbService before = new DynamoDbService(tables, new InMemoryStorage<>(), resolver, null, null,
                new DynamoDbService.TableStateWindows(0, 0, WINDOW_MS, new ManualWindowTimer()));
        before.createTable("Tbl", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        TableDefinition stored = before.describeTable("Tbl", REGION);
        stored.getProvisionedThroughput().setPendingReadCapacityUnits(6L);
        stored.getProvisionedThroughput().setPendingWriteCapacityUnits(7L);
        stored.setIopsUpdating(true);
        stored.setTableStatus("UPDATING");
        tables.put(REGION + "::Tbl", stored);

        DynamoDbService restarted = new DynamoDbService(tables, new InMemoryStorage<>(), resolver, null, null,
                DynamoDbService.TableStateWindows.NONE);

        TableDefinition table = restarted.describeTable("Tbl", REGION);
        assertEquals("ACTIVE", table.getTableStatus());
        assertEquals(6L, table.getProvisionedThroughput().getReadCapacityUnits());
        assertEquals(7L, table.getProvisionedThroughput().getWriteCapacityUnits());
        assertEquals(6L, table.getWarmReadUnitsPerSecond());
        assertThat(table.isIopsUpdating(), is(false));
    }

    @Test
    void updateTable_iopsUpdating_countsThePendingIncreaseAgainstTheAccountQuota() {
        useWindows(0, 0, WINDOW_MS);
        for (String name : List.of("Aaa", "Bbb", "Ccc")) {
            call("CreateTable", createRequest(name, ""));
        }
        call("UpdateTable", "{\"TableName\": \"Aaa\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 40000, \"WriteCapacityUnits\": 5}}");

        AwsException e = refused("UpdateTable", "{\"TableName\": \"Bbb\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 40000, \"WriteCapacityUnits\": 5}}");

        assertThat(e.getErrorCode(), is("LimitExceededException"));
    }

    @Test
    void updateTable_iopsUpdating_checksAnIndexIncreaseOnTopOfThePendingTableIncrease() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Aaa", GSI));
        call("CreateTable", createRequest("Bbb", ""));
        call("UpdateTable", "{\"TableName\": \"Bbb\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 39990, \"WriteCapacityUnits\": 5}}");
        call("UpdateTable", "{\"TableName\": \"Aaa\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 40000, \"WriteCapacityUnits\": 5}}");
        String indexUpdate = "{\"TableName\": \"Aaa\", \"GlobalSecondaryIndexUpdates\": [{\"Update\": "
                + "{\"IndexName\": \"byG\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": %d, \"WriteCapacityUnits\": 5}}}]}";

        call("UpdateTable", indexUpdate.formatted(10));
        AwsException e = refused("UpdateTable", indexUpdate.formatted(11));

        assertThat(e.getErrorCode(), is("LimitExceededException"));
    }

    @Test
    void updateTable_iopsUpdating_refusesBeforeTheQuotaAndIndexChecksOfAnIndexUpdate() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", GSI));
        call("UpdateTable", throughputUpdate(6, 7));

        assertIopsRefused("""
                {"TableName": "Tbl", "ProvisionedThroughput": {"ReadCapacityUnits": 1000000, "WriteCapacityUnits": 1},
                 "GlobalSecondaryIndexUpdates": [{"Update": {"IndexName": "nope",
                   "ProvisionedThroughput": {"ReadCapacityUnits": 1000000, "WriteCapacityUnits": 1}}}]}
                """, "Table IOPS are currently being updated.");
    }

    @Test
    void updateTable_iopsUpdating_leavesInternalCallersAlone() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));
        call("UpdateTable", throughputUpdate(6, 7));

        new NativeDynamoDbTableService(service, new DynamoDbStreamService(mapper, new InMemoryStorage<>()), null, null)
                .updateThroughput("Tbl", new DynamoDbTableAccess.ThroughputChange(new DynamoDbTableAccess.ThroughputSpec(
                        new DynamoDbTableAccess.CapacityUnits(8, 9), null), Map.of()), REGION);

        assertShows(described(), 8, 9, 8, 9);
        timer.endWindows();
        assertShows(described(), 8, 9, 8, 9);
        call("UpdateTable", throughputUpdate(10, 10));
    }

    @Test
    void updateTable_provisionedModeOnATableStoredWithoutOne_isNoChange() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));
        service.describeTable("Tbl", REGION).setBillingMode(null);

        // The API handler refuses this switch without throughput, so call the service.
        service.updateTable("Tbl", null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                "PROVISIONED", REGION, true);

        assertThat(service.describeTable("Tbl", REGION).isIopsUpdating(), is(false));
        call("UpdateTable", throughputUpdate(6, 7));
    }

    @Test
    void updateTable_onATableStoredWithoutWarmThroughput_keepsItsOldWarmThroughputUntilTheWindowEnds() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Tbl", ""));
        TableDefinition stored = service.describeTable("Tbl", REGION);
        stored.setWarmReadUnitsPerSecond(0);
        stored.setWarmWriteUnitsPerSecond(0);

        call("UpdateTable", "{\"TableName\": \"Tbl\", \"BillingMode\": \"PAY_PER_REQUEST\"}");

        assertShows(described(), 0, 0, 5, 5);
        timer.endWindows();
        assertShows(described(), 0, 0, 12000, 4000);
    }

    @Test
    void updateTable_failingAfterItStoredTheThroughput_stillStartsItsWindow() {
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
                streams, null, new DynamoDbService.TableStateWindows(0, 0, WINDOW_MS, timer));
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        call("CreateTable", createRequest("Tbl", ""));
        putsBeforeFailure.set(1);

        assertThrows(IllegalStateException.class, () -> handle("UpdateTable", throughputUpdate(6, 7)));

        assertThat(timer.delays(), is(List.of(WINDOW_MS)));
        assertThat(statusOf("Tbl"), is("UPDATING"));
        timer.endWindows();
        assertThat(statusOf("Tbl"), is("ACTIVE"));
        assertShows(described(), 6, 7, 6, 7);
        call("UpdateTable", throughputUpdate(8, 8));
    }

    @Test
    void updateTable_windowsOfZero_applyThroughputAtOnceAndAcceptTheNextChange() {
        useWindows(0, 0, 0);
        call("CreateTable", createRequest("Tbl", ""));

        assertShows(call("UpdateTable", throughputUpdate(6, 7)).path("TableDescription"), 6, 7, 6, 7);
        call("UpdateTable", throughputUpdate(8, 9));
        assertShows(described(), 8, 9, 8, 9);
    }

    private String backupOfSource() {
        call("CreateTable", createRequest("Source", ""));
        timer.endWindows();
        putItem("Source");
        return call("CreateBackup", "{\"TableName\": \"Source\", \"BackupName\": \"backup\"}")
                .path("BackupDetails").path("BackupArn").asText();
    }

    private static String restoreRequest(String target, String backupArn) {
        return "{\"TargetTableName\": \"" + target + "\", \"BackupArn\": \"" + backupArn + "\"}";
    }

    private static String deleteBackupRequest(String backupArn) {
        return "{\"BackupArn\": \"" + backupArn + "\"}";
    }

    private void assertRefused(String action, String request, String code, String message) {
        AwsException e = refused(action, request);
        assertEquals(code, e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    @Test
    void restoreTableFromBackup_creatingWindow_keepsTheTableCreatingWithItsRestoreSummary() {
        useWindows(WINDOW_MS, 0, 0);
        String backupArn = backupOfSource();

        JsonNode answer = call("RestoreTableFromBackup", restoreRequest("Restored", backupArn))
                .path("TableDescription");
        JsonNode described = call("DescribeTable", named("Restored")).path("Table");

        for (JsonNode table : List.of(answer, described)) {
            assertThat(table.path("TableStatus").asText(), is("CREATING"));
            assertThat(table.path("RestoreSummary").path("SourceBackupArn").asText(), is(backupArn));
            assertThat(table.path("RestoreSummary").path("RestoreInProgress").asBoolean(), is(true));
        }
        timer.endWindows();
        JsonNode active = call("DescribeTable", named("Restored")).path("Table");
        assertThat(active.path("TableStatus").asText(), is("ACTIVE"));
        assertThat(active.has("RestoreSummary"), is(false));
        assertThat(call("Scan", named("Restored")).path("Count").asInt(), is(1));
        call("DeleteBackup", deleteBackupRequest(backupArn));
    }

    @Test
    void restoreTableFromBackup_creatingWindow_refusesTheBackupAndTheTableUntilItEnds() {
        useWindows(WINDOW_MS, 0, 0);
        String backupArn = backupOfSource();
        call("RestoreTableFromBackup", restoreRequest("Restored", backupArn));

        assertRefused("RestoreTableFromBackup", restoreRequest("Restored", backupArn), "TableInUseException",
                "Table: Restored is already being restored from backup: " + backupArn);
        assertRefused("RestoreTableFromBackup", restoreRequest("Source", backupArn), "TableAlreadyExistsException",
                "Table already exists: Source");
        assertRefused("RestoreTableFromBackup", restoreRequest("Other", backupArn), "BackupInUseException",
                "Backup is being used to restore another table: " + backupArn);
        assertRefused("DeleteBackup", deleteBackupRequest(backupArn), "BackupInUseException",
                "Backup is being used to restore table: " + backupArn);
        assertRefused("DeleteTable", named("Restored"), "ResourceInUseException",
                "Attempt to change a resource which is still in use: Table: Restored is being used.");
        assertRefused("CreateBackup", "{\"TableName\": \"Restored\", \"BackupName\": \"backup\"}",
                "TableNotFoundException", "Table not found: Restored");

        timer.endWindows();
        call("RestoreTableFromBackup", restoreRequest("Other", backupArn));
        call("DeleteTable", named("Restored"));
    }

    @Test
    void restoreTableFromBackup_concurrentRestoresAndDeletes_letsOneUseTheBackup() throws Exception {
        for (int round = 0; round < 50; round++) {
            useWindows(WINDOW_MS, 0, 0);
            String backupArn = backupOfSource();
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<Boolean>> answers = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
                for (int i = 0; i < 4; i++) {
                    String restore = restoreRequest("Restored" + i, backupArn);
                    answers.add(pool.submit(() -> succeeds(startGate, "RestoreTableFromBackup", restore)));
                    answers.add(pool.submit(() -> succeeds(startGate, "DeleteBackup", deleteBackupRequest(backupArn))));
                }
                startGate.countDown();
            }
            int succeeded = 0;
            for (Future<Boolean> answer : answers) {
                succeeded += answer.get() ? 1 : 0;
            }
            assertEquals(1, succeeded);
        }
    }

    private boolean succeeds(CountDownLatch startGate, String action, String request) throws Exception {
        startGate.await();
        try {
            call(action, request);
            return true;
        } catch (AwsException e) {
            assertThat(e.getErrorCode(), is(oneOf("BackupInUseException", "BackupNotFoundException")));
            return false;
        }
    }

    @Test
    void restoreTableToPointInTime_creatingWindow_refusesASecondRestoreToTheTable() {
        useWindows(WINDOW_MS, 0, 0);
        backupOfSource();
        call("UpdateContinuousBackups", "{\"TableName\": \"Source\", "
                + "\"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}}");
        String restore = "{\"SourceTableName\": \"Source\", \"TargetTableName\": \"%s\", "
                + "\"UseLatestRestorableTime\": true}";

        JsonNode answer = call("RestoreTableToPointInTime", restore.formatted("Restored")).path("TableDescription");

        assertThat(answer.path("RestoreSummary").has("SourceBackupArn"), is(false));
        assertRefused("RestoreTableToPointInTime", restore.formatted("Restored"), "TableInUseException",
                "Table is in the process of being created: Restored");
        call("RestoreTableToPointInTime", restore.formatted("Other"));
        timer.endWindows();
        assertThat(statusOf("Restored"), is("ACTIVE"));
        assertThat(statusOf("Other"), is("ACTIVE"));
    }

    @Test
    void reset_dropsTheWindowAndLeavesTheTableCreating() {
        useWindows(WINDOW_MS, 0, 0);
        call("CreateTable", createRequest("Tbl", ""));
        assertThat(service.pendingWindowCount(), is(1));
        service.clearProcessState();

        assertThat(service.pendingWindowCount(), is(0));
        assertThat(statusOf("Tbl"), is("CREATING"));
    }

    @Test
    void windowsOfZero_keepTablesActiveAtOnceAndGoneAtOnce() {
        useWindows(0, 0, 0);

        assertThat(call("CreateTable", createRequest("Tbl", GSI)).path("TableDescription")
                .path("TableStatus").asText(), is("ACTIVE"));
        assertThat(call("UpdateTable", "{\"TableName\": \"Tbl\", \"ProvisionedThroughput\": "
                + "{\"ReadCapacityUnits\": 6, \"WriteCapacityUnits\": 6}}").path("TableDescription")
                .path("TableStatus").asText(), is("ACTIVE"));
        assertThat(call("DescribeTable", named("Tbl")).path("Table").path("GlobalSecondaryIndexes").get(0)
                .path("IndexStatus").asText(), is("ACTIVE"));
        putItem("Tbl");
        assertThat(call("DeleteTable", named("Tbl")).path("TableDescription").path("TableStatus").asText(),
                is("DELETING"));
        assertThat(service.findTable("Tbl", REGION).isPresent(), is(false));
    }

    @Test
    void internalCallers_ignoreTheWindowsAndStayActiveOrGoneAtOnce() {
        useWindows(WINDOW_MS, WINDOW_MS, WINDOW_MS);

        TableDefinition table = service.createTable("Tbl", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        assertThat(table.getTableStatus(), is("ACTIVE"));
        service.updateTable("Tbl", 6L, 6L, REGION);
        assertThat(statusOf("Tbl"), is("ACTIVE"));

        service.deleteTable("Tbl", REGION);

        assertThat(service.findTable("Tbl", REGION).isPresent(), is(false));
    }

    @Test
    void constructor_readsTheThreeWindowsFromConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().tableCreatingMs()).thenReturn(WINDOW_MS);
        when(config.services().dynamodb().tableDeletingMs()).thenReturn(WINDOW_MS);
        when(config.services().dynamodb().tableUpdatingMs()).thenReturn(WINDOW_MS);
        when(config.services().dynamodb().nativeEngine()).thenReturn(NativeEngine.V1);
        when(config.services().dynamodb().pointInTimeHistoryMb()).thenReturn(16);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any(TypeReference.class)))
                .thenAnswer(invocation -> new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000"));

        DynamoDbService configured = new DynamoDbService(storageFactory, new RegionResolver(REGION, "000000000000"),
                null, null, null, mapper, config);

        assertThat(configured.apiCreateStatus(), is("CREATING"));
        configured.createTable("Tbl", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        configured.deleteTableFromApi("Tbl", REGION);
        assertThat(configured.findTable("Tbl", REGION).orElseThrow().getTableStatus(), is("DELETING"));
    }

    @Test
    void constructor_defaultsKeepTablesActive() {
        assertThat(service.apiCreateStatus(), is("ACTIVE"));
    }

    @Test
    void restart_endsAStoredUpdatingWindowAndRemovesADeletingTable() {
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        AccountAwareStorageBackend<TableDefinition> tables =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
        DynamoDbService before = new DynamoDbService(tables, new InMemoryStorage<>(), resolver, null, null,
                new DynamoDbService.TableStateWindows(0, WINDOW_MS, WINDOW_MS, new ManualWindowTimer()));
        for (String name : List.of("Updating", "Deleting")) {
            before.createTable(name, List.of(new KeySchemaElement("pk", "HASH")),
                    List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        }
        before.startUpdatingWindow(before.describeTable("Updating", REGION), REGION);
        before.deleteTableFromApi("Deleting", REGION);
        assertEquals("UPDATING", before.describeTable("Updating", REGION).getTableStatus());
        assertEquals("DELETING", before.describeTable("Deleting", REGION).getTableStatus());

        DynamoDbService restarted = new DynamoDbService(tables, new InMemoryStorage<>(), resolver, null, null,
                DynamoDbService.TableStateWindows.NONE);

        assertEquals("ACTIVE", restarted.describeTable("Updating", REGION).getTableStatus());
        assertThat(restarted.findTable("Deleting", REGION).isPresent(), is(false));
    }

    @Test
    void listTables_afterRemoval_noLongerListsTheTable() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", createRequest("Tbl", ""));
        call("DeleteTable", named("Tbl"));

        timer.endWindows();

        assertThat(call("ListTables", "{}").path("TableNames").size(), equalTo(0));
    }

    @Test
    void startUpdatingWindow_afterAConcurrentDelete_leavesTheDeletionAlone() {
        useWindows(0, WINDOW_MS, WINDOW_MS);
        call("CreateTable", createRequest("Raced", ""));
        TableDefinition updated = service.describeTable("Raced", REGION);
        service.deleteTableFromApi("Raced", REGION);

        service.startUpdatingWindow(updated, REGION);

        assertEquals("DELETING", statusOf("Raced"));
        timer.endWindows();
        assertThat(service.findTable("Raced", REGION).isPresent(), is(false));
    }

    @Test
    void startUpdatingWindow_forATableDeletedAndCreatedAgain_leavesTheNewTableActive() {
        useWindows(0, 0, WINDOW_MS);
        call("CreateTable", createRequest("Again", ""));
        TableDefinition updated = service.describeTable("Again", REGION);
        call("DeleteTable", named("Again"));
        call("CreateTable", createRequest("Again", ""));

        service.startUpdatingWindow(updated, REGION);

        assertEquals("ACTIVE", statusOf("Again"));
    }

    @Test
    void deleteTable_ofADeletingTableWithNoWindowLeft_removesIt() {
        call("CreateTable", createRequest("Stuck", ""));
        TableDefinition stuck = service.describeTable("Stuck", REGION);
        stuck.setTableStatus("DELETING");
        service.persistTable("Stuck", stuck, REGION);

        call("DeleteTable", named("Stuck"));

        assertThat(service.findTable("Stuck", REGION).isPresent(), is(false));
    }

    @Test
    void createTable_creatingWindow_storesTheTableCreatingFromTheFirstWrite() throws Exception {
        List<String> stored = new ArrayList<>();
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, TableDefinition table) {
                stored.add(table.getTableStatus());
                super.put(key, table);
            }
        };
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        DynamoDbService recording = new DynamoDbService(tables, new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(WINDOW_MS, 0, 0, new ManualWindowTimer()));

        new NativeDynamoDbJsonHandler(recording, streams, null, mapper)
                .handle("CreateTable", json(createRequest("Tbl", "")), REGION);

        assertThat(stored.get(0), is("CREATING"));
    }

    @Test
    void deleteTable_deletingWindow_keepsTheNameUntilAFailedRemovalIsFinished() throws Exception {
        ManualWindowTimer failingTimer = new ManualWindowTimer();
        AtomicBoolean failNext = new AtomicBoolean(true);
        InMemoryStorage<String, Map<String, JsonNode>> items = new InMemoryStorage<>() {
            @Override
            public synchronized void delete(String key) {
                if (failNext.getAndSet(false)) {
                    throw new IllegalStateException("write failed");
                }
                super.delete(key);
            }
        };
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        DynamoDbService failing = new DynamoDbService(new InMemoryStorage<>(), items,
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(0, WINDOW_MS, 0, failingTimer));
        NativeDynamoDbJsonHandler failingHandler = new NativeDynamoDbJsonHandler(failing, streams, null, mapper);
        failingHandler.handle("CreateTable", json(createRequest("Tbl", "")), REGION);
        failingHandler.handle("DeleteTable", json(named("Tbl")), REGION);

        failingTimer.endWindows();
        assertThat(failNext.get(), is(false));

        assertThat(failing.describeTable("Tbl", REGION).getTableStatus(), is("DELETING"));
        AwsException exists = assertThrows(AwsException.class,
                () -> failingHandler.handle("CreateTable", json(createRequest("Tbl", "")), REGION));
        assertThat(exists.getMessage(), is("Table already exists: Tbl"));
        failingHandler.handle("DeleteTable", json(named("Tbl")), REGION);
        assertThat(failing.findTable("Tbl", REGION).isPresent(), is(false));
    }

    @Test
    void searchVectors_creatingWindow_answersNotFoundEvenForAnUnknownIndex() {
        useWindows(WINDOW_MS, 0, 0);
        call("CreateTable", VECTOR_TABLE);

        assertThat(refused("SearchVectors", search("vix")).getMessage(), is("Requested resource not found"));
        assertThat(refused("SearchVectors", search("nope")).getMessage(), is("Requested resource not found"));
    }

    @Test
    void searchVectors_deletingWindow_stillSearches() {
        useWindows(0, WINDOW_MS, 0);
        call("CreateTable", VECTOR_TABLE);
        call("DeleteTable", named("Vec"));

        assertThat(call("SearchVectors", search("vix")).path("SearchResults").size(), is(0));
    }

    @Test
    void tinyWindows_stillAnswerCreatingAndUpdating() {
        useWindows(1, 0, 1, DynamoDbService.WindowTimer.DELAYED);

        assertThat(call("CreateTable", createRequest("Tbl", "")).path("TableDescription").path("TableStatus")
                .asText(), is("CREATING"));
        awaitStatus("Tbl", "ACTIVE");
        assertThat(call("UpdateTable", """
                {"TableName": "Tbl", "ProvisionedThroughput": {"ReadCapacityUnits": 6, "WriteCapacityUnits": 6}}
                """).path("TableDescription").path("TableStatus").asText(), is("UPDATING"));
    }

    @Test
    void describeStream_creatingWindow_leavesNoShardCursorOnAStreamOfSeveralShards() throws Exception {
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>(),
                new DynamoDbStreamService.Settings(2, null, false, false), Clock.systemUTC());
        DynamoDbService sharded = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(WINDOW_MS, 0, 0, new ManualWindowTimer()));
        JsonNode created = mapper.convertValue(new NativeDynamoDbJsonHandler(sharded, streams, null, mapper)
                .handle("CreateTable", json(createRequest("Tbl", """
                        , "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}
                        """)), REGION).getEntity(), JsonNode.class);
        String streamArn = created.path("TableDescription").path("LatestStreamArn").asText();

        JsonNode described = mapper.convertValue(new NativeDynamoDbStreamsJsonHandler(streams, sharded,
                new RegionResolver(REGION, "000000000000"), mapper).handle("DescribeStream",
                json("{\"StreamArn\": \"" + streamArn + "\", \"Limit\": 1}"), REGION).getEntity(), JsonNode.class)
                .path("StreamDescription");

        assertThat(described.path("Shards").size(), is(0));
        assertThat(described.path("LastEvaluatedShardId").isNull(), is(true));
    }

    @Test
    void suspendTableStateWindows_leavesTheTableInItsState() {
        useWindows(WINDOW_MS, 0, 0);
        call("CreateTable", createRequest("Tbl", ""));
        assertThat(service.pendingWindowCount(), is(1));
        service.suspendTableStateWindows();

        assertThat(service.pendingWindowCount(), is(0));
        assertThat(statusOf("Tbl"), is("CREATING"));
    }

    @Test
    void finishSuspendedTableStateWindows_afterAFailedWipe_endsEachWindowAtOnce() {
        useWindows(WINDOW_MS, WINDOW_MS, WINDOW_MS);
        call("CreateTable", createRequest("Creating", ""));
        call("CreateTable", createRequest("Updating", ""));
        call("CreateTable", createRequest("Deleting", ""));
        TableDefinition updating = service.describeTable("Updating", REGION);
        updating.setTableStatus("ACTIVE");
        service.persistTable("Updating", updating, REGION);
        service.startUpdatingWindow(updating, REGION);
        TableDefinition deleting = service.describeTable("Deleting", REGION);
        deleting.setTableStatus("ACTIVE");
        service.persistTable("Deleting", deleting, REGION);
        service.deleteTableFromApi("Deleting", REGION);
        service.suspendTableStateWindows();

        service.finishSuspendedTableStateWindows();

        assertThat(statusOf("Creating"), is("ACTIVE"));
        assertThat(statusOf("Updating"), is("ACTIVE"));
        assertThat(service.findTable("Deleting", REGION).isPresent(), is(false));
        assertThat(service.pendingWindowCount(), is(0));
    }

    @Test
    void finishSuspendedTableStateWindows_leavesATableCreatedAfterTheWipeAlone() throws Exception {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, new InMemoryStorage<>());
        DynamoDbService wiped = new DynamoDbService(tables, new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams, null,
                new DynamoDbService.TableStateWindows(WINDOW_MS, 0, 0, new ManualWindowTimer()));
        NativeDynamoDbJsonHandler wipedHandler = new NativeDynamoDbJsonHandler(wiped, streams, null, mapper);
        wipedHandler.handle("CreateTable", json(createRequest("Tbl", "")), REGION);
        wiped.suspendTableStateWindows();
        tables.clear();
        wiped.clearProcessState();
        wipedHandler.handle("CreateTable", json(createRequest("Tbl", "")), REGION);

        wiped.finishSuspendedTableStateWindows();

        assertThat(wiped.describeTable("Tbl", REGION).getTableStatus(), is("CREATING"));
        assertThat(wiped.pendingWindowCount(), is(1));
    }

    private static final String STREAM_SPEC =
            ", \"StreamSpecification\": {\"StreamEnabled\": true, \"StreamViewType\": \"KEYS_ONLY\"}";
    private static final String INVALID_JSON =
            "One or more parameter values were invalid: Invalid policy document: This policy contains invalid Json";

    private static String policyDocument(String action, String resource) {
        return policyOn(resource, "\"000000000000\"", "\"" + action + "\"", null);
    }

    private void assertRefused(String action, ObjectNode request, String code, String message) {
        assertRefused(action, request.toString(), code, message);
    }

    @Test
    void createTable_creatingWindow_refusesPolicyChangesAfterThePolicyChecks() {
        useWindows(WINDOW_MS, 0, 0);
        JsonNode tbl = call("CreateTable", createRequest("Tbl", STREAM_SPEC)).path("TableDescription");
        String tblArn = tbl.path("TableArn").asText();
        String streamArn = tbl.path("LatestStreamArn").asText();
        String label = streamArn.substring(streamArn.indexOf("/stream/") + "/stream/".length());
        JsonNode pol = call("CreateTable", createRequest("Pol", ", \"ResourcePolicy\": "
                + mapper.writeValueAsString(policyDocument("dynamodb:GetItem",
                        "arn:aws:dynamodb:us-east-1:000000000000:table/Pol")))).path("TableDescription");
        String polArn = pol.path("TableArn").asText();
        String polPolicy = policyDocument("dynamodb:GetItem", polArn);
        String tablePolicy = policyDocument("dynamodb:GetItem", tblArn);
        String inUse = "ResourceInUseException";
        String creatingTbl = "Attempt to change a resource which is still in use: Table is being created: Tbl";

        assertRefused("PutResourcePolicy", request(tblArn, tablePolicy, null), inUse, creatingTbl);
        assertRefused("PutResourcePolicy", request(tblArn, tablePolicy, "123"), inUse, creatingTbl);
        assertRefused("DeleteResourcePolicy", request(tblArn, null, null), inUse, creatingTbl);
        assertRefused("DeleteResourcePolicy", request(tblArn, null, "123"), inUse, creatingTbl);
        assertRefused("PutResourcePolicy", request(tblArn, "{", null), "ValidationException", INVALID_JSON);

        String creatingPol = "Attempt to change a resource which is still in use: Table is being created: Pol";
        assertRefused("PutResourcePolicy", request(polArn, polPolicy, null), inUse, creatingPol);
        assertRefused("DeleteResourcePolicy", request(polArn, null, null), inUse, creatingPol);
        assertThat(call("GetResourcePolicy", "{\"ResourceArn\": \"" + polArn + "\"}").has("Policy"), is(true));

        String streamPolicy = policyDocument("dynamodb:GetRecords", streamArn);
        String enabling = "Attempt to change a resource which is still in use: Cannot update/delete policy while Stream: "
                + label + " is being enabled for Table: Tbl";
        assertRefused("PutResourcePolicy", request(streamArn, streamPolicy, null), inUse, enabling);
        assertRefused("DeleteResourcePolicy", request(streamArn, null, null), inUse, enabling);

        String unknownStream = tblArn + "/stream/2020-01-01T00:00:00.000";
        assertRefused("PutResourcePolicy",
                request(unknownStream, policyDocument("dynamodb:GetRecords", unknownStream), null),
                "ResourceNotFoundException",
                "Requested resource not found: Stream: 2020-01-01T00:00:00.000 not found for Table: Tbl");

        timer.endWindows();

        assertThat(call("PutResourcePolicy", request(tblArn, tablePolicy, null).toString()).has("RevisionId"), is(true));
        assertThat(call("PutResourcePolicy", request(streamArn, streamPolicy, null).toString()).has("RevisionId"),
                is(true));
    }

    @Test
    void deleteTable_deletingWindow_refusesPolicyChangesAfterThePolicyChecks() {
        useWindows(0, WINDOW_MS, 0);
        String arn = call("CreateTable", createRequest("Tbl", "")).path("TableDescription").path("TableArn").asText();
        String policy = policyDocument("dynamodb:GetItem", arn);
        String other = policyDocument("dynamodb:PutItem", arn);
        String revisionId = call("PutResourcePolicy", request(arn, policy, null).toString()).path("RevisionId").asText();
        call("DeleteTable", named("Tbl"));
        String inUse = "ResourceInUseException";
        String deleting = "Attempt to change a resource which is still in use: Table is being deleted: Tbl";

        assertRefused("PutResourcePolicy", request(arn, other, null), inUse, deleting);
        assertRefused("PutResourcePolicy", request(arn, other, "123"), inUse, deleting);
        assertRefused("DeleteResourcePolicy", request(arn, null, null), inUse, deleting);
        assertRefused("DeleteResourcePolicy", request(arn, null, "123"), inUse, deleting);
        assertRefused("DeleteResourcePolicy", request(arn, null, revisionId), inUse, deleting);
        assertRefused("PutResourcePolicy", request(arn, "{", null), "ValidationException", INVALID_JSON);
        assertThat(call("GetResourcePolicy", "{\"ResourceArn\": \"" + arn + "\"}").has("Policy"), is(true));
    }
}
