package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A queue's AWS/SQS metrics, republished by CloudWatch's OTel enrichment and read with PromQL: the labels the user
 * guide's "Vended Metrics in PromQL" page gives an enriched data point, the queue's tags with resource tag enrichment,
 * and a gauge read as a histogram.
 */
@QuarkusTest
class SqsVendedMetricsPromQlIntegrationTest {

    // An account of its own, so no other test starts or stops enrichment in it.
    private static final String ACCOUNT = "686868686868";
    private static final String REGION = "eu-central-2";
    private static final String QUEUE = "vended-promql-queue";
    private static final String JSON = "application/x-amz-json-1.0";
    private static final String ARN = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + QUEUE;

    @Inject
    SqsMetricsPublisher publisher;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** Quarkus test classes share one emulator, so the queue and both enrichments go even when the test fails. */
    @AfterEach
    void stopEnrichmentAndDeleteTheQueue() {
        cloudWatch("StopOTelEnrichment", "{}");
        given().header("Authorization", auth("observabilityadmin")).contentType("application/json").body("{}")
                .post("/StopTelemetryEnrichment");
        String queueUrl = sqs("GetQueueUrl", "{\"QueueName\":\"" + QUEUE + "\"}").jsonPath().getString("QueueUrl");
        if (queueUrl != null) {
            sqs("DeleteQueue", "{\"QueueUrl\":\"" + queueUrl + "\"}");
        }
    }

    @Test
    void aTaggedQueuesMetricsReadInPromQlWithTheResourceTheyMeasure() {
        given().header("Authorization", auth("observabilityadmin")).contentType("application/json").body("{}")
                .post("/StartTelemetryEnrichment").then().statusCode(202);
        cloudWatch("StartOTelEnrichment", "{\"IncludeFilters\":[{\"Namespace\":\"AWS/SQS\"}]}")
                .then().statusCode(200).body("EnableTagEnrichment", equalTo(true));
        String queueUrl = sqs("CreateQueue", "{\"QueueName\":\"" + QUEUE + "\",\"tags\":{\"Team\":\"backend\"}}")
                .then().statusCode(200).extract().jsonPath().getString("QueueUrl");
        sqs("SendMessage", "{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"held\"}").then().statusCode(200);
        Instant now = Instant.now();

        publisher.publish(now);

        long start = now.getEpochSecond() - 300;
        long end = now.getEpochSecond() + 300;
        List<Map<String, String>> series = promQl().queryParam("match[]", "{\"NumberOfMessagesSent\", QueueName=\""
                        + QUEUE + "\"}").queryParam("start", start).queryParam("end", end)
                .get("/api/v1/series")
                .then().statusCode(200)
                .extract().jsonPath().getList("data");
        assertEquals(List.of(new TreeMap<>(Map.ofEntries(
                Map.entry("__name__", "NumberOfMessagesSent"),
                Map.entry("@aws.account", ACCOUNT),
                Map.entry("@aws.region", REGION),
                Map.entry("@aws.tag.Team", "backend"),
                Map.entry("@resource.cloud.resource_id", ARN),
                Map.entry("@resource.cloud.provider", "aws"),
                Map.entry("@resource.cloud.region", REGION),
                Map.entry("@resource.cloud.account.id", ACCOUNT),
                Map.entry("@instrumentation.@name", "cloudwatch.aws/sqs"),
                Map.entry("@instrumentation.cloudwatch.source", "aws.sqs"),
                Map.entry("@instrumentation.cloudwatch.solution", "CloudWatchOTelEnrichment"),
                Map.entry("QueueName", QUEUE)))), series.stream().map(TreeMap::new).toList());

        promQl().queryParam("query", "histogram_sum({\"ApproximateNumberOfMessagesVisible\", \"@aws.tag.Team\"="
                        + "\"backend\", QueueName=\"" + QUEUE + "\"})").queryParam("time", now.getEpochSecond())
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1))
                .body("data.result[0].value[1]", equalTo("1"));
    }

    private static RequestSpecification promQl() {
        return given().filter(AwsRequestSigner.signedAs(ACCOUNT, "test", "monitoring").inRegion(REGION));
    }

    private static Response cloudWatch(String operation, String body) {
        return given().contentType(JSON).header("Authorization", auth("monitoring"))
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body(body).post("/");
    }

    private static Response sqs(String operation, String body) {
        return given().contentType(JSON).header("Authorization", auth("sqs"))
                .header("X-Amz-Target", "AmazonSQS." + operation)
                .body(body).post("/");
    }

    private static String auth(String service) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261204/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
