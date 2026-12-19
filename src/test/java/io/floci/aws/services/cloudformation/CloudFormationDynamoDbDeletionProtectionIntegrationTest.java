package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DeletionProtectionEnabled} on {@code AWS::DynamoDB::Table}: DescribeTable reports the value the
 * stack declares after create and after an update, a removed property turns protection off, and a
 * failed update puts the previous value back.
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

    private static final String PROTECTED = ",\n\"DeletionProtectionEnabled\": %s";

    private CloudFormationClient cfn;
    private DynamoDbClient dynamoDb;
    private String stackName;
    private String tableName;

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        String suffix = Long.toString(System.nanoTime(), 36);
        stackName = "cfn-ddb-protect-" + suffix;
        tableName = "protect-table-" + suffix;
    }

    @AfterEach
    void cleanUp() {
        try {
            CfnStackWaits.deleteStack(cfn, stackName);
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

    private String template(String protection, String extraResources) {
        return TEMPLATE.formatted(tableName, protection, extraResources);
    }

    private boolean protectionEnabled() {
        return dynamoDb.describeTable(r -> r.tableName(tableName)).table().deletionProtectionEnabled();
    }
}
