package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.cloudwatch.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnTemplates.tags;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * End-to-end check that CloudFormation provisions an AWS::CloudWatch::Alarm for real (into
 * CloudWatchMetricsService) rather than stubbing it. Alarms are metadata (no container), so the
 * test is Docker-free. CloudWatch is the Query API (form-encoded request, XML response).
 */
@QuarkusTest
class CloudFormationCloudWatchAlarmIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String CW_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/monitoring/aws4_request";
    static final String ROLLBACK_TEMPLATE = """
            {"Resources": {
              "Queue": {"Type": "AWS::SQS::Queue"},
              "Alarm": {
                "Type": "AWS::CloudWatch::Alarm",
                "Properties": {
                  "AlarmName": "%s", "Namespace": "AWS/EC2", "MetricName": "CPUUtilization",
                  "Statistic": "Average", "Period": 300, "EvaluationPeriods": 2,
                  "ComparisonOperator": "GreaterThanThreshold", "Threshold": %d%s
                }
              }%s
            }}
            """;

    private final String stackName = "cfn-cw-alarm-stack-" + Long.toString(System.nanoTime(), 36);

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    @Test
    void createStackProvisionsAlarmVisibleToCloudWatch() {
        String alarmName = stackName + "-alarm";

        String template = """
                {
                  "Resources": {
                    "Alarm": {
                      "Type": "AWS::CloudWatch::Alarm",
                      "Properties": {
                        "AlarmName": "%s",
                        "Namespace": "AWS/EC2",
                        "MetricName": "CPUUtilization",
                        "Statistic": "Average",
                        "Period": 300,
                        "EvaluationPeriods": 2,
                        "Threshold": 80,
                        "ComparisonOperator": "GreaterThanThreshold"
                      }
                    }
                  },
                  "Outputs": {
                    "AlarmArn": {"Value": {"Fn::GetAtt": ["Alarm", "Arn"]}}
                  }
                }
                """.formatted(alarmName);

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

        // Stack completes and Fn::GetAtt(Alarm, Arn) resolves to the real alarm ARN.
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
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
            .body(containsString(":alarm:" + alarmName));

        // The alarm really exists in CloudWatch.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CW_AUTH)
            .formParam("Action", "DescribeAlarms")
            .formParam("AlarmNames.member.1", alarmName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(alarmName))
            .body(containsString("CPUUtilization"));
    }

    @Test
    void failedUpdateRestoresAlarmThresholdAndClearsAddedDescription() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            String original = ROLLBACK_TEMPLATE.formatted(stackName, 10, "", "");
            CfnStackWaits.createStack(cfn, stackName, original, "CREATE_COMPLETE");
            String update = ROLLBACK_TEMPLATE.formatted(stackName, 20, ", \"AlarmDescription\": \"changed\"",
                    CfnStackWaits.failingResourceAfter("Alarm"));
            CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE");

            StackResourceDetail alarmResource = cfn.describeStackResource(request -> request
                    .stackName(stackName).logicalResourceId("Alarm")).stackResourceDetail();
            assertEquals(ResourceStatus.UPDATE_COMPLETE, alarmResource.resourceStatus(), alarmResource.resourceStatusReason());
            MetricAlarm alarm = cloudWatch.describeAlarms(request -> request.alarmNames(stackName)).metricAlarms().getFirst();
            assertEquals(10.0, alarm.threshold());
            assertNull(alarm.alarmDescription());
        }
    }

    @Test
    void rejectedAlarmUpdateDoesNotRewriteAlarmDuringRollback() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            String original = ROLLBACK_TEMPLATE.formatted(stackName, 10, "", "");
            CfnStackWaits.createStack(cfn, stackName, original, "CREATE_COMPLETE");
            String update = ROLLBACK_TEMPLATE.formatted(stackName, 20, ", \"EvaluationInterval\": 10", "");
            CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE");

            MetricAlarm alarm = cloudWatch.describeAlarms(request -> request.alarmNames(stackName)).metricAlarms().getFirst();
            assertEquals(10.0, alarm.threshold());
            assertEquals(1, cloudWatch.describeAlarmHistory(request -> request.alarmName(stackName)
                    .historyItemType("ConfigurationUpdate")).alarmHistoryItems().size(),
                    "Only the alarm creation should appear in configuration history");
        }
    }

    @Test
    void tagsFollowTheTemplateAndKeepTheOnesAddedOutsideTheStack() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, tagged("team", "core", "stage", "dev"), "CREATE_COMPLETE");
            assertEquals(Map.of("team", "core", "stage", "dev"), alarmTags(cloudWatch));
            cloudWatch.tagResource(request -> request.resourceARN(alarmArn(cloudWatch))
                    .tags(tag -> tag.key("owner").value("ops")));

            CfnStackWaits.updateStack(cfn, stackName, tagged("team", "data", "tier", "1"), "UPDATE_COMPLETE");
            assertEquals(Map.of("team", "data", "tier", "1", "owner", "ops"), alarmTags(cloudWatch));

            CfnStackWaits.updateStack(cfn, stackName, ROLLBACK_TEMPLATE.formatted(stackName, 10, "", ""),
                    "UPDATE_COMPLETE");
            assertEquals(Map.of("owner", "ops"), alarmTags(cloudWatch));
        }
    }

    @Test
    void failedUpdateRestoresTheTags() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, tagged("team", "core", "stage", "dev"), "CREATE_COMPLETE");
            String update = ROLLBACK_TEMPLATE.formatted(stackName, 10, ", " + tags("team", "data", "added", "yes"),
                    CfnStackWaits.failingResourceAfter("Alarm"));

            CfnStackWaits.updateStack(cfn, stackName, update, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(Map.of("team", "core", "stage", "dev"), alarmTags(cloudWatch));
        }
    }

    private String tagged(String key, String value, String otherKey, String otherValue) {
        return ROLLBACK_TEMPLATE.formatted(stackName, 10, ", " + tags(key, value, otherKey, otherValue), "");
    }

    private String alarmArn(CloudWatchClient cloudWatch) {
        return cloudWatch.describeAlarms(request -> request.alarmNames(stackName)).metricAlarms().getFirst().alarmArn();
    }

    private Map<String, String> alarmTags(CloudWatchClient cloudWatch) {
        return cloudWatch.listTagsForResource(request -> request.resourceARN(alarmArn(cloudWatch))).tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
