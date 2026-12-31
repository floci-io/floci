package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** ExecutePolicy on a group whose Launch process is suspended, so only its desired capacity moves. */
@QuarkusTest
class AutoScalingExecutePolicyIntegrationTest {

    private static final String POLICY = "DescribePoliciesResponse.DescribePoliciesResult.ScalingPolicies.member";
    private static final String CAPACITY = "DescribeAutoScalingGroupsResponse.DescribeAutoScalingGroupsResult"
            + ".AutoScalingGroups.member.DesiredCapacity";

    private String group;

    @BeforeEach
    void createGroup() {
        group = "execute-policy-" + UUID.randomUUID().toString().substring(0, 8);
        request("CreateLaunchConfiguration").formParam("LaunchConfigurationName", group)
                .formParam("ImageId", "ami-amazonlinux2023").formParam("InstanceType", "t3.micro")
                .post("/").then().statusCode(200);
        onGroup("CreateAutoScalingGroup").formParam("LaunchConfigurationName", group).formParam("MinSize", 0)
                .formParam("MaxSize", 10).formParam("DesiredCapacity", 0)
                .formParam("AvailabilityZones.member.1", "us-east-1a").post("/").then().statusCode(200);
        onGroup("SuspendProcesses").formParam("ScalingProcesses.member.1", "Launch").post("/").then().statusCode(200);
    }

    @AfterEach
    void deleteGroup() {
        try {
            onGroup("DeleteAutoScalingGroup").formParam("ForceDelete", true).post("/").then().statusCode(200);
        } finally {
            request("DeleteLaunchConfiguration").formParam("LaunchConfigurationName", group).post("/").then()
                    .statusCode(200);
        }
    }

    @Test
    void aSimplePolicyMovesTheCapacityAndHonorsItsCooldown() {
        String arn = simplePolicy("out", 1).formParam("Cooldown", 600).post("/").then().statusCode(200).extract()
                .xmlPath().getString("PutScalingPolicyResponse.PutScalingPolicyResult.PolicyARN");

        execute("out").then().statusCode(200).body(containsString("ExecutePolicyResponse"));
        capacityIs(1);
        onGroup("DescribeScalingActivities").post("/").then().statusCode(200)
                .body(containsString("a user request executed policy out changing the desired capacity from 0 to 1."));

        refused(onGroup("ExecutePolicy").formParam("PolicyName", "out").formParam("HonorCooldown", true)
                        .post("/").then(), "ScalingActivityInProgress",
                "Scaling activity is in progress and blocks the execution of this policy");
        capacityIs(1);

        request("ExecutePolicy").formParam("PolicyName", arn).post("/").then().statusCode(200);
        capacityIs(2);
    }

    @Test
    void theCooldownIsThatOfTheActivityThatRan() {
        simplePolicy("default-cooldown", 1).post("/").then().statusCode(200);
        simplePolicy("no-cooldown", 1).formParam("Cooldown", 0).post("/").then().statusCode(200);
        execute("no-cooldown").then().statusCode(200);

        executeAfterCooldown("default-cooldown").statusCode(200);
        executeAfterCooldown("no-cooldown").statusCode(400);
        capacityIs(2);

        execute("no-cooldown").then().statusCode(200);
        executeAfterCooldown("no-cooldown").statusCode(200);
        onGroup("SetDesiredCapacity").formParam("DesiredCapacity", 6).post("/").then().statusCode(200);
        executeAfterCooldown("no-cooldown").statusCode(400);
        capacityIs(6);
    }

    @Test
    void theCapacityStaysWithinTheGroupSizes() {
        simplePolicy("far-out", 50).post("/").then().statusCode(200);
        simplePolicy("far-in", -50).post("/").then().statusCode(200);

        execute("far-out").then().statusCode(200);
        capacityIs(10);
        execute("far-in").then().statusCode(200);
        capacityIs(0);
    }

    @Test
    void aStepPolicyScalesByTheStepTheMetricFallsIn() {
        onGroup("PutScalingPolicy").formParam("PolicyName", "steps").formParam("PolicyType", "StepScaling")
                .formParam("AdjustmentType", "ExactCapacity").formParam("MetricAggregationType", "Maximum")
                .formParam("StepAdjustments.member.1.MetricIntervalLowerBound", "0")
                .formParam("StepAdjustments.member.1.MetricIntervalUpperBound", "10")
                .formParam("StepAdjustments.member.1.ScalingAdjustment", "3")
                .formParam("StepAdjustments.member.2.MetricIntervalLowerBound", "10")
                .formParam("StepAdjustments.member.2.ScalingAdjustment", "6")
                .post("/").then().statusCode(200);
        onGroup("DescribePolicies").post("/").then().statusCode(200)
                .body(POLICY + ".StepAdjustments.member[0].MetricIntervalUpperBound", equalTo("10.0"))
                .body(POLICY + ".StepAdjustments.member[1].ScalingAdjustment", equalTo("6"))
                .body(POLICY + ".MetricAggregationType", equalTo("Maximum"))
                .body(POLICY + ".Enabled", equalTo("true"))
                .body(not(containsString("<Cooldown>")));

        executeStep("59").statusCode(200);
        capacityIs(3);
        executeStep("60").statusCode(200);
        capacityIs(6);
        executeStep("49").statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
        refused(execute("steps").then(), "ValidationError",
                "Metric value must be specified for policy type StepScaling");
        capacityIs(6);
    }

