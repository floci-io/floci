package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Point-in-time recovery declared on {@code AWS::DynamoDB::Table} and, per replica, on
 * {@code AWS::DynamoDB::GlobalTable} is what DescribeContinuousBackups reports after the stack.
 */
@QuarkusTest
class CloudFormationDynamoDbPointInTimeRecoveryIntegrationTest {

    private final List<String> stacks = new ArrayList<>();

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    private static final String TABLE_TEMPLATE = """
            {
              "Resources": {
                "Orders": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "BillingMode": "PAY_PER_REQUEST"%s
                  }
                }%s
              }
            }
            """;

    /** A resource that fails after the table, so the update that changed the table rolls back. */
    private static final String FAILING_RESOURCE = """
            ,
                "BadSecret": {
                  "Type": "AWS::SecretsManager::Secret",
                  "DependsOn": "Orders",
                  "Properties": {
                    "Name": "pitr-rollback-%s",
                    "SecretString": "explicit",
                    "GenerateSecretString": {"PasswordLength": 32}
                  }
                }""";

    private static final String GLOBAL_TABLE_TEMPLATE = """
            {
              "Resources": {
                "Orders": {
                  "Type": "AWS::DynamoDB::GlobalTable",
                  "Properties": {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "Replicas": [{"Region": "us-east-1"%s}]
                  }
                }%s
              }
            }
            """;

