package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ApplicationAutoScalingPredictiveScalingIntegrationTest {

    private static final String CONFIGURATION = "ScalingPolicies[0].PredictiveScalingPolicyConfiguration";

    @BeforeAll
    static void setUp() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aPolicyReturnsTheConfigurationItWasGivenAndNoDefaults() {
        String target = target("ecs", "service/predictive/round-trip", "ecs:service:DesiredCount");
        call("RegisterScalableTarget", "{" + target + ", \"MinCapacity\": 1, \"MaxCapacity\": 5}").statusCode(200);

        call("PutScalingPolicy", policy(target, """
                {
                  "MetricSpecifications": [{
                    "TargetValue": 40,
                    "PredefinedScalingMetricSpecification": {"PredefinedMetricType": "ECSServiceAverageCPUUtilization"},
                    "CustomizedLoadMetricSpecification": {"MetricDataQueries": [{
                      "Id": "load",
                      "MetricStat": {
                        "Metric": {"MetricName": "Requests", "Namespace": "App",
                                   "Dimensions": [{"Name": "Service", "Value": "web"}]},
                        "Stat": "Sum"
                      }
                    }]}
                  }],
                  "SchedulingBufferTime": 600
                }
                """)).statusCode(200).body("Alarms", hasSize(0));

        String spec = CONFIGURATION + ".MetricSpecifications[0]";
        String stat = spec + ".CustomizedLoadMetricSpecification.MetricDataQueries[0].MetricStat";
        call("DescribeScalingPolicies", "{" + target + "}").statusCode(200)
                .body("ScalingPolicies[0].PolicyType", equalTo("PredictiveScaling"))
                .body(spec + ".TargetValue", equalTo(40.0f))
                .body(spec + ".PredefinedScalingMetricSpecification.PredefinedMetricType",
                        equalTo("ECSServiceAverageCPUUtilization"))
                .body(stat + ".Metric.Dimensions[0].Value", equalTo("web"))
                .body(stat + ".Stat", equalTo("Sum"))
                .body(CONFIGURATION + ".SchedulingBufferTime", equalTo(600))
                .body(CONFIGURATION + ".Mode", nullValue());

        call("PutScalingPolicy", policy(target, "{\"MetricSpecifications\": [{\"TargetValue\": {}}]}"))
                .statusCode(400).body("__type", containsString("SerializationException"));
        call("PutScalingPolicy", policy(target, "{\"MetricSpecifications\": [], \"SchedulingBufferTime\": \"600\"}"))
                .statusCode(400).body("__type", containsString("SerializationException"));
    }

    @Test
    void theForecastIsMadeFromTheStoredLoadMetric() {
        String target = target("ecs", "service/predictive/forecast", "ecs:service:DesiredCount");
        String policy = target + ", \"PolicyName\": \"predictive\"";
        long hour = Instant.now().getEpochSecond() / 3600 * 3600;
        String day = ", \"StartTime\": " + (hour + 3600) + ", \"EndTime\": " + (hour + 3 * 3600);
        call("RegisterScalableTarget", "{" + target + ", \"MinCapacity\": 1, \"MaxCapacity\": 5}").statusCode(200);
        call("GetPredictiveScalingForecast", "{" + policy + day + "}")
                .statusCode(400).body("__type", containsString("ValidationException"));
        call("PutScalingPolicy", policy(target, """
                {"MetricSpecifications": [{"TargetValue": 50,
                  "PredefinedMetricPairSpecification": {"PredefinedMetricType": "ECSServiceCPUUtilization"}}]}
                """)).statusCode(200);
        call("GetPredictiveScalingForecast", "{" + policy + day + "}").statusCode(200)
                .body("LoadForecast[0].Values", hasSize(0));

        String data = LongStream.rangeClosed(1, 30).mapToObj(ago -> """
                {"MetricName": "CPUUtilization", "Timestamp": %d, "Value": 4500,
                 "Dimensions": [{"Name": "ClusterName", "Value": "predictive"}, {"Name": "ServiceName", "Value": "forecast"}]}
                """.formatted(hour - ago * 3600)).collect(Collectors.joining(","));
        given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "GraniteServiceVersion20100801.PutMetricData")
                .body("{\"Namespace\": \"AWS/ECS\", \"MetricData\": [" + data + "]}")
                .post("/").then().statusCode(200);

        call("GetPredictiveScalingForecast", "{" + policy + day + "}").statusCode(200)
                .body("LoadForecast[0].Timestamps", contains((int) hour + 3600, (int) hour + 7200))
                .body("LoadForecast[0].Values", contains(4500.0f, 4500.0f))
                .body("LoadForecast[0].MetricSpecification.TargetValue", equalTo(50.0f))
                .body("CapacityForecast.Values", contains(2.0f, 2.0f))
                .body("UpdateTime", notNullValue());
        call("GetPredictiveScalingForecast", "{" + policy + ", \"StartTime\": " + hour + ", \"EndTime\": "
                + (hour + 31 * 86400) + "}").statusCode(400).body("__type", containsString("ValidationException"));
    }

    @Test
    void onlyEcsTakesAPredictivePolicy() {
        String target = target("dynamodb", "table/predictive", "dynamodb:table:ReadCapacityUnits");
        call("RegisterScalableTarget", "{" + target + ", \"MinCapacity\": 1, \"MaxCapacity\": 5}").statusCode(200);

        call("PutScalingPolicy", policy(target, """
                {"MetricSpecifications": [{"TargetValue": 40,
                  "PredefinedMetricPairSpecification": {"PredefinedMetricType": "ECSServiceCPUUtilization"}}]}
                """)).statusCode(400).body("__type", containsString("ValidationException"));
    }

    @Test
    void theConfigurationGoesWithThePolicyType() {
        String target = target("ecs", "service/predictive/type", "ecs:service:DesiredCount");
        String named = "{" + target + ", \"PolicyName\": \"typed\"";
        String configuration = """
                , "PredictiveScalingPolicyConfiguration": {"MetricSpecifications": [{"TargetValue": 40,
                  "PredefinedMetricPairSpecification": {"PredefinedMetricType": "ECSServiceCPUUtilization"}}]}}
                """;
        call("RegisterScalableTarget", "{" + target + ", \"MinCapacity\": 1, \"MaxCapacity\": 5}").statusCode(200);

        call("PutScalingPolicy", named + ", \"PolicyType\": \"PredictiveScaling\"}")
                .statusCode(400).body("__type", containsString("ValidationException"));
        call("PutScalingPolicy", named + ", \"PolicyType\": \"StepScaling\"" + configuration)
                .statusCode(400).body("__type", containsString("ValidationException"));

        call("PutScalingPolicy", named + ", \"PolicyType\": \"PredictiveScaling\"" + configuration).statusCode(200);
        // The type is only required to create a policy, so an update without one keeps it.
        call("PutScalingPolicy", named + configuration).statusCode(200);
        call("DescribeScalingPolicies", "{" + target + "}").statusCode(200)
                .body("ScalingPolicies[0].PolicyType", equalTo("PredictiveScaling"));
    }

    private static String target(String namespace, String resourceId, String dimension) {
        return "\"ServiceNamespace\": \"%s\", \"ResourceId\": \"%s\", \"ScalableDimension\": \"%s\""
                .formatted(namespace, resourceId, dimension);
    }

    private static String policy(String target, String configuration) {
        return "{" + target + ", \"PolicyName\": \"predictive\", \"PolicyType\": \"PredictiveScaling\", "
                + "\"PredictiveScalingPolicyConfiguration\": " + configuration + "}";
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AnyScaleFrontendService." + action)
                .body(body)
                .post("/")
                .then();
    }
}
