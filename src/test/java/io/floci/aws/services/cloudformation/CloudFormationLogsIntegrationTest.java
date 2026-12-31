package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.LogsRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * End-to-end check that CloudFormation provisions an AWS::Logs::LogGroup for real (into
 * CloudWatchLogsService) rather than stubbing it. Log groups are metadata (no container), so the
 * test is Docker-free.
 */
@QuarkusTest
class CloudFormationLogsIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String LOGS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/logs/aws4_request";

    @Test
    void createStackProvisionsLogGroupVisibleToCloudWatchLogs() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/" + suffix;
        String stackName = "cfn-logs-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {
                        "LogGroupName": "%s",
                        "RetentionInDays": 7
                      }
                    }
                  },
                  "Outputs": {
                    "GroupArn": {"Value": {"Fn::GetAtt": ["LogGroup", "Arn"]}}
                  }
                }
                """.formatted(logGroupName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        // Stack completes and Fn::GetAtt(LogGroup, Arn) resolves to the log group ARN.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString("log-group:" + logGroupName + ":*"));

        // The log group really exists in CloudWatch Logs.
        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"" + logGroupName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(logGroupName));
    }

    @Test
    void updateStackReconcilesExistingLogGroupInsteadOfFailing() {
        // Regression for #1965: UpdateStack used to call CreateLogGroup unconditionally on every
        // update, so a stack whose log group was untouched between deploys rolled back with
        // "The specified log group already exists".
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/" + suffix;
        String stackName = "cfn-logs-update-stack-" + suffix;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(logGroupName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(logGroupName, 14))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("ROLLBACK")));

        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"" + logGroupName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("\"retentionInDays\":14"));
    }

    @Test
    void updateStackKeepsAutoGeneratedLogGroupNameAcrossUpdates() {
        // No explicit LogGroupName: the physical name must stay stable across updates (matching
        // CloudFormation's real behavior for auto-generated resource names), not get replaced with a
        // freshly generated random name on every no-op update.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-logs-autoname-stack-" + suffix;
        String templateNoRetention = """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {}
                    }
                  },
                  "Outputs": {
                    "GroupArn": {"Value": {"Fn::GetAtt": ["LogGroup", "Arn"]}}
                  }
                }
                """;
        String templateWithRetention = """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {
                        "RetentionInDays": 30
                      }
                    }
                  },
                  "Outputs": {
                    "GroupArn": {"Value": {"Fn::GetAtt": ["LogGroup", "Arn"]}}
                  }
                }
                """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", templateNoRetention)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        String beforeXml = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
        String arnBefore = XmlParser.extractPairs(beforeXml, "Outputs", "OutputKey", "OutputValue")
                .get("GroupArn");

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", templateWithRetention)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        String afterXml = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .extract().asString();
        String arnAfter = XmlParser.extractPairs(afterXml, "Outputs", "OutputKey", "OutputValue")
                .get("GroupArn");

        assertEquals(arnBefore, arnAfter);
    }

    @Test
    void updateStackReplacesLogGroupWhenNameChanges() {
        // LogGroupName isn't updatable in place on real AWS - changing it replaces the resource. The
        // old group must actually be gone afterward, not just abandoned.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-logs-rename-stack-" + suffix;
        String oldName = "/cfn/test/old-" + suffix;
        String newName = "/cfn/test/new-" + suffix;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(oldName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(newName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(containsString("log-group:" + newName + ":*"));

        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"" + oldName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString(oldName)));
    }

    @Test
    void updateStackRenameCollision_doesNotDeleteOldLogGroupBeforeVerifyingNewOneWorks() {
        // If the new name is already taken, CreateLogGroup for it fails and the update rolls back.
        // The old group must still be there afterward - deleting it before the new one is confirmed
        // creatable would mean rollback can't restore what was already destroyed.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-logs-collision-stack-" + suffix;
        String oldName = "/cfn/test/collision-old-" + suffix;
        String takenName = "/cfn/test/collision-taken-" + suffix;

        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.CreateLogGroup")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupName\":\"" + takenName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(oldName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(takenName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("UPDATE_ROLLBACK_COMPLETE"));

        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"" + oldName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(oldName));
    }

    @Test
    void renamedLogGroupSurvivesARolledBackUpdateAndTheReplacementIsRemoved() {
        // LogGroupName is "Update requires: Replacement": AWS creates the new group first and removes
        // the old one only in the cleanup phase after the whole update succeeds. When a later
        // resource fails, the rollback keeps the old group and deletes the new one.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-logs-rename-rollback-stack-" + suffix;
        String oldName = "/cfn/test/rb-old-" + suffix;
        String newName = "/cfn/test/rb-new-" + suffix;
        String failingTemplate = """
                {"Resources":{
                  "LogGroup":{"Type":"AWS::Logs::LogGroup","Properties":{"LogGroupName":"%s"}},
                  "ZFail":{"Type":"AWS::CloudFormation::Stack","DependsOn":"LogGroup","Properties":{}}
                }}
                """.formatted(newName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(oldName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", failingTemplate)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE", CFN_AUTH);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<PhysicalResourceId>" + oldName + "</PhysicalResourceId>"))
            .body(not(containsString(newName)));

        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"/cfn/test/rb-\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("\"logGroupName\":\"" + oldName + "\""))
            .body(not(containsString(newName)));
    }

    @Test
    void updateStackRemovingExplicitName_generatesFreshNameInsteadOfKeepingOld() {
        // Going from an explicit LogGroupName to none is a naming-mode change, which is itself a
        // replacement on real AWS - the group must get a freshly generated name, not silently keep
        // reconciling under the removed explicit name.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-logs-name-removed-stack-" + suffix;
        String explicitName = "/cfn/test/explicit-" + suffix;
        String templateNoName = """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {}
                    }
                  },
                  "Outputs": {
                    "GroupArn": {"Value": {"Fn::GetAtt": ["LogGroup", "Arn"]}}
                  }
                }
                """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", logGroupTemplate(explicitName, 7))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", templateNoName)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("log-group:" + explicitName + ":*")));

        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"" + explicitName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString(explicitName)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"STANDARD", "INFREQUENT_ACCESS", "DELIVERY"})
    void createStackGivesTheLogGroupTheClassItDeclares(String logGroupClass) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/class-" + suffix;
        String stackName = "cfn-logs-class-" + suffix;

        stackAction("CreateStack", stackName, classTemplate(logGroupName, logGroupClass, 7));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        assertEquals(logGroupClass, logGroup(logGroupName).get("logGroupClass"));
    }

    @Test
    void createStackWithoutAClassGivesTheLogGroupTheStandardOne() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/class-default-" + suffix;
        String stackName = "cfn-logs-class-default-" + suffix;

        stackAction("CreateStack", stackName, logGroupTemplate(logGroupName, 7));

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        assertEquals("STANDARD", logGroup(logGroupName).get("logGroupClass"));
    }

    @Test
    void createStackRefusesALogGroupClassOutsideTheEnum() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/class-invalid-" + suffix;
        String stackName = "cfn-logs-class-invalid-" + suffix;

        stackAction("CreateStack", stackName, classTemplate(logGroupName, "ARCHIVE", 7));

        CfnStackWaits.awaitStatus(stackName, "ROLLBACK_COMPLETE", CFN_AUTH);
        assertEquals(List.of(), logGroups(logGroupName));
    }

    @Test
    void updateStackKeepingTheClassReconcilesTheLogGroupInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/class-keep-" + suffix;
        String stackName = "cfn-logs-class-keep-" + suffix;
        stackAction("CreateStack", stackName, classTemplate(logGroupName, "INFREQUENT_ACCESS", 7));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);

        stackAction("UpdateStack", stackName, classTemplate(logGroupName, "INFREQUENT_ACCESS", 14));

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        Map<String, Object> group = logGroup(logGroupName);
        assertEquals("INFREQUENT_ACCESS", group.get("logGroupClass"));
        assertEquals(14, group.get("retentionInDays"));
    }

    @Test
    void updateStackChangingTheClassFailsBeforeTheLogGroupChanges() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/class-change-" + suffix;
        String stackName = "cfn-logs-class-change-" + suffix;
        stackAction("CreateStack", stackName, classTemplate(logGroupName, "STANDARD", 7));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);

        stackAction("UpdateStack", stackName, classTemplate(logGroupName, "INFREQUENT_ACCESS", 14));

        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE", CFN_AUTH);
        Map<String, Object> group = logGroup(logGroupName);
        assertEquals("STANDARD", group.get("logGroupClass"));
        assertEquals(7, group.get("retentionInDays"));
    }

    @Test
    void updateStackRenamingTheLogGroupCreatesTheNewOneWithItsClass() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String oldName = "/cfn/test/class-old-" + suffix;
        String newName = "/cfn/test/class-new-" + suffix;
        String stackName = "cfn-logs-class-rename-" + suffix;
        stackAction("CreateStack", stackName, classTemplate(oldName, "STANDARD", 7));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);

        stackAction("UpdateStack", stackName, classTemplate(newName, "INFREQUENT_ACCESS", 7));

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals("INFREQUENT_ACCESS", logGroup(newName).get("logGroupClass"));
        assertEquals(List.of(), logGroups(oldName));
    }

    @Test
    void kmsKeyIdIsCreatedChangedAndDroppedOnUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/test/kms-" + suffix;
        String stackName = "cfn-logs-kms-stack-" + suffix;
        String firstKey = "arn:aws:kms:us-east-1:000000000000:key/11111111-1111-1111-1111-111111111111";
        String secondKey = "arn:aws:kms:us-east-1:000000000000:key/22222222-2222-2222-2222-222222222222";

        stackAction("CreateStack", stackName, kmsTemplate(logGroupName, firstKey));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        assertEquals(firstKey, logGroup(logGroupName).get("kmsKeyId"));

        stackAction("UpdateStack", stackName, kmsTemplate(logGroupName, secondKey));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals(secondKey, logGroup(logGroupName).get("kmsKeyId"));

        stackAction("UpdateStack", stackName, logGroupTemplate(logGroupName, 7));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        assertNull(logGroup(logGroupName).get("kmsKeyId"));
    }

    @Test
    void deletionProtectionIsCreatedChangedAndDroppedOnUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/protected-" + suffix;
        String stackName = "cfn-logs-protection-" + suffix;
        String enabled = logGroupTemplate(logGroupName, 7, ", \"DeletionProtectionEnabled\": true");
        String disabled = logGroupTemplate(logGroupName, 7, ", \"DeletionProtectionEnabled\": \"false\"");

        stackAction("CreateStack", stackName, enabled);
        try {
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
            assertEquals(true, logGroup(logGroupName).get("deletionProtectionEnabled"));

            updateAndExpectProtection(stackName, disabled, logGroupName, false);
            updateAndExpectProtection(stackName, enabled, logGroupName, true);
            updateAndExpectProtection(stackName, logGroupTemplate(logGroupName, 7, ""), logGroupName, false);
        } finally {
            turnProtectionOff(logGroupName);
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void aFailedUpdatePutsTheLogGroupBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String logGroupName = "/cfn/restored-" + suffix;
        String stackName = "cfn-logs-restored-" + suffix;
        String firstKey = "arn:aws:kms:us-east-1:000000000000:key/11111111-1111-1111-1111-111111111111";
        String secondKey = "arn:aws:kms:us-east-1:000000000000:key/22222222-2222-2222-2222-222222222222";

        stackAction("CreateStack", stackName,
                everyValueTemplate(logGroupName, 7, firstKey, true, "before", ""));
        try {
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);

            stackAction("UpdateStack", stackName,
                    everyValueTemplate(logGroupName, 14, secondKey, false, "after",
                            CfnStackWaits.failingResourceAfter("LogGroup")));

            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE", CFN_AUTH);
            Map<String, Object> group = logGroup(logGroupName);
            assertEquals(7, group.get("retentionInDays"));
            assertEquals(firstKey, group.get("kmsKeyId"));
            assertEquals(true, group.get("deletionProtectionEnabled"));
            assertEquals(Map.of("before", "1"), LogsRequests.logs("ListTagsLogGroup",
                    Map.of("logGroupName", logGroupName)).jsonPath().getMap("tags"));
        } finally {
            turnProtectionOff(logGroupName);
            CfnStackWaits.deleteStack(stackName);
        }
    }

    /** Lets the stack be deleted when the test failed while its group was protected. */
    private static void turnProtectionOff(String logGroupName) {
        LogsRequests.logs("PutLogGroupDeletionProtection",
                Map.of("logGroupIdentifier", logGroupName, "deletionProtectionEnabled", false));
    }

    private static void updateAndExpectProtection(String stackName, String template, String logGroupName,
                                                  boolean expected) {
        stackAction("UpdateStack", stackName, template);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals(expected, logGroup(logGroupName).get("deletionProtectionEnabled"));
    }

    private static String everyValueTemplate(String logGroupName, int retentionInDays, String kmsKeyId,
                                             boolean protection, String tagKey, String laterResource) {
        return """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {
                        "LogGroupName": "%s",
                        "RetentionInDays": %d,
                        "KmsKeyId": "%s",
                        "DeletionProtectionEnabled": %s,
                        "Tags": [{"Key": "%s", "Value": "1"}]
                      }
                    }%s
                  }
                }
                """.formatted(logGroupName, retentionInDays, kmsKeyId, protection, tagKey, laterResource);
    }

    private static String kmsTemplate(String logGroupName, String kmsKeyId) {
        return logGroupTemplate(logGroupName, 7, ", \"KmsKeyId\": \"" + kmsKeyId + "\"");
    }

    private static void stackAction(String action, String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static List<String> logGroups(String logGroupName) {
        return describeLogGroups(logGroupName).getList("logGroups.findAll { it.logGroupName == '"
                + logGroupName + "' }.logGroupName", String.class);
    }

    private static Map<String, Object> logGroup(String logGroupName) {
        return describeLogGroups(logGroupName).getMap("logGroups.find { it.logGroupName == '"
                + logGroupName + "' }");
    }

    private static JsonPath describeLogGroups(String logGroupName) {
        return given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
            .contentType("application/x-amz-json-1.1")
            .body("{\"logGroupNamePrefix\":\"" + logGroupName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath();
    }

    private static String classTemplate(String logGroupName, String logGroupClass, int retentionInDays) {
        return """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {
                        "LogGroupName": "%s",
                        "LogGroupClass": "%s",
                        "RetentionInDays": %d
                      }
                    }
                  }
                }
                """.formatted(logGroupName, logGroupClass, retentionInDays);
    }

    private static String logGroupTemplate(String logGroupName, int retentionInDays) {
        return logGroupTemplate(logGroupName, retentionInDays, "");
    }

    private static String logGroupTemplate(String logGroupName, int retentionInDays, String extraProperties) {
        return """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {
                        "LogGroupName": "%s",
                        "RetentionInDays": %d%s
                      }
                    }
                  },
                  "Outputs": {
                    "GroupArn": {"Value": {"Fn::GetAtt": ["LogGroup", "Arn"]}}
                  }
                }
                """.formatted(logGroupName, retentionInDays, extraProperties);
    }
}
