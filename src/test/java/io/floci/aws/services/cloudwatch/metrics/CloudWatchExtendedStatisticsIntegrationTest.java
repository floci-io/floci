package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Percentile statistics on the read side. {@code GetMetricStatistics} answers {@code ExtendedStatistics} with a
 * datapoint's {@code ExtendedStatistics} map, over both the Query and the JSON protocol, and {@code GetMetricData}
 * answers a {@code pNN} {@code Stat} with the percentile of each period's samples. Ten samples, 1 to 10, in one
 * period: p90 is 9 and p50 is 5 by nearest rank, where the maximum is 10.
 */
@QuarkusTest
class CloudWatchExtendedStatisticsIntegrationTest {

    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=test/20261212/us-east-1/monitoring/aws4_request";

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void getMetricStatisticsReturnsThePercentilesOverTheQueryProtocol() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        Response response = query("GetMetricStatistics")
                .formParam("Namespace", namespace).formParam("MetricName", "Latency")
                .formParam("StartTime", period.toString()).formParam("EndTime", period.plusSeconds(60).toString())
                .formParam("Period", "60")
                .formParam("ExtendedStatistics.member.1", "p90").formParam("ExtendedStatistics.member.2", "p50")
                .post("/");

        response.then().statusCode(200);
        String datapoints = "GetMetricStatisticsResponse.GetMetricStatisticsResult.Datapoints.member";
        assertEquals("p90", response.xmlPath().getString(datapoints + ".ExtendedStatistics.entry[0].key"));
        assertEquals(9.0, response.xmlPath().getDouble(datapoints + ".ExtendedStatistics.entry[0].value"));
        assertEquals("p50", response.xmlPath().getString(datapoints + ".ExtendedStatistics.entry[1].key"));
        assertEquals(5.0, response.xmlPath().getDouble(datapoints + ".ExtendedStatistics.entry[1].value"));
        assertEquals("", response.xmlPath().getString(datapoints + ".Maximum"),
                "a statistic that was not requested is not returned");
    }

    @Test
    void getMetricStatisticsReturnsThePercentilesOverTheJsonProtocol() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        json("GetMetricStatistics", """
                {"Namespace":"%s","MetricName":"Latency","StartTime":%d,"EndTime":%d,"Period":60,
                 "ExtendedStatistics":["p90","p50"]}
                """.formatted(namespace, period.getEpochSecond(), period.getEpochSecond() + 60))
                .then().statusCode(200)
                .body("Datapoints", hasSize(1))
                .body("Datapoints[0].ExtendedStatistics.p90", equalTo(9.0f))
                .body("Datapoints[0].ExtendedStatistics.p50", equalTo(5.0f))
                .body("Datapoints[0].Maximum", nullValue());
    }

    @Test
    void getMetricStatisticsLeavesTheMapOutWhenOnlyStatisticsAreRequested() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        json("GetMetricStatistics", """
                {"Namespace":"%s","MetricName":"Latency","StartTime":%d,"EndTime":%d,"Period":60,
                 "Statistics":["Maximum"]}
                """.formatted(namespace, period.getEpochSecond(), period.getEpochSecond() + 60))
                .then().statusCode(200)
                .body("Datapoints[0].Maximum", equalTo(10.0f))
                .body("Datapoints[0].ExtendedStatistics", nullValue());
    }

    @Test
    void getMetricDataReturnsThePercentileNotTheMaximum() {
        String namespace = "extended-statistics-" + UUID.randomUUID();
        Instant period = putTenSamples(namespace);

        json("GetMetricData", """
                {"StartTime":%d,"EndTime":%d,"MetricDataQueries":[
                  {"Id":"p90","MetricStat":{"Metric":{"Namespace":"%s","MetricName":"Latency"},"Period":60,"Stat":"p90"}},
                  {"Id":"max","MetricStat":{"Metric":{"Namespace":"%s","MetricName":"Latency"},"Period":60,"Stat":"Maximum"}}]}
                """.formatted(period.getEpochSecond(), period.getEpochSecond() + 60, namespace, namespace))
                .then().statusCode(200)
                .body("MetricDataResults.find { it.Id == 'p90' }.Values", contains(9.0f))
                .body("MetricDataResults.find { it.Id == 'max' }.Values", contains(10.0f));
    }

    /** Ten samples, 1 to 10, in the last complete minute; returns that minute's start. */
    private static Instant putTenSamples(String namespace) {
        Instant period = Instant.ofEpochSecond((Instant.now().getEpochSecond() / 60 - 1) * 60);
        RequestSpecification put = query("PutMetricData").formParam("Namespace", namespace);
        for (int value = 1; value <= 10; value++) {
            String member = "MetricData.member." + value;
            put.formParam(member + ".MetricName", "Latency")
                    .formParam(member + ".Value", String.valueOf(value))
                    .formParam(member + ".Timestamp", period.plusSeconds(value).toString());
        }
        put.post("/").then().statusCode(200);
        return period;
    }

    private static RequestSpecification query(String action) {
        return given().header("Authorization", AUTHORIZATION)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action).formParam("Version", "2010-08-01");
    }

    private static Response json(String operation, String body) {
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", AUTHORIZATION)
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body(body).post("/");
    }
}
