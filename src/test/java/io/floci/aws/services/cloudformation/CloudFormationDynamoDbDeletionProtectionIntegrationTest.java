package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DeletionProtectionEnabled} on {@code AWS::DynamoDB::Table}: DescribeTable reports the value the
 * stack declares after create and after an update, a removed property turns protection off, and a
 * failed update puts the previous value back. A protected table outlives every delete the stack tries.
 */
@QuarkusTest
class CloudFormationDynamoDbDeletionProtectionIntegrationTest {

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Orders": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%s",
                    "BillingMode": "PAY_PER_REQUEST",
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}]%s
                  }
                }%s
              }
            }
            """;

    private static final String WITHOUT_THE_TABLE = """
            {"Resources": {"Kept": {"Type": "AWS::CloudFormation::WaitConditionHandle"}}}
            """;

    private static final String REFUSAL = "Resource cannot be deleted as it is currently protected against deletion. "
            + "Disable deletion protection first.";

    private static final String PROTECTED = ",\n\"DeletionProtectionEnabled\": %s";

    private CloudFormationClient cfn;
    private DynamoDbClient dynamoDb;
    private String suffix;
    private String stackName;
    private String tableName;

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        suffix = Long.toString(System.nanoTime(), 36);
        stackName = "cfn-ddb-protect-" + suffix;
        tableName = "protect-table-" + suffix;
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String table : stackTables()) {
                setProtection(table, false);
            }
            CfnStackWaits.deleteStack(cfn, stackName);
            for (String table : stackTables()) {
                dynamoDb.deleteTable(r -> r.tableName(table));
            }
        } finally {
            cfn.close();
            dynamoDb.close();
        }
    }

    @Test
    void createTurnsDeletionProtectionOn() {
        CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("true"), ""), "CREATE_COMPLETE");

        assertTrue(protectionEnabled());
    }

    @Test
    void aTableThatDeclaresNothingIsNotProtected() {
        CfnStackWaits.createStack(cfn, stackName, template("", ""), "CREATE_COMPLETE");

        assertFalse(protectionEnabled());
    }

    @Test
    void anUpdateTurnsProtectionOnAndRemovingThePropertyTurnsItOff() {
        CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("false"), ""), "CREATE_COMPLETE");
        assertFalse(protectionEnabled());

        CfnStackWaits.updateStack(cfn, stackName, template(PROTECTED.formatted("\"true\""), ""), "UPDATE_COMPLETE");
        assertTrue(protectionEnabled());

        CfnStackWaits.updateStack(cfn, stackName, template("", ""), "UPDATE_COMPLETE");
        assertFalse(protectionEnabled());
    }

    @Test
    void aFailedUpdatePutsThePreviousProtectionBack() {
        CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("false"), ""), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, stackName,
                template(PROTECTED.formatted("true"), CfnStackWaits.failingResourceAfter("Orders")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertFalse(protectionEnabled());
    }

    @Test
    void aValueThatIsNotABooleanFailsTheUpdateAndKeepsProtection() {
        CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("true"), ""), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, stackName, template(PROTECTED.formatted("\"yes\""), ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(protectionEnabled());
    }

    @Test
    void aStackDeleteFailsWhileTheTableIsProtectedAndSucceedsAfterwards() {
        stackName = CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("true"), ""),
                "CREATE_COMPLETE").stackId();
        dynamoDb.putItem(r -> r.tableName(tableName).item(Map.of("pk", AttributeValue.fromS("kept"))));

        cfn.deleteStack(r -> r.stackName(stackName));

        CfnStackWaits.awaitStatus(cfn, stackName, "DELETE_FAILED");
        assertEquals(List.of(REFUSAL), refusedDeletes(tableName));
        assertEquals(1, dynamoDb.scan(r -> r.tableName(tableName)).count());

        setProtection(tableName, false);
        CfnStackWaits.deleteStack(cfn, stackName);
        assertThrows(ResourceNotFoundException.class, () -> dynamoDb.describeTable(r -> r.tableName(tableName)));
    }

    @Test
    void anUpdateThatDropsAProtectedTableKeepsIt() {
        CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("true"), ""), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, stackName, WITHOUT_THE_TABLE, "UPDATE_COMPLETE");

        assertFalse(refusedDeletes(tableName).isEmpty());
        assertTrue(protectionEnabled());
    }

    @Test
    void anUpdateThatReplacesAProtectedTableKeepsTheOldOne() {
        String first = tableName;
        CfnStackWaits.createStack(cfn, stackName, template(PROTECTED.formatted("true"), ""), "CREATE_COMPLETE");

        tableName = first + "-2";
        CfnStackWaits.updateStack(cfn, stackName, template(PROTECTED.formatted("true"), ""), "UPDATE_COMPLETE");

        assertTrue(protectionEnabled());
        assertFalse(refusedDeletes(first).isEmpty());
        assertTrue(dynamoDb.describeTable(r -> r.tableName(first)).table().deletionProtectionEnabled());
    }

    @Test
    void aCreateRollbackCannotDeleteAProtectedTable() {
        CfnStackWaits.createStack(cfn, stackName,
                template(PROTECTED.formatted("true"), CfnStackWaits.failingResourceAfter("Orders")),
                "ROLLBACK_FAILED");

        assertEquals(List.of(REFUSAL), refusedDeletes(tableName));
        assertTrue(protectionEnabled());
    }

    private List<String> refusedDeletes(String physicalId) {
        return CfnStackWaits.resourceEvents(cfn, stackName, physicalId, ResourceStatus.DELETE_FAILED).stream()
                .map(StackEvent::resourceStatusReason)
                .toList();
    }

    /** What is left of this test's tables, among them one an update replaced and could not delete. */
    private List<String> stackTables() {
        return dynamoDb.listTables().tableNames().stream().filter(name -> name.contains(suffix)).toList();
    }

    private void setProtection(String table, boolean enabled) {
        dynamoDb.updateTable(r -> r.tableName(table).deletionProtectionEnabled(enabled));
    }

    private String template(String protection, String extraResources) {
        return TEMPLATE.formatted(tableName, protection, extraResources);
    }

    private boolean protectionEnabled() {
        return dynamoDb.describeTable(r -> r.tableName(tableName)).table().deletionProtectionEnabled();
    }
}
