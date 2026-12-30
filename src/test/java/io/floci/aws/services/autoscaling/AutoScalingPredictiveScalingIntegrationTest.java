package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class AutoScalingPredictiveScalingIntegrationTest {

    private static final String POLICY = "DescribePoliciesResponse.DescribePoliciesResult.ScalingPolicies.member";
    private static final String CONFIGURATION = POLICY + ".PredictiveScalingConfiguration";
    private static final String SPECIFICATION = "PredictiveScalingConfiguration.MetricSpecifications.member.1.";
    private static final String FORECAST = "GetPredictiveScalingForecastResponse.GetPredictiveScalingForecastResult";
    private static final String LOAD = FORECAST + ".LoadForecast.member";

    private final Instant hour = Instant.now().truncatedTo(ChronoUnit.HOURS);
    private String group;

    @BeforeEach
    void createGroup() {
        group = "predictive-" + UUID.randomUUID();
        request("CreateLaunchConfiguration").formParam("LaunchConfigurationName", group)
                .formParam("ImageId", "ami-12345678").formParam("InstanceType", "t3.micro").post("/").then()
                .statusCode(200);
        request("CreateAutoScalingGroup").formParam("LaunchConfigurationName", group).formParam("MinSize", 0)
                .formParam("MaxSize", 1).formParam("AvailabilityZones.member.1", "us-east-1a").post("/").then()
                .statusCode(200);
    }

    @AfterEach
    void deleteGroup() {
        request("DeleteAutoScalingGroup").formParam("ForceDelete", true).post("/").then().statusCode(200);
        request("DeleteLaunchConfiguration").formParam("LaunchConfigurationName", group).post("/").then()
                .statusCode(200);
    }

    @Test
    void aPolicyIsDescribedWithTheDefaultsAwsReports() {
        putPredictivePolicy("30").statusCode(200);

        policies().body(POLICY + ".PolicyType", equalTo("PredictiveScaling"))
                .body(CONFIGURATION + ".Mode", equalTo("ForecastOnly"))
                .body(CONFIGURATION + ".MaxCapacityBreachBehavior", equalTo("HonorMaxCapacity"))
                .body(CONFIGURATION + ".SchedulingBufferTime.size()", equalTo(0))
                .body(CONFIGURATION + ".MetricSpecifications.member.TargetValue", equalTo("30.0"))
                .body(CONFIGURATION + ".MetricSpecifications.member.PredefinedMetricPairSpecification"
                        + ".PredefinedMetricType", equalTo("ASGCPUUtilization"));
    }

    @Test
    void aCustomizedLoadMetricIsKeptWhole() {
        String query = SPECIFICATION + "CustomizedLoadMetricSpecification.MetricDataQueries.member.1.";
        policy("PredictiveScaling").formParam(SPECIFICATION + "TargetValue", 40)
                .formParam(SPECIFICATION + "PredefinedScalingMetricSpecification.PredefinedMetricType",
                        "ASGAverageCPUUtilization")
                .formParam(query + "Id", "load").formParam(query + "ReturnData", true)
                .formParam(query + "MetricStat.Stat", "Sum")
                .formParam(query + "MetricStat.Metric.Namespace", "App")
                .formParam(query + "MetricStat.Metric.MetricName", "Requests")
                .formParam(query + "MetricStat.Metric.Dimensions.member.1.Name", "Service")
                .formParam(query + "MetricStat.Metric.Dimensions.member.1.Value", "web")
                .formParam("PredictiveScalingConfiguration.SchedulingBufferTime", 600).post("/").then()
                .statusCode(200);

        String kept = CONFIGURATION + ".MetricSpecifications.member.CustomizedLoadMetricSpecification"
                + ".MetricDataQueries.member";
        policies().body(kept + ".ReturnData", equalTo("true"))
                .body(kept + ".MetricStat.Metric.Dimensions.member.Value", equalTo("web"))
                .body(CONFIGURATION + ".SchedulingBufferTime", equalTo("600"));
    }

    @Test
    void theForecastIsMadeFromTheMetricOfTheGroup() {
        putPredictivePolicy("50").statusCode(200);
        forecast("predictive", hour.plusSeconds(3600), hour.plusSeconds(3 * 3600)).statusCode(200)
                .body(LOAD + ".Values.member", contains("NaN", "NaN"))
                .body(LOAD + ".MetricSpecification.TargetValue", equalTo("50.0"))
                .body(FORECAST + ".CapacityForecast.Values.member", contains("NaN", "NaN"))
                .body(FORECAST + ".UpdateTime.size()", equalTo(0));

        RequestSpecification data = given()
                .header("Authorization", EnforcementFixtures.auth("AKID", "monitoring"))
                .formParam("Action", "PutMetricData").formParam("Namespace", "AWS/EC2");
        for (int ago = 1; ago <= 30; ago++) {
            String datum = "MetricData.member." + ago + ".";
            data.formParam(datum + "MetricName", "CPUUtilization").formParam(datum + "Value", 4500)
                    .formParam(datum + "Timestamp", hour.minusSeconds(ago * 3600L).toString())
                    .formParam(datum + "Dimensions.member.1.Name", "AutoScalingGroupName")
                    .formParam(datum + "Dimensions.member.1.Value", group);
        }
        data.post("/").then().statusCode(200);

        forecast("predictive", hour.plusSeconds(3600), hour.plusSeconds(3 * 3600)).statusCode(200)
                .body(LOAD + ".Timestamps.member.size()", equalTo(2))
                .body(LOAD + ".Values.member", contains("4500.0", "4500.0"))
                .body(FORECAST + ".CapacityForecast.Values.member", contains("2.0", "2.0"))
                .body(FORECAST + ".UpdateTime", not(equalTo("")));
    }

    @Test
    void refusesAForecastThereIsNoPolicyOrWindowFor() {
        putPredictivePolicy("50").statusCode(200);
        policy("SimpleScaling").formParam("PolicyName", "simple").formParam("AdjustmentType", "ChangeInCapacity")
                .formParam("ScalingAdjustment", 1).post("/").then().statusCode(200);

        refused(forecast("missing", hour, hour.plusSeconds(3600)), "Policy missing not found.");
        refused(forecast("simple", hour, hour.plusSeconds(3600)), "Policy simple is not a predictive scaling policy.");
        refused(forecast("predictive", hour, hour), "A valid start and end time must be specified.");
        refused(request("GetPredictiveScalingForecast").formParam("PolicyName", "predictive")
                        .formParam("StartTime", hour.toString()).post("/").then(),
                "1 validation error detected: Value null at 'endTime' failed to satisfy constraint: "
                        + "Member must not be null");
    }

    @Test
    void refusesAConfigurationThatDoesNotFitThePolicy() {
        refused(policy("PredictiveScaling").post("/").then(), "PredictiveScalingConfiguration must be specified for "
                + "the PredictiveScaling policy type, and only for it.");
        refused(policy("PredictiveScaling").formParam(SPECIFICATION + "TargetValue", 50).post("/").then(),
                "You must specify either a metric pair, or one load metric and one scaling metric.");
        putPredictivePolicy("0").statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    private ValidatableResponse putPredictivePolicy(String target) {
        return policy("PredictiveScaling").formParam(SPECIFICATION + "TargetValue", target)
                .formParam(SPECIFICATION + "PredefinedMetricPairSpecification.PredefinedMetricType",
                        "ASGCPUUtilization").post("/").then();
    }

    private RequestSpecification policy(String type) {
        RequestSpecification request = request("PutScalingPolicy").formParam("PolicyType", type);
        return "PredictiveScaling".equals(type) ? request.formParam("PolicyName", "predictive") : request;
    }

    private ValidatableResponse policies() {
        return request("DescribePolicies").post("/").then().statusCode(200);
    }

    private ValidatableResponse forecast(String policy, Instant start, Instant end) {
        return request("GetPredictiveScalingForecast").formParam("PolicyName", policy)
                .formParam("StartTime", start.toString()).formParam("EndTime", end.toString()).post("/").then();
    }

    private static void refused(ValidatableResponse response, String message) {
        response.statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private RequestSpecification request(String action) {
        return given().header("Authorization", EnforcementFixtures.auth("AKID", "autoscaling"))
                .formParam("Action", action).formParam("AutoScalingGroupName", group);
    }
}