    private static final String ENABLED =
            ",\n\"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}";
    private static final String ENABLED_FOR_TEN_DAYS =
            ",\n\"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true,"
                    + " \"RecoveryPeriodInDays\": 10}";
    private static final String DISABLED =
            ",\n\"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": false}";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void tableCreateEnablesRecoveryAndAnUpdateDisablesIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-" + suffix;
        String table = "pitr-table-" + suffix;

        cloudFormation(stack, "CreateStack", TABLE_TEMPLATE.formatted(table, ENABLED_FOR_TEN_DAYS, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"))
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.RecoveryPeriodInDays",
                    equalTo(10));

        cloudFormation(stack, "UpdateStack", TABLE_TEMPLATE.formatted(table, DISABLED, ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("DISABLED"));
    }

    @Test
    void removingTheBlockDisablesRecovery() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-rm-" + suffix;
        String table = "pitr-rm-table-" + suffix;

        cloudFormation(stack, "CreateStack", TABLE_TEMPLATE.formatted(table, ENABLED, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        cloudFormation(stack, "UpdateStack", TABLE_TEMPLATE.formatted(table, "", ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("DISABLED"));
    }

    @Test
    void anUpdateThatFailsOnALaterResourceRestoresRecoveryAndItsPeriod() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-rb-" + suffix;
        String table = "pitr-rb-table-" + suffix;

        cloudFormation(stack, "CreateStack", TABLE_TEMPLATE.formatted(table, ENABLED_FOR_TEN_DAYS, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        cloudFormation(stack, "UpdateStack",
                TABLE_TEMPLATE.formatted(table, DISABLED, FAILING_RESOURCE.formatted(suffix)));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"))
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.RecoveryPeriodInDays",
                    equalTo(10));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "true|99|less than or equal to 35",
        "false|10|Cannot specify RecoveryPeriodInDays when disabling point-in-time recovery",
    })
    void anInvalidRecoveryPeriodFailsTheStackWithTheServiceMessage(boolean enabled, int days, String message) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-bad-" + suffix;
        String table = "pitr-bad-table-" + suffix;
        String spec = ",\n\"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": " + enabled
                + ", \"RecoveryPeriodInDays\": " + days + "}";

        cloudFormation(stack, "CreateStack", TABLE_TEMPLATE.formatted(table, spec, ""));
        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200)
            .body(containsString(message));
    }

    @Test
    void globalTableEnablesRecoveryFromTheReplicaInTheStacksRegion() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-gt-" + suffix;
        String table = "pitr-gt-table-" + suffix;

        cloudFormation(stack, "CreateStack", GLOBAL_TABLE_TEMPLATE.formatted(table, ENABLED, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"));
    }

    @Test
    void aGlobalTableUpdateThatFailsOnALaterResourceRestoresRecovery() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-gt-rb-" + suffix;
        String table = "pitr-gt-rb-table-" + suffix;

        cloudFormation(stack, "CreateStack", GLOBAL_TABLE_TEMPLATE.formatted(table, ENABLED, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        cloudFormation(stack, "UpdateStack",
                GLOBAL_TABLE_TEMPLATE.formatted(table, DISABLED, FAILING_RESOURCE.formatted(suffix)));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"));
    }

    @Test
    void removingTheGlobalTableReplicaBlockDisablesRecovery() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-gt-rm-" + suffix;
        String table = "pitr-gt-rm-table-" + suffix;

        cloudFormation(stack, "CreateStack", GLOBAL_TABLE_TEMPLATE.formatted(table, ENABLED, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        cloudFormation(stack, "UpdateStack", GLOBAL_TABLE_TEMPLATE.formatted(table, "", ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("DISABLED"));
    }

    @Test
    void aGlobalTableUpdateThatFailsOnALaterResourceRestoresItsReplicaRegions() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-replica-rb-" + suffix;
        String table = "replica-rb-table-" + suffix;

        cloudFormation(stack, "CreateStack", GLOBAL_TABLE_TEMPLATE.formatted(table, "", ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        cloudFormation(stack, "UpdateStack", GLOBAL_TABLE_TEMPLATE.formatted(table, "}, {\"Region\": \"eu-west-1\"",
                FAILING_RESOURCE.formatted(suffix)));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeTable(table)
            .body("Table.Replicas.RegionName", not(hasItem("eu-west-1")));
    }

    @Test
    void aReplicaBlockOmittedByNoValueInThePreviousTemplateLeavesRecoveryAlone() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-nv-" + suffix;
        String table = "pitr-nv-table-" + suffix;
        String omitted = ",\n\"PointInTimeRecoverySpecification\": "
                + "{\"Fn::If\": [\"Never\", {\"PointInTimeRecoveryEnabled\": true}, {\"Ref\": \"AWS::NoValue\"}]}";
        String conditions = "\"Conditions\": {\"Never\": {\"Fn::Equals\": [\"a\", \"b\"]}},\n";

        cloudFormation(stack, "CreateStack",
                GLOBAL_TABLE_TEMPLATE.replace("\"Resources\"", conditions + "\"Resources\"").formatted(table, omitted, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        ddb("UpdateContinuousBackups", "{\"TableName\": \"" + table + "\","
                + " \"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}}").statusCode(200);

        cloudFormation(stack, "UpdateStack",
                GLOBAL_TABLE_TEMPLATE.replace("\"Resources\"", conditions + "\"Resources\"")
                        .replace("\"BillingMode\": \"PAY_PER_REQUEST\",",
                                "\"BillingMode\": \"PAY_PER_REQUEST\", \"Tags\": [{\"Key\": \"k\", \"Value\": \"v\"}],")
                        .formatted(table, omitted, ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        describeContinuousBackups(table)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"));
    }

    @AfterEach
    void deleteStacks() {
        stacks.forEach(this::deleteStack);
        stacks.clear();
    }

    private void cloudFormation(String stack, String action, String template) {
        if ("CreateStack".equals(action)) {
            stacks.add(stack);
        }
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack)
            .formParam("TemplateBody", template)
        .when().post("/").then().statusCode(200);
    }

    private void deleteStack(String stack) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack, CFN_AUTH);
    }

    private ValidatableResponse describeTable(String table) {
        return ddb("DescribeTable", "{\"TableName\": \"" + table + "\"}").statusCode(200);
    }

    private ValidatableResponse describeContinuousBackups(String table) {
        return ddb("DescribeContinuousBackups", "{\"TableName\": \"" + table + "\"}").statusCode(200);
    }
}
