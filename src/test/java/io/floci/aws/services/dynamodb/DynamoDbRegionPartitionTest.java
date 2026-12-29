package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbRegionPartitionTest {

    private static final String REGION = "local-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_ARN = "arn:aws-cn:dynamodb:local-1:" + ACCOUNT + ":table/Users";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private NativeDynamoDbJsonHandler tables;
    private NativeDynamoDbStreamsJsonHandler streams;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, TableDefinition> tableStore = new InMemoryStorage<>();
        RegionResolver regionResolver = new RegionResolver("cn-north-1", ACCOUNT, "aws-cn");
        DynamoDbStreamService streamService = new DynamoDbStreamService(mapper, tableStore,
                DynamoDbStreamService.Settings.DEFAULTS, new MutableClock());
        DynamoDbService service = new DynamoDbService(tableStore, null, regionResolver, streamService, null);
        service.allowUnknownRegions(true);
        tables = new NativeDynamoDbJsonHandler(service, streamService, null, mapper);
        streams = new NativeDynamoDbStreamsJsonHandler(streamService, service, regionResolver, mapper);
    }

    private JsonNode call(String operation, String request) throws Exception {
        return entity(tables.handle(operation, mapper.readValue(request, ObjectNode.class), REGION));
    }

    private JsonNode entity(Response response) {
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }

    private JsonNode createTable() throws Exception {
        return call("CreateTable", """
                {"TableName":"Users","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],
                 "SSESpecification":{"Enabled":true,"SSEType":"KMS"},
                 "StreamSpecification":{"StreamEnabled":true,"StreamViewType":"KEYS_ONLY"}}
                """).get("TableDescription");
    }

    private static String policyOn(String arn) {
        return ("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + ACCOUNT + "\"},\"Action\":\"dynamodb:GetItem\",\"Resource\":\"" + arn + "\"}]}")
                .replace("\"", "\\\"");
    }

    @Test
    void anUnlistedRegionsArnsTakeTheDeploymentPartition() throws Exception {
        JsonNode table = createTable();
        JsonNode backup = call("CreateBackup", "{\"TableName\":\"Users\",\"BackupName\":\"nightly\"}").get("BackupDetails");

        assertEquals(TABLE_ARN, table.get("TableArn").asString());
        assertTrue(table.get("LatestStreamArn").asString().startsWith(TABLE_ARN + "/stream/"));
        assertTrue(table.get("SSEDescription").get("KMSMasterKeyArn").asString().startsWith("arn:aws-cn:kms:local-1:"));
        assertTrue(backup.get("BackupArn").asString().startsWith(TABLE_ARN + "/backup/"));
    }

    @Test
    void anUnlistedRegionsBackupArnIsTakenBack() throws Exception {
        createTable();
        String backupArn = call("CreateBackup", "{\"TableName\":\"Users\",\"BackupName\":\"nightly\"}")
                .get("BackupDetails").get("BackupArn").asString();

        assertEquals(backupArn, call("DescribeBackup", "{\"BackupArn\":\"" + backupArn + "\"}")
                .get("BackupDescription").get("BackupDetails").get("BackupArn").asString());
        assertEquals(0, call("ListBackups", "{\"ExclusiveStartBackupArn\":\"" + backupArn + "\"}")
                .get("BackupSummaries").size());
        assertEquals(backupArn, call("RestoreTableFromBackup", "{\"BackupArn\":\"" + backupArn
                + "\",\"TargetTableName\":\"Restored\"}").get("TableDescription").get("RestoreSummary")
                .get("SourceBackupArn").asString());
        assertEquals("DELETED", call("DeleteBackup", "{\"BackupArn\":\"" + backupArn + "\"}")
                .get("BackupDescription").get("BackupDetails").get("BackupStatus").asString());
    }

    @Test
    void anUnlistedRegionsArnsAreTakenBack() throws Exception {
        String streamArn = createTable().get("LatestStreamArn").asString();

        call("DescribeTable", "{\"TableName\":\"" + TABLE_ARN + "\"}");
        call("PutItem", "{\"TableName\":\"" + TABLE_ARN + "\",\"Item\":{\"id\":{\"S\":\"a\"}}}");
        assertEquals("a", call("GetItem", "{\"TableName\":\"" + TABLE_ARN + "\",\"Key\":{\"id\":{\"S\":\"a\"}}}")
                .get("Item").get("id").get("S").asString());
        JsonNode batch = call("BatchGetItem",
                "{\"RequestItems\":{\"" + TABLE_ARN + "\":{\"Keys\":[{\"id\":{\"S\":\"a\"}}]}}}");
        assertEquals(1, batch.get("Responses").get(TABLE_ARN).size());
        call("PutResourcePolicy", "{\"ResourceArn\":\"" + TABLE_ARN + "\",\"Policy\":\"" + policyOn(TABLE_ARN) + "\"}");
        assertTrue(call("GetResourcePolicy", "{\"ResourceArn\":\"" + TABLE_ARN + "\"}").has("Policy"));
        call("PutResourcePolicy", "{\"ResourceArn\":\"" + streamArn + "\",\"Policy\":\"" + policyOn(streamArn)
                .replace("dynamodb:GetItem", "dynamodb:GetRecords") + "\"}");
        assertEquals(streamArn, entity(streams.handle("DescribeStream",
                mapper.readValue("{\"StreamArn\":\"" + streamArn + "\"}", ObjectNode.class), REGION))
                .get("StreamDescription").get("StreamArn").asString());
    }

    @Test
    void anUnlistedRegionTakesReplicas() throws Exception {
        createTable();

        assertEquals("local-2", call("UpdateTable", replicaUpdate("Create", "\"RegionName\":\"local-2\""))
                .get("TableDescription").get("Replicas").get(0).get("RegionName").asString());
        call("UpdateTable", replicaUpdate("Update", "\"RegionName\":\"local-2\",\"TableClassOverride\":\"STANDARD\""));
        assertFalse(call("UpdateTable", replicaUpdate("Delete", "\"RegionName\":\"local-2\""))
                .get("TableDescription").has("Replicas"));
        AwsException blank = assertThrows(AwsException.class,
                () -> call("UpdateTable", replicaUpdate("Create", "\"RegionName\":\"\"")));
        assertTrue(blank.getMessage().startsWith("Region  is not supported."), blank.getMessage());
    }

    @Test
    void anUnlistedRegionTakesStrongReplicasButAPublishedOneMustSupportThem() throws Exception {
        createTable();

        AwsException unsupported = assertThrows(AwsException.class,
                () -> call("UpdateTable", strongReplicas("local-2", "sa-east-1")));
        assertEquals("Unsupported Region(s) specified for global tables with MultiRegionConsistency set to STRONG: "
                + "[sa-east-1].", unsupported.getMessage());
        assertEquals("STRONG", call("UpdateTable", strongReplicas("local-2", "local-3"))
                .get("TableDescription").get("MultiRegionConsistency").asString());
    }

    private static String strongReplicas(String first, String second) {
        return """
                {"TableName":"Users","MultiRegionConsistency":"STRONG","ReplicaUpdates":[
                    {"Create":{"RegionName":"%s"}},{"Create":{"RegionName":"%s"}}]}""".formatted(first, second);
    }

    private static String replicaUpdate(String action, String members) {
        return "{\"TableName\":\"Users\",\"ReplicaUpdates\":[{\"" + action + "\":{" + members + "}}]}";
    }
}
