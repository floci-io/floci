package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * CloudWatch's QueryMetrics, {@code /api/v1/query} and {@code /api/v1/query_range}, over metrics ingested at the
 * OTLP endpoint, answered in the Prometheus envelope as the user guide's sample response writes it.
 */
@QuarkusTest
class PromQlQueryIntegrationTest {

    private static final String REGION = "eu-west-1";
    private static final AwsRequestSigner SIGNER = AwsRequestSigner.signedAs("test", "test", "monitoring")
            .inRegion(REGION);

    private String name;
    private long seconds;

    @BeforeEach
    void ingest() {
        name = "http.server.active_requests." + UUID.randomUUID().toString().replace("-", "");
        seconds = Instant.now().getEpochSecond();
        long nanos = seconds * 1_000_000_000L;
        String json = """
                {"resourceMetrics":[{"resource":{"attributes":[
                {"key":"service.name","value":{"stringValue":"checkout"}}]},
                "scopeMetrics":[{"scope":{"name":"otel-go/metrics"},"metrics":[{"name":"%s","gauge":{"dataPoints":[
                {"timeUnixNano":"%d","asInt":"40","attributes":[{"key":"host","value":{"stringValue":"a"}}]},
                {"timeUnixNano":"%d","asInt":"2","attributes":[{"key":"host","value":{"stringValue":"b"}}]}]}}]}]}]}
                """.formatted(name, nanos, nanos);
        given().filter(SIGNER).contentType("application/json").body(json).post("/v1/metrics").then().statusCode(200);
    }

    @Test
    void anInstantQueryAnswersAVectorAtItsTime() {
        signed().contentType("application/x-www-form-urlencoded")
                .body(form("query", "sum({\"" + name + "\"})", "time", seconds))
                .post("/api/v1/query")
                .then().statusCode(200).contentType("application/json")
                .body("status", equalTo("success"))
                .body("warnings", nullValue())
                .body("data.resultType", equalTo("vector"))
                .body("data.result", hasSize(1))
                .body("data.result[0].metric", equalTo(Map.of()))
                .body("data.result[0].value[1]", equalTo("42"))
                .body(containsString("\"value\":[" + seconds + ".000,\"42\"]"));
    }

