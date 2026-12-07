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

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertAll;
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
        String alarmName = stackName + "-alarm";
        String template = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "Alarm": {
                      "Type": "AWS::CloudWatch::Alarm",
                      "Properties": {
                        "AlarmName": "%s",
                        "Namespace": "AWS/EC2",
                        "MetricName": "CPUUtilization",
                        "Statistic": "Average",
                        "Period": 300,
                        "EvaluationPeriods": 2,
                        "ComparisonOperator": "GreaterThanThreshold",
                        "Threshold": %d%s
                      }
                    }%s
                  }
                }
                """;

        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, template.formatted(alarmName, 10, "", ""), "CREATE_COMPLETE");
            String update = template.formatted(alarmName, 20, ",\n        \"AlarmDescription\": \"changed\"",
                    CfnStackWaits.failingResourceAfter("Alarm"));
            cfn.updateStack(request -> request.stackName(stackName).templateBody(update));
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName, CFN_AUTH);

            StackResourceDetail alarmResource = cfn.describeStackResource(request -> request
                    .stackName(stackName).logicalResourceId("Alarm")).stackResourceDetail();
            List<MetricAlarm> alarms = cloudWatch.describeAlarms(request -> request.alarmNames(alarmName)).metricAlarms();
            assertEquals(1, alarms.size());
            MetricAlarm alarm = alarms.getFirst();
            assertAll(
                    () -> assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason()),
                    () -> assertEquals(ResourceStatus.UPDATE_COMPLETE, alarmResource.resourceStatus(),
                            alarmResource.resourceStatusReason()),
                    () -> assertEquals(10.0, alarm.threshold()),
                    () -> assertNull(alarm.alarmDescription()));
        }
    }
}
