package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * CloudWatch's Prometheus-compatible discovery APIs over metrics ingested at the OTLP endpoint: GetSeries and
 * GetLabels, with the labels the user guide's "PromQL querying" page gives an OTLP data point, the Prometheus JSON
 * envelope, and the limits and errors the guide's "PromQL limits and restrictions" give.
 */
@QuarkusTest
class PromQlDiscoveryIntegrationTest {

    private static final String REGION = "eu-west-1";
    private static final AwsRequestSigner SIGNER = AwsRequestSigner.signedAs("test", "test", "monitoring")
            .inRegion(REGION);

    private String name;
    private long start;
    private long end;

    @BeforeEach
    void ingest() {
        name = "http.server.active_requests." + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        start = now.minus(Duration.ofMinutes(5)).getEpochSecond();
        end = now.plus(Duration.ofMinutes(5)).getEpochSecond();
        long nanos = now.toEpochMilli() * 1_000_000L;
        String json = """
                {"resourceMetrics":[{"resource":{"attributes":[
                {"key":"service.name","value":{"stringValue":"checkout"}}]},
                "scopeMetrics":[{"scope":{"name":"otel-go/metrics","version":"1.2.0"},"metrics":[{"name":"%s",
                "gauge":{"dataPoints":[
                {"timeUnixNano":"%d","asInt":"3","attributes":[{"key":"host","value":{"stringValue":"a"}}]},
                {"timeUnixNano":"%d","asDouble":4.5,"attributes":[{"key":"host","value":{"stringValue":"b"}}]}]}}]}]}]}
                """.formatted(name, nanos, nanos);
        given().filter(SIGNER).contentType("application/json").body(json).post("/v1/metrics").then().statusCode(200);
    }

    @Test
    void getSeriesReturnsEachMatchedSeriesLabelSet() {
        signed().queryParam("match[]", "{\"" + name + "\"}").queryParam("start", start).queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(200).contentType("application/json")
                .body("status", equalTo("success"))
                .body("warnings", nullValue())
                .body("data", equalTo(List.of(labels("a"), labels("b"))));
    }

    @Test
    void getSeriesTakesFormFieldsAndTheDataPointAliases() {
        signed().contentType("application/x-www-form-urlencoded")
                .body(form("match[]", "{\"" + name + "\", \"@datapoint.host\"=~\"a|c\"}", "start", start, "end", end))
                .post("/api/v1/series")
                .then().statusCode(200)
                .body("data", equalTo(List.of(labels("a"))));
        signed().contentType("application/x-www-form-urlencoded")
                .body(form("match[]", "{\"@datapoint.@name\"=\"" + name + "\", host!=\"a\"}", "start", start,
                        "end", end))
                .post("/api/v1/series")
                .then().statusCode(200)
                .body("data", equalTo(List.of(labels("b"))));
    }

    @Test
    void aLimitTruncatesTheResultWithAPrometheusWarning() {
        signed().queryParam("match[]", "{\"" + name + "\"}").queryParam("start", start).queryParam("end", end)
                .queryParam("limit", 1)
                .get("/api/v1/series")
                .then().statusCode(200)
                .body("data", equalTo(List.of(labels("a"))))
                .body("warnings", contains("results truncated due to limit"));
    }

    @Test
    void getLabelsListsLabelNamesAndTheValuesOfOne() {
        signed().contentType("application/x-www-form-urlencoded")
                .body(form("match[]", "{\"" + name + "\"}", "start", start, "end", end))
                .post("/api/v1/labels")
                .then().statusCode(200)
                .body("data", contains("@aws.account", "@aws.region", "@instrumentation.@name",
                        "@instrumentation.@version", "@resource.service.name", "__name__", "host"));
        signed().pathParam("label", "@resource.service.name").queryParam("match[]", "{\"" + name + "\"}")
                .get("/api/v1/label/{label}/values")
                .then().statusCode(200)
                .body("data", contains("checkout"));
        signed().pathParam("label", "@datapoint.host").queryParam("match[]", "{\"" + name + "\"}")
                .get("/api/v1/label/{label}/values")
                .then().statusCode(200)
                .body("data", contains("a", "b"));
        signed().queryParam("match[]", "{\"" + name + "\", host=\"b\"}")
                .get("/api/v1/label/__name__/values")
                .then().statusCode(200)
                .body("data", contains(name));
    }