    @Test
    void aSelectorKeepsTheSeriesLabelsAndALimitTruncatesWithTheGuidesWarning() {
        signed().queryParam("query", "{\"" + name + "\", host=\"a\"}").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result[0].metric.__name__", equalTo(name))
                .body("data.result[0].metric.'@resource.service.name'", equalTo("checkout"))
                .body("data.result[0].metric.'@aws.region'", equalTo(REGION));
        signed().queryParam("query", "{\"" + name + "\"}").queryParam("time", seconds).queryParam("limit", 1)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1))
                .body("warnings", equalTo(List.of("result truncated to the maximum of 1 series; refine the query or "
                        + "use the limit parameter")));
    }

    @Test
    void scalarsStringsAndRangeVectorsHaveTheirResultTypes() {
        signed().queryParam("query", "scalar(sum({\"" + name + "\"})) / 2").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.resultType", equalTo("scalar"))
                .body("data.result[1]", equalTo("21"));
        signed().queryParam("query", "\"text\"").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.resultType", equalTo("string"))
                .body("data.result[1]", equalTo("text"));
        signed().queryParam("query", "{\"" + name + "\", host=\"b\"}[5m]").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.resultType", equalTo("matrix"))
                .body(containsString("\"values\":[[" + seconds + ".000,\"2\"]]"));
    }

    @Test
    void anotherAccountOrRegionSeesNoneOfTheMetrics() {
        given().filter(AwsRequestSigner.signedAs("111111111111", "test", "monitoring").inRegion(REGION))
                .queryParam("query", "{\"" + name + "\"}").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200).body("data.result", empty());
        given().filter(AwsRequestSigner.signedAs("test", "test", "monitoring"))
                .queryParam("query", "{\"" + name + "\"}").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200).body("data.result", empty());
    }

    @Test
    void aQueryTheApiCannotServeIsAnsweredInThePrometheusErrorEnvelope() {
        signed().get("/api/v1/query")
                .then().statusCode(400).contentType("application/json")
                .body("status", equalTo("error"))
                .body("errorType", equalTo("bad_data"))
                .body("error", equalTo("invalid parameter \"query\": 1:1: parse error: no expression found in input"));
        signed().queryParam("query", "rate({\"" + name + "\"})")
                .get("/api/v1/query")
                .then().statusCode(400)
                .body("error", containsString("expected type range vector in call to function \"rate\""));
        signed().queryParam("query", "{host=\"a\"}")
                .get("/api/v1/query")
                .then().statusCode(400)
                .body("error", containsString("must select a metric by name"));
        signed().queryParam("query", "{\"" + name + "\"} + on () {\"" + name + "\"}").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(422)
                .body("errorType", equalTo("execution"))
                .body("error", startsWith("found duplicate series for the match group {}"));
        signed().queryParam("query", "{\"" + name + "\"}").queryParam("limit", 501)
                .get("/api/v1/query")
                .then().statusCode(400)
                .body("error", equalTo("invalid parameter \"limit\": must be from 1 to 500"));
    }

    @Test
    void aRangeQueryAnswersAMatrixOfEachSeriesValuesAtItsSteps() {
        long start = seconds - 60;
        signed().contentType("application/x-www-form-urlencoded")
                .body(form("query", "{\"" + name + "\"}", "start", start, "end", seconds + 60, "step", "1m"))
                .post("/api/v1/query_range")
                .then().statusCode(200).contentType("application/json")
                .body("status", equalTo("success"))
                .body("data.resultType", equalTo("matrix"))
                .body("data.result", hasSize(2))
                .body("data.result[0].metric.host", equalTo("a"))
                .body("data.result[1].metric.host", equalTo("b"))
                // Nothing was stored a minute before, so each series starts at the step its sample is in.
                .body(containsString("\"values\":[[" + seconds + ".000,\"40\"],[" + (seconds + 60) + ".000,\"40\"]]"));
        signed().queryParam("query", "sum({\"" + name + "\"})").queryParam("start", seconds)
                .queryParam("end", seconds + 30).queryParam("step", 15).queryParam("limit", 1)
                .get("/api/v1/query_range")
                .then().statusCode(200)
                .body("data.result[0].metric", equalTo(Map.of()))
                .body("data.result[0].values", hasSize(3))
                .body("warnings", nullValue());
    }

    @Test
    void aRangeQueryIsCheckedAsPrometheusChecksItThenAgainstTheGuidesRange() {
        String query = "{\"" + name + "\"}";
        signed().queryParam("query", query).queryParam("end", seconds).queryParam("step", 60)
                .get("/api/v1/query_range")
                .then().statusCode(400).body("errorType", equalTo("bad_data"))
                .body("error", equalTo("invalid parameter \"start\": cannot parse \"\" to a valid timestamp"));
        signed().queryParam("query", query).queryParam("start", seconds).queryParam("end", seconds - 1)
                .queryParam("step", 60)
                .get("/api/v1/query_range")
                .then().statusCode(400)
                .body("error", equalTo("invalid parameter \"end\": end timestamp must not be before start time"));
        signed().queryParam("query", query).queryParam("start", seconds).queryParam("end", seconds)
                .queryParam("step", "0s")
                .get("/api/v1/query_range")
                .then().statusCode(400)
                .body("error", equalTo("invalid parameter \"step\": zero or negative query resolution step widths "
                        + "are not accepted. Try a positive integer"));
        signed().queryParam("query", query).queryParam("start", seconds - 11_001).queryParam("end", seconds)
                .queryParam("step", 1)
                .get("/api/v1/query_range")
                .then().statusCode(400)
                .body("error", startsWith("exceeded maximum resolution of 11,000 points per timeseries"));
        signed().queryParam("query", query).queryParam("start", seconds - 31L * 86_400).queryParam("end", seconds)
                .queryParam("step", "1h")
                .get("/api/v1/query_range")
                .then().statusCode(422).body("errorType", equalTo("execution"))
                .body("error", equalTo("the time range between start and end exceeds the maximum of 30 days"));
        signed().queryParam("query", query + "[5m]").queryParam("start", seconds).queryParam("end", seconds)
                .queryParam("step", 60)
                .get("/api/v1/query_range")
                .then().statusCode(400)
                .body("error", equalTo("invalid parameter \"query\": invalid expression type \"range vector\" for "
                        + "range query, must be Scalar or instant Vector"));
    }

    @Test
    void eachRequestGivesItsPlaceBackWhetherItIsAnsweredOrRefused() {
        // More requests one after another than the guide's 30 an account may have running at once.
        for (int i = 0; i < 35; i++) {
            signed().queryParam("query", i % 2 == 0 ? "{\"" + name + "\"}" : "sum(").queryParam("time", seconds)
                    .get("/api/v1/query")
                    .then().statusCode(i % 2 == 0 ? 200 : 400);
            signed().queryParam("match[]", "{\"" + name + "\"}").get("/api/v1/labels")
                    .then().statusCode(200);
        }
    }

    @Test
    void aHistogramIsAnsweredAsPrometheusWritesOne() {
        String latency = "http.server.request.duration." + UUID.randomUUID().toString().replace("-", "");
        String json = """
                {"resourceMetrics":[{"scopeMetrics":[{"metrics":[{"name":"%s","exponentialHistogram":{
                "aggregationTemporality":2,"dataPoints":[{"timeUnixNano":"%d","count":"4","sum":6,"scale":0,
                "positive":{"offset":0,"bucketCounts":["1","3"]}}]}}]}]}]}
                """.formatted(latency, seconds * 1_000_000_000L);
        given().filter(SIGNER).contentType("application/json").body(json).post("/v1/metrics").then().statusCode(200);
        String histogram = "{\"count\":\"4\",\"sum\":\"6\",\"buckets\":[[0,\"1\",\"2\",\"1\"],[0,\"2\",\"4\",\"3\"]]}";

        signed().queryParam("query", "{\"" + latency + "\"}").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result[0].metric.__type__", equalTo("histogram"))
                .body("data.result[0].metric.__temporality__", equalTo("cumulative"))
                .body("data.result[0].value", nullValue())
                .body(containsString("\"histogram\":[" + seconds + ".000," + histogram + "]"));
        signed().queryParam("query", "{\"" + latency + "\"}").queryParam("start", seconds)
                .queryParam("end", seconds).queryParam("step", 60)
                .get("/api/v1/query_range")
                .then().statusCode(200)
                .body("data.result[0].values", nullValue())
                .body(containsString("\"histograms\":[[" + seconds + ".000," + histogram + "]]"));
        signed().queryParam("query", "max({\"" + latency + "\"})").queryParam("time", seconds)
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", empty())
                .body("infos", equalTo(List.of("PromQL info: ignored histogram in max aggregation (1:5)")));
    }

    private static RequestSpecification signed() {
        return given().filter(SIGNER);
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
