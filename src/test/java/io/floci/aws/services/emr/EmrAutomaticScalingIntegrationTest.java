package io.floci.aws.services.emr;

import io.floci.aws.services.cloudwatch.metrics.AlarmEvaluator;
import io.floci.aws.services.cloudwatch.metrics.AlarmEvaluatorTestAccess;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An instance group's automatic scaling policy over the wire: the cluster that has it gets the scalable target, the
 * step scaling policy and the CloudWatch alarm AWS's EMR sets up for each rule, a metric that breaches the rule's
 * threshold grows the group up to the policy's maximum, and the cluster's end takes all three down again.
 */
@QuarkusTest
class EmrAutomaticScalingIntegrationTest {

    private static final String NAMESPACE = "EmrAutomaticScalingIntegrationTest";

    @Inject
    AlarmEvaluator alarmEvaluator;

    @Inject
    EmrService emrService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBreachingMetricGrowsTheGroupToItsPolicysMaximum() {
        String clusterId = emr("RunJobFlow", """
                {"Name":"automatic-scaling","ReleaseLabel":"emr-7.5.0","AutoScalingRole":"EMR_AutoScaling_DefaultRole",
                 "Instances":{"KeepJobFlowAliveWhenNoSteps":true,"InstanceGroups":[
                  {"InstanceRole":"MASTER","InstanceType":"m5.xlarge","InstanceCount":1},
                  {"InstanceRole":"CORE","InstanceType":"m5.xlarge","InstanceCount":2,"AutoScalingPolicy":{
                   "Constraints":{"MinCapacity":2,"MaxCapacity":5},
                   "Rules":[{"Name":"grow","Action":{"SimpleScalingPolicyConfiguration":{
                     "AdjustmentType":"CHANGE_IN_CAPACITY","ScalingAdjustment":1,"CoolDown":0}},
                    "Trigger":{"CloudWatchAlarmDefinition":{"ComparisonOperator":"GREATER_THAN","MetricName":"Load",
                     "Namespace":"%s","Period":60,"Threshold":80,
                     "Dimensions":[{"Key":"JobFlowId","Value":"${emr.clusterId}"}]}}}]}}]}}
                """.formatted(NAMESPACE))
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        try {
            String groupId = emr("ListInstanceGroups", "{\"ClusterId\":\"" + clusterId + "\"}")
                    .then().statusCode(200).extract().jsonPath()
                    .getString("InstanceGroups.find { it.InstanceGroupType == 'CORE' }.Id");
            String resourceId = "instancegroup/" + clusterId + "/" + groupId;
            // Attaching runs where EMR delivers its events, just after the call that stored the policy.
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                    cloudWatch("DescribeAlarms", "{\"AlarmNamePrefix\":\"" + clusterId + "\"}")
                            .then().statusCode(200).body("MetricAlarms", hasSize(1)));
            scaling("DescribeScalableTargets", "{\"ServiceNamespace\":\"elasticmapreduce\"}")
                    .then().statusCode(200)
                    .body("ScalableTargets.findAll { it.ResourceId == '" + resourceId + "' }", hasSize(1))
                    .body("ScalableTargets.find { it.ResourceId == '" + resourceId + "' }.ScalableDimension",
                            equalTo("elasticmapreduce:instancegroup:InstanceCount"))
                    .body("ScalableTargets.find { it.ResourceId == '" + resourceId + "' }.MaxCapacity", equalTo(5));
            String policyArn = scaling("DescribeScalingPolicies",
                    "{\"ServiceNamespace\":\"elasticmapreduce\",\"ResourceId\":\"" + resourceId + "\"}")
                    .then().statusCode(200)
                    .body("ScalingPolicies", hasSize(1))
                    .body("ScalingPolicies[0].PolicyName", equalTo("grow"))
                    .body("ScalingPolicies[0].PolicyType", equalTo("StepScaling"))
                    .extract().jsonPath().getString("ScalingPolicies[0].PolicyARN");
            JsonPath alarm = cloudWatch("DescribeAlarms", "{\"AlarmNamePrefix\":\"" + clusterId + "\"}")
                    .then().statusCode(200).body("MetricAlarms", hasSize(1)).extract().jsonPath();
            assertEquals(clusterId + "-" + groupId + "-grow_EMR_Auto_Scaling",
                    alarm.getString("MetricAlarms[0].AlarmName"));
            assertEquals(List.of(policyArn), alarm.getList("MetricAlarms[0].AlarmActions"));
            assertEquals(clusterId, alarm.getString("MetricAlarms[0].Dimensions[0].Value"));

            putLoad(clusterId, 95);
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
                AlarmEvaluatorTestAccess.evaluateNow(alarmEvaluator);
                emr("ListInstanceGroups", "{\"ClusterId\":\"" + clusterId + "\"}")
                        .then().statusCode(200)
                        .body("InstanceGroups.find { it.Id == '" + groupId + "' }.RequestedInstanceCount", equalTo(5));
            });
            AlarmEvaluatorTestAccess.evaluateNow(alarmEvaluator);
            emr("ListInstanceGroups", "{\"ClusterId\":\"" + clusterId + "\"}")
                    .then().statusCode(200)
                    .body("InstanceGroups.find { it.Id == '" + groupId + "' }.RequestedInstanceCount", equalTo(5));
        } finally {
            terminateClusterAndAwaitCleanup(clusterId, emrService);
        }

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                scaling("DescribeScalableTargets", "{\"ServiceNamespace\":\"elasticmapreduce\"}")
                        .then().statusCode(200)
                        .body("ScalableTargets.findAll { it.ResourceId.contains('" + clusterId + "') }", empty()));
        cloudWatch("DescribeAlarms", "{\"AlarmNamePrefix\":\"" + clusterId + "\"}")
                .then().statusCode(200).body("MetricAlarms", empty());
    }

    // Six minutes of the Load metric at that value for the cluster, so whatever minute the evaluator's tick lands on,
    // its period holds a datapoint.
    private static void putLoad(String clusterId, double value) {
        long now = Instant.now().getEpochSecond();
        List<String> data = new ArrayList<>();
        for (int minute = 5; minute >= 0; minute--) {
            data.add("{\"MetricName\":\"Load\",\"Value\":" + value + ",\"Timestamp\":" + (now - 60L * minute)
                    + ",\"Dimensions\":[{\"Name\":\"JobFlowId\",\"Value\":\"" + clusterId + "\"}]}");
        }
        cloudWatch("PutMetricData", "{\"Namespace\":\"" + NAMESPACE + "\",\"MetricData\":[" + String.join(",", data)
                + "]}").then().statusCode(200);
    }

    private static Response scaling(String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AnyScaleFrontendService." + action)
                .body(body).when().post("/");
    }

    private static Response cloudWatch(String action, String body) {
        return given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + action)
                .body(body).when().post("/");
    }
}