    @Test
    void aStepThatEndsAtTheThresholdCoversItWhenThePolicyScalesIn() {
        onGroup("SetDesiredCapacity").formParam("DesiredCapacity", 5).post("/").then().statusCode(200);
        onGroup("PutScalingPolicy").formParam("PolicyName", "steps").formParam("PolicyType", "StepScaling")
                .formParam("AdjustmentType", "ChangeInCapacity")
                .formParam("StepAdjustments.member.2.MetricIntervalUpperBound", "0")
                .formParam("StepAdjustments.member.2.MetricIntervalLowerBound", "-10")
                .formParam("StepAdjustments.member.2.ScalingAdjustment", "-1")
                .formParam("StepAdjustments.member.4.MetricIntervalUpperBound", "-10")
                .formParam("StepAdjustments.member.4.ScalingAdjustment", "-3")
                .post("/").then().statusCode(200);

        executeStep("50").statusCode(200);
        capacityIs(4);
        executeStep("40").statusCode(200);
        capacityIs(1);
    }

    @Test
    void refusesAPolicyItCouldNotExecute() {
        refused(onGroup("PutScalingPolicy").formParam("PolicyName", "typo").formParam("PolicyType", "SimpleScaling")
                        .formParam("AdjustmentType", "ChangeCapacity").formParam("ScalingAdjustment", 1).post("/")
                        .then(), "ValidationError", "Valid adjustment types are: [PercentChangeInCapacity, "
                        + "ChangeInCapacity, ExactCapacity].");
        onGroup("PutScalingPolicy").formParam("PolicyName", "typo").formParam("PolicyType", "StepScaling")
                .formParam("AdjustmentType", "ChangeInCapacity")
                .formParam("StepAdjustments.member.1.MetricIntervalLowerBound", "0").post("/").then().statusCode(400)
                .body("ErrorResponse.Error.Message", containsString("stepAdjustments.1.member.scalingAdjustment"));
        refused(execute("typo").then(), "ValidationError", "Policy typo not found");
    }

    @Test
    void aDisabledPolicyIsRefusedUntilItIsEnabledAgain() {
        simplePolicy("paused", 1).formParam("Enabled", false).post("/").then().statusCode(200);
        onGroup("DescribePolicies").post("/").then().statusCode(200).body(POLICY + ".Enabled", equalTo("false"));
        refused(execute("paused").then(), "ValidationError",
                "Cannot execute a disabled policy. Enable the paused policy and try again");
        capacityIs(0);

        simplePolicy("paused", 1).formParam("Enabled", true).post("/").then().statusCode(200);
        execute("paused").then().statusCode(200);
        capacityIs(1);
    }

    @Test
    void refusesWhatNamesNoPolicyToExecute() {
        refused(execute("missing").then(), "ValidationError", "Policy missing not found");
        refused(request("ExecutePolicy").formParam("PolicyName", "missing").post("/").then(), "ValidationError",
                "The AutoScaling Group name is required when specifying a policy by its name");
        onGroup("PutScalingPolicy").formParam("PolicyName", "target").formParam("PolicyType", "TargetTrackingScaling")
                .formParam("TargetTrackingConfiguration.PredefinedMetricSpecification.PredefinedMetricType",
                        "ASGAverageCPUUtilization")
                .formParam("TargetTrackingConfiguration.TargetValue", "50").post("/").then().statusCode(200);
        refused(execute("target").then(), "ValidationError",
                "ExecutePolicy is not allowed for policy type TargetTrackingScaling");
        onGroup("ExecutePolicy").post("/").then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    private RequestSpecification simplePolicy(String name, int adjustment) {
        return onGroup("PutScalingPolicy").formParam("PolicyName", name).formParam("PolicyType", "SimpleScaling")
                .formParam("AdjustmentType", "ChangeInCapacity").formParam("ScalingAdjustment", adjustment);
    }

    private Response execute(String policy) {
        return onGroup("ExecutePolicy").formParam("PolicyName", policy).post("/");
    }

    private ValidatableResponse executeAfterCooldown(String policy) {
        return onGroup("ExecutePolicy").formParam("PolicyName", policy).formParam("HonorCooldown", true).post("/")
                .then();
    }

    private ValidatableResponse executeStep(String metricValue) {
        return onGroup("ExecutePolicy").formParam("PolicyName", "steps").formParam("MetricValue", metricValue)
                .formParam("BreachThreshold", "50").post("/").then();
    }

    private void capacityIs(int capacity) {
        request("DescribeAutoScalingGroups").formParam("AutoScalingGroupNames.member.1", group).post("/").then()
                .statusCode(200).body(CAPACITY, equalTo(String.valueOf(capacity)));
    }

    private static void refused(ValidatableResponse response, String code, String message) {
        response.statusCode(400).body("ErrorResponse.Error.Code", equalTo(code))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private RequestSpecification onGroup(String action) {
        return request(action).formParam("AutoScalingGroupName", group);
    }

    private static RequestSpecification request(String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                .formParam("Action", action);
    }
}