    @Test
    void anotherRegionOrATimeRangeWithoutSamplesFindsNothing() {
        given().filter(AwsRequestSigner.signedAs("test", "test", "monitoring"))
                .queryParam("match[]", "{\"" + name + "\"}").queryParam("start", start).queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(200).body("data", empty());
        signed().queryParam("match[]", "{\"" + name + "\"}").queryParam("start", start - 3600)
                .queryParam("end", start - 1800)
                .get("/api/v1/series")
                .then().statusCode(200).body("data", empty());
    }

    @Test
    void anotherAccountFindsNoneOfTheSeries() {
        AwsRequestSigner otherAccount = AwsRequestSigner.signedAs("111111111111", "test", "monitoring")
                .inRegion(REGION);
        given().filter(otherAccount)
                .queryParam("match[]", "{\"" + name + "\"}").queryParam("start", start).queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(200).body("data", empty());
        given().filter(otherAccount).queryParam("match[]", "{\"" + name + "\"}")
                .get("/api/v1/label/__name__/values")
                .then().statusCode(200).body("data", empty());
    }

    @Test
    void aRequestTheApiCannotServeIsAnsweredInThePrometheusErrorEnvelope() {
        signed().queryParam("start", start).queryParam("end", end).get("/api/v1/series")
                .then().statusCode(400).contentType("application/json")
                .body("status", equalTo("error"))
                .body("errorType", equalTo("bad_data"))
                .body("error", equalTo("no match[] parameter provided"));
        signed().queryParam("match[]", "{host=\"a\"}").queryParam("start", start).queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(400)
                .body("error", startsWith("selectors without a metric-name equal matcher are not supported"));
        signed().contentType("application/x-www-form-urlencoded")
                .body(form("match[]", "{\"" + name + "\", host=\"" + "a".repeat(5001) + "\"}"))
                .post("/api/v1/labels")
                .then().statusCode(400)
                .body("error", equalTo("label matcher value exceeds the maximum length of 5000 bytes"));
        signed().queryParam("match[]", "{\"" + name + "\"}").queryParam("start", end - 31L * 24 * 3600)
                .queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(422)
                .body("errorType", equalTo("execution"));
        signed().queryParam("match[]", "{\"" + name + "\"}").queryParam("start", start).queryParam("end", end)
                .queryParam("limit", 0)
                .get("/api/v1/series")
                .then().statusCode(400)
                .body("error", equalTo("invalid parameter \"limit\": must be from 1 to 10000"));
        signed().queryParam("match[]", "{\"" + name + "\"}").queryParam("start", "soon").queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(400)
                .body("error", equalTo("invalid parameter \"start\": cannot parse \"soon\" to a valid timestamp"));
        signed().contentType("application/x-www-form-urlencoded").body("")
                .post("/api/v1/label/__name__/values")
                .then().statusCode(405);
    }

    private RequestSpecification signed() {
        return given().filter(SIGNER);
    }

    private Map<String, String> labels(String host) {
        return Map.of("__name__", name, "@aws.account", "000000000000", "@aws.region", REGION,
                "@resource.service.name", "checkout", "@instrumentation.@name", "otel-go/metrics",
                "@instrumentation.@version", "1.2.0", "host", host);
    }

    private static String form(Object... pairs) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (!body.isEmpty()) {
                body.append('&');
            }
            body.append(URLEncoder.encode(String.valueOf(pairs[i]), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(String.valueOf(pairs[i + 1]), StandardCharsets.UTF_8));
        }
        return body.toString();
    }
}
