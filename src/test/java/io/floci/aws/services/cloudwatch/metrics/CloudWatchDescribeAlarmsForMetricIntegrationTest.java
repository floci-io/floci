package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code DescribeAlarmsForMetric} over the Query and the JSON protocol. Four alarms share a namespace: two on
 * {@code Latency} for one host (Average over 60 seconds, p90 over 300), one on {@code Latency} for another host,
 * and one defined with {@code Metrics} that reads the same metric. The operation lists only the standard alarms
 * on the metric the request names, dimensions included, and narrows them by statistic, extended statistic,
 * period and unit.
 */
@QuarkusTest
class CloudWatchDescribeAlarmsForMetricIntegrationTest {

    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=test/20261212/us-east-1/monitoring/aws4_request";
    private static final String RESULT = "DescribeAlarmsForMetricResponse.DescribeAlarmsForMetricResult.";

    private String namespace;
    private String average;
    private String percentile;
    private String otherHost;
    private String math;

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void putAlarms() {
        String run = UUID.randomUUID().toString();
        namespace = "alarms-for-metric-" + run;
        average = "a-average-" + run;
        percentile = "b-percentile-" + run;
        otherHost = "c-other-host-" + run;
        math = "d-math-" + run;
        json("PutMetricAlarm", """
                {"AlarmName":"%s","Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}],
                 "Statistic":"Average","Period":60,"Unit":"Milliseconds","EvaluationPeriods":1,"Threshold":100,
                 "ComparisonOperator":"GreaterThanThreshold"}
                """.formatted(average, namespace)).then().statusCode(200);
        json("PutMetricAlarm", """
                {"AlarmName":"%s","Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}],
                 "ExtendedStatistic":"p90","Period":300,"EvaluationPeriods":1,"Threshold":100,
                 "ComparisonOperator":"GreaterThanThreshold"}
                """.formatted(percentile, namespace)).then().statusCode(200);
        json("PutMetricAlarm", """
                {"AlarmName":"%s","Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"b"}],
                 "Statistic":"Average","Period":60,"EvaluationPeriods":1,"Threshold":100,
                 "ComparisonOperator":"GreaterThanThreshold"}
                """.formatted(otherHost, namespace)).then().statusCode(200);
        json("PutMetricAlarm", """
                {"AlarmName":"%s","EvaluationPeriods":1,"Threshold":100,"ComparisonOperator":"GreaterThanThreshold",
                 "Metrics":[{"Id":"m1","ReturnData":true,"MetricStat":{"Metric":{"Namespace":"%s","MetricName":"Latency",
                   "Dimensions":[{"Name":"Host","Value":"a"}]},"Period":60,"Stat":"Average"}}]}
                """.formatted(math, namespace)).then().statusCode(200);
    }

    @AfterEach
    void deleteAlarms() {
        json("DeleteAlarms", "{\"AlarmNames\":[\"%s\",\"%s\",\"%s\",\"%s\"]}"
                .formatted(average, percentile, otherHost, math)).then().statusCode(200);
    }

    @Test
    void listsTheStandardAlarmsOnTheMetricOverTheJsonProtocol() {
        Response response = json("DescribeAlarmsForMetric", """
                {"Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}]}
                """.formatted(namespace));

        response.then().statusCode(200)
                .body("MetricAlarms.AlarmName", contains(average, percentile))
                .body("MetricAlarms[0].Statistic", equalTo("Average"))
                .body("MetricAlarms[0].Period", equalTo(60))
                .body("MetricAlarms[0].Dimensions[0].Value", equalTo("a"))
                .body("MetricAlarms[1].ExtendedStatistic", equalTo("p90"));
    }

    @Test
    void listsTheStandardAlarmsOnTheMetricOverTheQueryProtocol() {
        Response response = query()
                .formParam("Dimensions.member.1.Name", "Host").formParam("Dimensions.member.1.Value", "a")
                .post("/");

        response.then().statusCode(200);
        assertEquals(List.of(average, percentile), names(response));
        assertEquals("Average", response.xmlPath().getString(RESULT + "MetricAlarms.member[0].Statistic"));
        assertEquals("p90", response.xmlPath().getString(RESULT + "MetricAlarms.member[1].ExtendedStatistic"));
    }

    @Test
    void theFiltersNarrowTheAlarmsOverBothProtocols() {
        assertEquals(List.of(average), names(query()
                .formParam("Dimensions.member.1.Name", "Host").formParam("Dimensions.member.1.Value", "a")
                .formParam("Statistic", "Average").post("/")));
        assertEquals(List.of(percentile), names(query()
                .formParam("Dimensions.member.1.Name", "Host").formParam("Dimensions.member.1.Value", "a")
                .formParam("Period", "300").post("/")));
        json("DescribeAlarmsForMetric", """
                {"Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}],
                 "ExtendedStatistic":"p90"}
                """.formatted(namespace)).then().statusCode(200).body("MetricAlarms.AlarmName", contains(percentile));
        json("DescribeAlarmsForMetric", """
                {"Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}],
                 "Unit":"Milliseconds"}
                """.formatted(namespace)).then().statusCode(200).body("MetricAlarms.AlarmName", contains(average));
        json("DescribeAlarmsForMetric", """
                {"Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}],
                 "Statistic":"Sum"}
                """.formatted(namespace)).then().statusCode(200).body("MetricAlarms", empty());
    }

    @Test
    void aPeriodThatIsNotANumberIsNotAFilterOverEitherProtocol() {
        assertEquals(List.of(average, percentile), names(query()
                .formParam("Dimensions.member.1.Name", "Host").formParam("Dimensions.member.1.Value", "a")
                .formParam("Period", "abc").post("/")));
        json("DescribeAlarmsForMetric", """
                {"Namespace":"%s","MetricName":"Latency","Dimensions":[{"Name":"Host","Value":"a"}],"Period":"abc"}
                """.formatted(namespace)).then().statusCode(200)
                .body("MetricAlarms.AlarmName", contains(average, percentile));
    }

    @Test
    void theDimensionsArePartOfTheMetric() {
        assertEquals(List.of(otherHost), names(query()
                .formParam("Dimensions.member.1.Name", "Host").formParam("Dimensions.member.1.Value", "b")
                .post("/")));
        assertEquals(List.of(), names(query().post("/")),
                "a request without dimensions names the metric that has none");
    }

    private static List<String> names(Response response) {
        response.then().statusCode(200);
        return response.xmlPath().getList(RESULT + "MetricAlarms.member.AlarmName", String.class);
    }

    private RequestSpecification query() {
        return given().header("Authorization", AUTHORIZATION)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeAlarmsForMetric").formParam("Version", "2010-08-01")
                .formParam("Namespace", namespace).formParam("MetricName", "Latency");
    }

    private static Response json(String operation, String body) {
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", AUTHORIZATION)
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body(body).post("/");
    }
}
