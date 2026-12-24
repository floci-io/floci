package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * {@code PointInTimeRecoverySpecification} on {@code AWS::DynamoDB::Table} and on the replica of an
 * {@code AWS::DynamoDB::GlobalTable} in the stack's region: DescribeContinuousBackups reports what
 * the stack declares, after create, after the block is removed and after a failed update.
 */
@QuarkusTest
class CloudFormationDynamoDbPointInTimeRecoveryIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    private static final String TEMPLATE = """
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

    /** Declares the recovery block only while the {@code Recovery} parameter is {@code on}. */
    private static final String CONDITIONAL_TEMPLATE = """
            {
              "Parameters": {"Recovery": {"Type": "String"}},
              "Conditions": {"Recovers": {"Fn::Equals": [{"Ref": "Recovery"}, "on"]}},
              "Resources": {
                "Orders": {
                  "Type": "AWS::DynamoDB::Table",
                  "Properties": {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "PointInTimeRecoverySpecification": {"Fn::If": ["Recovers",
                      {"PointInTimeRecoveryEnabled": true}, {"Ref": "AWS::NoValue"}]}
                  }
                }
              }
            }
            """;

    private static final String GLOBAL_TEMPLATE = """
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
                }
              }
            }
            """;

    private static final String RECOVERY_PERIOD =
            "ContinuousBackupsDescription.PointInTimeRecoveryDescription.RecoveryPeriodInDays";

    private static final String RECOVERY_ENABLED = ",\n\"PointInTimeRecoverySpecification\":"
            + " {\"PointInTimeRecoveryEnabled\": true, \"RecoveryPeriodInDays\": 7}";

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

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createEnablesRecoveryAndRemovingTheBlockDisablesIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-" + suffix;
        String table = "pitr-table-" + suffix;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, RECOVERY_ENABLED, ""), "CREATE_COMPLETE");
            describeRecovery(table, "ENABLED").body(RECOVERY_PERIOD, equalTo(7));

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, "", ""), "UPDATE_COMPLETE");
            describeRecovery(table, "DISABLED");
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void aBlockRemovedByAConditionDisablesRecovery() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-cond-" + suffix;
        String table = "pitr-cond-table-" + suffix;
        String template = CONDITIONAL_TEMPLATE.formatted(table);
        try {
            conditional("CreateStack", stack, template, "on", "CREATE_COMPLETE");
            describeRecovery(table, "ENABLED");

            conditional("UpdateStack", stack, template, "off", "UPDATE_COMPLETE");
            describeRecovery(table, "DISABLED");
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void aFailedUpdatePutsRecoveryBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-rb-" + suffix;
        String table = "pitr-rb-table-" + suffix;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, RECOVERY_ENABLED, ""), "CREATE_COMPLETE");

            deploy("UpdateStack", stack, TEMPLATE.formatted(table, "", FAILING_RESOURCE.formatted(suffix)),
                    "UPDATE_ROLLBACK_COMPLETE");
            describeRecovery(table, "ENABLED").body(RECOVERY_PERIOD, equalTo(7));
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"PointInTimeRecoveryEnabled": "maybe"} | Value of property PointInTimeRecoveryEnabled must be a boolean.
            {"PointInTimeRecoveryEnabled": []} | [PointInTimeRecoveryEnabled] expected type: Boolean, found: JSONArray
            {"PointInTimeRecoveryEnabled": true, "RecoveryPeriodInDays": []} | [RecoveryPeriodInDays] expected type: Integer, found: JSONArray
            {"PointInTimeRecoveryEnabled": true, "RecoveryPeriodInDays": {}} | [RecoveryPeriodInDays] expected type: Integer, found: JSONObject
            {"PointInTimeRecoveryEnabled": true, "RecoveryPeriodInDays": ""} | Value of property RecoveryPeriodInDays must be an integer.
            {"PointInTimeRecoveryEnabled": true, "RecoveryPeriodInDays": 36} | RecoveryPeriodInDays: 36 is not between 1 and 35
            """)
    void anUpdateWithAMalformedBlockFailsWithItsReasonAndKeepsRecovery(String block, String reason) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-nb-" + suffix;
        String table = "pitr-nb-table-" + suffix;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, RECOVERY_ENABLED, ""), "CREATE_COMPLETE");

            deploy("UpdateStack", stack, TEMPLATE.formatted(table,
                    ",\n\"PointInTimeRecoverySpecification\": " + block, ""), "UPDATE_ROLLBACK_COMPLETE");
            CfnRequests.cfn("DescribeStackEvents", stack)
                .header("Authorization", CFN_AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString(reason));
            describeRecovery(table, "ENABLED").body(RECOVERY_PERIOD, equalTo(7));
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void recoverySetOutsideAStackThatNeverDeclaredItSurvivesAnUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-oob-" + suffix;
        String table = "pitr-oob-table-" + suffix;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table, "", ""), "CREATE_COMPLETE");
            ddb("UpdateContinuousBackups", "{\"TableName\": \"" + table + "\","
                    + " \"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}}")
                .statusCode(200);

            deploy("UpdateStack", stack, TEMPLATE.formatted(table,
                    ",\n\"Tags\": [{\"Key\": \"env\", \"Value\": \"prod\"}]", ""), "UPDATE_COMPLETE");
            describeRecovery(table, "ENABLED");
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void aGlobalTableTakesRecoveryFromTheReplicaInTheStackRegion() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-global-" + suffix;
        String table = "pitr-global-table-" + suffix;
        try {
            deploy("CreateStack", stack, GLOBAL_TEMPLATE.formatted(table, RECOVERY_ENABLED), "CREATE_COMPLETE");
            describeRecovery(table, "ENABLED").body(RECOVERY_PERIOD, equalTo(7));

            deploy("UpdateStack", stack, GLOBAL_TEMPLATE.formatted(table, ""), "UPDATE_COMPLETE");
            describeRecovery(table, "DISABLED");
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    @Test
    void aPeriodOnDisabledRecoveryFailsTheCreateAndLeavesNoTable() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-ddb-pitr-bad-" + suffix;
        String table = "pitr-bad-table-" + suffix;
        try {
            deploy("CreateStack", stack, TEMPLATE.formatted(table,
                    ",\n\"PointInTimeRecoverySpecification\":"
                            + " {\"PointInTimeRecoveryEnabled\": false, \"RecoveryPeriodInDays\": 7}", ""),
                    "ROLLBACK_COMPLETE");
            ddb("DescribeTable", "{\"TableName\": \"" + table + "\"}")
                .statusCode(400)
                .body("__type", containsString("ResourceNotFoundException"));
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
        }
    }

    private static ValidatableResponse describeRecovery(String table, String status) {
        return ddb("DescribeContinuousBackups", "{\"TableName\": \"" + table + "\"}")
            .statusCode(200)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo(status));
    }

    private static void deploy(String action, String stack, String template, String expectedStatus) {
        CfnRequests.deploy(action, stack, template, CFN_AUTH, expectedStatus);
    }

    private static void conditional(String action, String stack, String template, String recovery,
                                    String expectedStatus) {
        CfnRequests.cfn(action, stack)
            .header("Authorization", CFN_AUTH)
            .formParam("TemplateBody", template)
            .formParam("Parameters.member.1.ParameterKey", "Recovery")
            .formParam("Parameters.member.1.ParameterValue", recovery)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStatus(stack, expectedStatus, CFN_AUTH);
    }
}
