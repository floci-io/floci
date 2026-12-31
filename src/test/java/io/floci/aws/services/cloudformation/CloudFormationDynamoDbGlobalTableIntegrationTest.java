package io.floci.aws.services.cloudformation;

import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.MultiRegionConsistency;
import software.amazon.awssdk.services.dynamodb.model.PointInTimeRecoveryDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveDescription;
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveStatus;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.cloudformation.SsmParameterTestSupport.parameterValue;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * {@code AWS::DynamoDB::GlobalTable} through the per-service provisioner: {@code Ref} is the table
 * name, every read-only attribute the registry schema declares ({@code Arn}, {@code TableId})
 * resolves through {@code Fn::GetAtt} to the value DescribeTable reports, and deleting the stack
 * removes the table. A stack status alone proves nothing here: an unowned type is stubbed
 * CREATE_COMPLETE with an {@code arn:aws:stub} attribute, so the assertions compare against the
 * DynamoDB API.
 */
@QuarkusTest
class CloudFormationDynamoDbGlobalTableIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String DDB_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/dynamodb/aws4_request";
    private static final Duration STACK_DELETE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration STACK_DELETE_POLL_INTERVAL = Duration.ofMillis(50);
    private static final String UNPROTECTED_REGIONAL = """
            "TableType": "Regional",
            "Replicas": [{"Region": "us-east-1", "DisassociationProtectionEnabled": false}]
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-gt-rollback");

    @InjectSpy
    DynamoDbService dynamoDb;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void globalTableRefAndGetAttResolveToTheDescribedTableAndStackDeleteRemovesIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String tableName = "gt-v2-table-" + suffix;
        String stackName = "gt-v2-stack-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Orders": {
                      "Type": "AWS::DynamoDB::GlobalTable",
                      "Properties": {
                        "TableName": "%s",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST",
                        "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}]
                      }
                    },
                    "RefParam": {
                      "Type": "AWS::SSM::Parameter",
                      "Properties": {"Name": "/gt-v2/%s/ref", "Type": "String", "Value": {"Ref": "Orders"}}
                    },
                    "ArnParam": {
                      "Type": "AWS::SSM::Parameter",
                      "Properties": {"Name": "/gt-v2/%s/arn", "Type": "String",
                                     "Value": {"Fn::GetAtt": ["Orders", "Arn"]}}
                    },
                    "TableIdParam": {
                      "Type": "AWS::SSM::Parameter",
                      "Properties": {"Name": "/gt-v2/%s/table-id", "Type": "String",
                                     "Value": {"Fn::GetAtt": ["Orders", "TableId"]}}
                    }
                  }
                }
                """.formatted(tableName, suffix, suffix, suffix);

        createStack(stackName, template);
        assertStackStatus(stackName, "CREATE_COMPLETE");

        JsonPath described = describeTable(tableName).jsonPath();
        assertEquals("PAY_PER_REQUEST", described.getString("Table.BillingModeSummary.BillingMode"));
        assertEquals(0L, described.getLong("Table.ProvisionedThroughput.ReadCapacityUnits"));
        assertEquals(0L, described.getLong("Table.ProvisionedThroughput.WriteCapacityUnits"));
        String tableArn = described.getString("Table.TableArn");
        String tableId = described.getString("Table.TableId");
        assertTrue(tableArn != null && tableArn.startsWith("arn:aws:dynamodb:"), "TableArn: " + tableArn);
        assertFalse(tableId == null || tableId.isBlank(), "DescribeTable reported no TableId");

        // The Replicas property is applied: the declared non-local region is tracked, and the
        // deployment region is reported as a replica too, so DescribeTable lists both, as AWS does for
        // a global table.
        List<String> replicaRegions = described.getList("Table.Replicas.RegionName");
        assertTrue(replicaRegions != null && replicaRegions.contains("us-west-2"),
                "DescribeTable Replicas did not report us-west-2: " + replicaRegions);
        assertTrue(replicaRegions.contains("us-east-1"),
                "DescribeTable Replicas did not report the deployment region us-east-1: " + replicaRegions);

        assertEquals(tableName, parameterValue("/gt-v2/" + suffix + "/ref"));
        assertEquals(tableArn, parameterValue("/gt-v2/" + suffix + "/arn"));
        assertEquals(tableId, parameterValue("/gt-v2/" + suffix + "/table-id"));

        deleteStack(stackName);
        CfnStackWaits.awaitStackDeleted(stackName);

        given()
            .contentType("application/x-amz-json-1.0")
            .header("Authorization", DDB_AUTH)
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .body("{\"TableName\":\"" + tableName + "\"}")
        .when().post("/").then().statusCode(400)
            .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void failedUpdateAndRetriedRollbackRestoreGlobalTableProperties() {
        String tableName = stack.name();
        String initial = globalTableTemplate(tableName,
                """
                "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": true},
                "Replicas": [
                  {
                    "Region": "us-east-1",
                    "PointInTimeRecoverySpecification": {
                      "PointInTimeRecoveryEnabled": true,
                      "RecoveryPeriodInDays": 7
                    }
                  },
                  {"Region": "us-west-2"}
                ]
                """, "");

        stack.create(initial);
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());
        String originalStreamArn = ddb.describeTable(r -> r.tableName(tableName)).table().latestStreamArn();
        assertGlobalTableState(ddb, tableName, originalStreamArn, Set.of("us-east-1", "us-west-2"),
                "ENABLED", "expiresAt", "ENABLED", 7);

        String failedAddReplica = globalTableTemplate(tableName,
                """
                "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": false},
                "Replicas": [
                  {"Region": "us-east-1"},
                  {"Region": "us-west-2"},
                  {"Region": "eu-west-1"}
                ]
                """, CfnStackWaits.failingResourceAfter("Orders"));

        stack.update(failedAddReplica, "UPDATE_ROLLBACK_COMPLETE");
        assertGlobalTableState(ddb, tableName, originalStreamArn, Set.of("us-east-1", "us-west-2"),
                "ENABLED", "expiresAt", "ENABLED", 7);

        String failedRemoveReplica = globalTableTemplate(tableName,
                """
                "Replicas": [
                  {
                    "Region": "us-east-1",
                    "PointInTimeRecoverySpecification": {
                      "PointInTimeRecoveryEnabled": true,
                      "RecoveryPeriodInDays": 14
                    }
                  }
                ]
                """, CfnStackWaits.failingResourceAfter("Orders"));

        doThrow(new IllegalStateException("simulated replica restore failure"))
                .doCallRealMethod()
                .when(dynamoDb).applyReplicaUpdates(eq(tableName), eq(List.of("us-west-2")), eq(List.of()),
                        eq("us-east-1"));
        try {
            stack.update(failedRemoveReplica, "UPDATE_ROLLBACK_FAILED");

            CfnStackWaits.continueUpdateRollback(tableName, null);
            CfnStackWaits.awaitStatus(tableName, "UPDATE_ROLLBACK_COMPLETE");
        } finally {
            doCallRealMethod().when(dynamoDb).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
        }

        assertGlobalTableState(ddb, tableName, originalStreamArn, Set.of("us-east-1", "us-west-2"),
                "ENABLED", "expiresAt", "ENABLED", 7);
    }

    @Test
    void globalTableWithOneReplicaIsARegionalTable() {
        String tableName = stack.name();
        String oneReplica = globalTableTemplate(tableName, """
                "Replicas": [{"Region": "us-east-1"}]
                """, "");
        String twoReplicas = """
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}]
                """;
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());

        stack.create(oneReplica);
        assertRegional(ddb, tableName);

        stack.update(globalTableTemplate(tableName, twoReplicas, CfnStackWaits.failingResourceAfter("Orders")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertRegional(ddb, tableName);

        stack.update(globalTableTemplate(tableName, twoReplicas, ""), "UPDATE_COMPLETE");
        assertEquals(Set.of("us-east-1", "us-west-2"), ddb.describeTable(r -> r.tableName(tableName)).table()
                .replicas().stream().map(ReplicaDescription::regionName).collect(Collectors.toSet()));

        stack.update(oneReplica, "UPDATE_COMPLETE");
        assertRegional(ddb, tableName);
    }

    @Test
    void tableTypeRegionalKeepsTheTableAndLeavesTheGlobalTable() {
        String tableName = stack.name();
        String regional = globalTableTemplate(tableName, """
                "TableType": "Regional",
                "Replicas": [{"Region": "us-east-1"}]
                """, "");
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());
        stack.create(globalTableTemplate(tableName, twoReplicas("true"), ""));
        ddb.putItem(r -> r.tableName(tableName).item(Map.of("pk", AttributeValue.fromS("a"))));

        stack.update(regional, "UPDATE_ROLLBACK_COMPLETE");
        assertProtection(ddb, tableName, true);

        stack.update(globalTableTemplate(tableName, twoReplicas("false"),
                CfnStackWaits.failingResourceAfter("Orders")), "UPDATE_ROLLBACK_COMPLETE");
        assertProtection(ddb, tableName, true);

        stack.update(globalTableTemplate(tableName, twoReplicas("false"), ""), "UPDATE_COMPLETE");
        assertProtection(ddb, tableName, false);

        stack.update(regional, "UPDATE_COMPLETE");
        assertRegional(ddb, tableName);
        assertEquals(1, ddb.scan(r -> r.tableName(tableName)).count());
    }

    @Test
    void aProtectionDeclaredWithRegionalDoesNotFailTheDisassociation() {
        String tableName = stack.name();
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());
        stack.create(globalTableTemplate(tableName, """
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}]
                """, ""));
        ddb.updateTable(r -> r.tableName(tableName).disassociationProtectionEnabled(false));

        stack.update(globalTableTemplate(tableName, UNPROTECTED_REGIONAL, ""), "UPDATE_COMPLETE");
        assertRegional(ddb, tableName);
    }

    @Test
    void aRollbackCannotUndoTheDisassociation() {
        String tableName = stack.name();
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());
        stack.create(globalTableTemplate(tableName, twoReplicas("false"), ""));

        stack.update(globalTableTemplate(tableName, UNPROTECTED_REGIONAL, CfnStackWaits.failingResourceAfter("Orders")),
                "UPDATE_ROLLBACK_FAILED");
        assertRegional(ddb, tableName);

        CfnStackWaits.continueUpdateRollback(tableName, null, "Orders");
        CfnStackWaits.awaitStatus(tableName, "UPDATE_ROLLBACK_COMPLETE");
        stack.update(globalTableTemplate(tableName, UNPROTECTED_REGIONAL, ""), "UPDATE_COMPLETE");
        assertRegional(ddb, tableName);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "Replicas": [{"Region": "us-east-1", "DisassociationProtectionEnabled": false}] | Service returned error code InternalFailure (Service: DynamoDb, Status Code: 500)
            "TableType": "Regional", "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}] | TableType Regional cannot be used with replicas in other Regions
            "TableType": "X", "Replicas": [{"Region": "us-east-1"}] | Model validation failed (#/TableType: X is not a valid enum value)
            "MultiRegionConsistency": "X", "Replicas": [{"Region": "us-east-1"}] | Model validation failed (#/MultiRegionConsistency: X is not a valid enum value)
            "GlobalTableWitnesses": [], "Replicas": [{"Region": "us-east-1"}] | Model validation failed (#/GlobalTableWitnesses: expected minimum item count: 1, found: 0)
            "GlobalTableWitnesses": [{"Region": "us-east-2"}, {"Region": "us-west-2"}], "Replicas": [{"Region": "us-east-1"}] | Model validation failed (#/GlobalTableWitnesses: expected maximum item count: 1, found: 2)
            "GlobalTableWitnesses": [{"Region": "us-east-2"}], "Replicas": [{"Region": "us-east-1"}] | Witnesses are not supported for global tables with MultiRegionConsistency set to EVENTUAL
            "MultiRegionConsistency": "EVENTUAL", "Replicas": [{"Region": "us-east-1"}] | You cannot specify the MultiRegionConsistency property for a GlobalTable resource with only one region
            "MultiRegionConsistency": "STRONG", "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}] | Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.
            "MultiRegionConsistency": ["STRONG"], "Replicas": [{"Region": "us-east-1"}] | Property [MultiRegionConsistency] expected type: String, found: JSONArray
            "GlobalTableWitnesses": ["us-east-2"], "Replicas": [{"Region": "us-east-1"}] | Property [0] expected type: JSONObject, found: String
            "GlobalTableWitnesses": [{"Region": ["us-east-2"]}], "Replicas": [{"Region": "us-east-1"}] | Property [Region] expected type: String, found: JSONArray
            "GlobalTableWitnesses": [{}], "Replicas": [{"Region": "us-east-1"}] | Witnesses are not supported for global tables with MultiRegionConsistency set to EVENTUAL
            "MultiRegionConsistency": "STRONG", "GlobalTableWitnesses": [{}], "Replicas": [{"Region": "us-east-1"}, {"Region": "us-east-2"}] | 1 validation error detected: Value null at 'globalTableWitnessUpdates.1.member.create.regionName' failed to satisfy constraint: Member must not be null
            """)
    void anInvalidGlobalTableSettingLeavesNoTable(String properties, String reason) {
        String tableName = stack.name();
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());

        stack.create(globalTableTemplate(tableName, properties, ""), "ROLLBACK_COMPLETE");

        assertEquals(reason, CfnStackWaits.failedResourceReason(tableName));
        assertThrows(ResourceNotFoundException.class, () -> ddb.describeTable(r -> r.tableName(tableName)));
    }

    @Test
    void stronglyConsistentGlobalTableChangesAsAWholeAndRollsBack() {
        String tableName = stack.name();
        String oneReplica = """
                "Replicas": [{"Region": "us-east-1"}]
                """;
        String withWitness = """
                "MultiRegionConsistency": "STRONG",
                "GlobalTableWitnesses": [{"Region": "us-west-2"}],
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-east-2"}]
                """;
        String failingResource = CfnStackWaits.failingResourceAfter("Orders");
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());
        stack.create(globalTableTemplate(tableName, oneReplica, ""));

        stack.update(globalTableTemplate(tableName, withWitness, failingResource), "UPDATE_ROLLBACK_COMPLETE");
        assertRegional(ddb, tableName);

        stack.update(globalTableTemplate(tableName, withWitness, ""), "UPDATE_COMPLETE");
        assertStrongWithWitness(ddb, tableName);

        stack.update(globalTableTemplate(tableName, """
                "MultiRegionConsistency": "STRONG",
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-east-2"}, {"Region": "us-west-2"}]
                """, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertStrongWithWitness(ddb, tableName);

        stack.update(globalTableTemplate(tableName, """
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-east-2"}]
                """, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertStrongWithWitness(ddb, tableName);

        stack.update(globalTableTemplate(tableName, oneReplica, failingResource), "UPDATE_ROLLBACK_COMPLETE");
        assertStrongWithWitness(ddb, tableName);

        stack.update(globalTableTemplate(tableName, oneReplica, ""), "UPDATE_COMPLETE");
        assertRegional(ddb, tableName);
    }

    @Test
    void oneUpdateRemovesAStrongGroupAndTurnsTimeToLiveOn() {
        String tableName = stack.name();
        String strong = """
                "MultiRegionConsistency": "STRONG",
                "GlobalTableWitnesses": [{"Region": "us-west-2"}],
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-east-2"}]
                """;
        String regionalWithTtl = """
                "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": true},
                "Replicas": [{"Region": "us-east-1"}]
                """;
        String failingResource = CfnStackWaits.failingResourceAfter("Orders");
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());
        stack.create(globalTableTemplate(tableName, strong, ""));

        stack.update(globalTableTemplate(tableName, regionalWithTtl, failingResource), "UPDATE_ROLLBACK_COMPLETE");
        assertStrongWithWitness(ddb, tableName);
        assertFalse(hasTimeToLive(ddb, tableName));

        stack.update(globalTableTemplate(tableName, regionalWithTtl, ""), "UPDATE_COMPLETE");
        assertRegional(ddb, tableName);
        assertTrue(hasTimeToLive(ddb, tableName));

        stack.update(globalTableTemplate(tableName, strong, failingResource), "UPDATE_ROLLBACK_COMPLETE");
        assertRegional(ddb, tableName);
        assertTrue(hasTimeToLive(ddb, tableName));
    }

    private static boolean hasTimeToLive(DynamoDbClient ddb, String tableName) {
        return ddb.describeTimeToLive(r -> r.tableName(tableName)).timeToLiveDescription()
                .timeToLiveStatus() == TimeToLiveStatus.ENABLED;
    }

    @Test
    void stronglyConsistentGlobalTableTakesThreeReplicasWithoutAWitness() {
        String tableName = stack.name();
        DynamoDbClient ddb = stack.client(DynamoDbClient.builder());

        stack.create(globalTableTemplate(tableName, """
                "MultiRegionConsistency": "STRONG",
                "Replicas": [{"Region": "us-east-1"}, {"Region": "us-east-2"}, {"Region": "us-west-2"}]
                """, ""));

        TableDescription table = ddb.describeTable(r -> r.tableName(tableName)).table();
        assertEquals(MultiRegionConsistency.STRONG, table.multiRegionConsistency());
        assertEquals(3, table.replicas().size());
        assertFalse(table.hasGlobalTableWitnesses());
    }

    private static void assertStrongWithWitness(DynamoDbClient ddb, String tableName) {
        TableDescription table = ddb.describeTable(r -> r.tableName(tableName)).table();
        assertEquals(MultiRegionConsistency.STRONG, table.multiRegionConsistency());
        assertEquals(Set.of("us-east-1", "us-east-2"),
                table.replicas().stream().map(ReplicaDescription::regionName).collect(Collectors.toSet()));
        assertEquals("us-west-2", table.globalTableWitnesses().getFirst().regionName());
    }

    private static String twoReplicas(String localProtection) {
        return """
                "Replicas": [
                  {"Region": "us-east-1", "DisassociationProtectionEnabled": %s},
                  {"Region": "us-west-2"}
                ]
                """.formatted(localProtection);
    }

    private static void assertProtection(DynamoDbClient ddb, String tableName, boolean enabled) {
        TableDescription table = ddb.describeTable(r -> r.tableName(tableName)).table();
        assertEquals(2, table.replicas().size());
        assertEquals(enabled, table.disassociationProtectionEnabled());
    }

    private static void assertRegional(DynamoDbClient ddb, String tableName) {
        TableDescription table = ddb.describeTable(r -> r.tableName(tableName)).table();
        assertFalse(table.hasReplicas());
        assertNull(table.globalTableVersion());
        assertNull(table.disassociationProtectionEnabled());
    }

    private static String globalTableTemplate(String tableName, String mutableProperties, String extraResource) {
        return """
                {
                  "Resources": {
                    "Orders": {
                      "Type": "AWS::DynamoDB::GlobalTable",
                      "Properties": {
                        "TableName": "%s",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST",
                        "StreamSpecification": {"StreamViewType": "NEW_AND_OLD_IMAGES"},
                        %s
                      }
                    }%s
                  }
                }
                """.formatted(tableName, mutableProperties, extraResource);
    }

    private static void assertGlobalTableState(DynamoDbClient ddb, String tableName, String expectedStreamArn,
                                               Set<String> expectedReplicas, String expectedTtlStatus,
                                               String expectedTtlAttr, String expectedPitrStatus,
                                               Integer expectedPitrDays) {
        TableDescription table = ddb.describeTable(r -> r.tableName(tableName)).table();
        assertEquals(expectedStreamArn, table.latestStreamArn());
        assertEquals("NEW_AND_OLD_IMAGES", table.streamSpecification().streamViewTypeAsString());
        Set<String> actualReplicas = table.replicas().stream()
                .map(ReplicaDescription::regionName)
                .collect(Collectors.toSet());
        assertEquals(expectedReplicas, actualReplicas);

        TimeToLiveDescription ttl = ddb.describeTimeToLive(r -> r.tableName(tableName)).timeToLiveDescription();
        assertEquals(expectedTtlStatus, ttl.timeToLiveStatusAsString());
        assertEquals(expectedTtlAttr, ttl.attributeName());

        PointInTimeRecoveryDescription pitr = ddb.describeContinuousBackups(r -> r.tableName(tableName))
                .continuousBackupsDescription().pointInTimeRecoveryDescription();
        assertEquals(expectedPitrStatus, pitr.pointInTimeRecoveryStatusAsString());
        assertEquals(expectedPitrDays, pitr.recoveryPeriodInDays());
    }

    private void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when().post("/").then().statusCode(200);
    }

    private void assertStackStatus(String stackName, String status) {
        CfnStackWaits.awaitStatus(stackName, status, CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + status + "</StackStatus>"));
    }

    private void deleteStack(String stackName) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200);
    }

    private Response describeTable(String tableName) {
        return given()
            .contentType("application/x-amz-json-1.0")
            .header("Authorization", DDB_AUTH)
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .body("{\"TableName\":\"" + tableName + "\"}")
        .when().post("/").then().statusCode(200)
            .body("Table.TableName", equalTo(tableName))
            .extract().response();
    }
}
