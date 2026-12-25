package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.cloudformation.SsmParameterTestSupport.parameterValue;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void aFailedUpdatePutsTheGlobalTableBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String tableName = "gt-rollback-table-" + suffix;
        String stackName = "gt-rollback-stack-" + suffix;
        String timeToLive = """
                "TimeToLiveSpecification": {"AttributeName": "expires", "Enabled": true},""";
        String recovery = """
                , "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true}""";
        try {
            CfnRequests.deploy("CreateStack", stackName,
                    rollbackTemplate(tableName, timeToLive, recovery, "us-west-2", ""), CFN_AUTH, "CREATE_COMPLETE");

            CfnRequests.deploy("UpdateStack", stackName,
                    rollbackTemplate(tableName, "", "", "eu-west-1", """
                            ,"Broken": {"Type": "AWS::SecretsManager::Secret", "DependsOn": "Orders",
                              "Properties": {"Name": "gt-rollback-%s", "SecretString": "explicit",
                                             "GenerateSecretString": {"PasswordLength": 32}}}""".formatted(suffix)),
                    CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");

            String request = "{\"TableName\":\"" + tableName + "\"}";
            ddb("DescribeTimeToLive", request).statusCode(200)
                .body("TimeToLiveDescription.TimeToLiveStatus", equalTo("ENABLED"))
                .body("TimeToLiveDescription.AttributeName", equalTo("expires"));
            ddb("DescribeContinuousBackups", request).statusCode(200)
                .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                        equalTo("ENABLED"));
            List<String> replicaRegions = describeTable(tableName).jsonPath().getList("Table.Replicas.RegionName");
            assertEquals(Set.of("us-east-1", "us-west-2"), Set.copyOf(replicaRegions));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    private static String rollbackTemplate(String tableName, String timeToLive, String recovery,
                                           String replicaRegion, String extraResource) {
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
                        %s
                        "Replicas": [{"Region": "us-east-1"%s}, {"Region": "%s"}]
                      }
                    }%s
                  }
                }
                """.formatted(tableName, timeToLive, recovery, replicaRegion, extraResource);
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
