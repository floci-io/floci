package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OTel enrichment over the three wires CloudWatch speaks, with resource tags on telemetry run through ObservabilityAdmin
 * as its prerequisite, in one Region of one account.
 */
@QuarkusTest
class CloudWatchOTelEnrichmentIntegrationTest {
    // An account of its own, so no other test starts or stops enrichment or resource tags on telemetry in it.
    private static final String ACCOUNT = "737373737373";
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void tagEnrichmentStartsOnceResourceTagsOnTelemetryRun() {
        String region = "eu-south-2";
        json(region, "GetOTelEnrichment", "{}")
                .then().statusCode(200)
                .body("Status", equalTo("Stopped"))
                .body("$", not(hasKey("UpdatedAt")));

        json(region, "StartOTelEnrichment", "{}")
                .then().statusCode(400)
                .header("x-amzn-query-error", "ValidationError;Sender")
                .body("message", equalTo(
                        "Before calling this operation, you must enable resource tags on telemetry for your account."));

        observabilityAdmin(region, "/StartTelemetryEnrichment").then().statusCode(202);
        json(region, "StartOTelEnrichment", """
                {"IncludeFilters":[{"Namespace":"AWS/EC2","MetricNames":["CPUUtilization"]}],
                 "ExcludeFilters":[{"Namespace":"AWS/EBS"}]}
                """)
                .then().statusCode(200)
                .body("IncludeFilters[0].Namespace", equalTo("AWS/EC2"))
                .body("IncludeFilters[0].MetricNames", contains("CPUUtilization"))
                .body("ExcludeFilters[0].Namespace", equalTo("AWS/EBS"))
                .body("ExcludeFilters[0]", not(hasKey("MetricNames")))
                .body("EnableTagEnrichment", equalTo(true))
                .body("CreatedAt", notNullValue())
                .body("UpdatedAt", notNullValue());
        json(region, "GetOTelEnrichment", "{}")
                .then().statusCode(200)
                .body("Status", equalTo("Running"))
                .body("IncludeFilters[0].Namespace", equalTo("AWS/EC2"))
                .body("EnableTagEnrichment", equalTo(true));

        json(region, "UpdateOTelEnrichment", "{\"IncludeFilters\":[{\"Namespace\":\"AWS/Lambda\"}]}")
                .then().statusCode(200)
                .body("IncludeFilters[0].Namespace", equalTo("AWS/Lambda"))
                .body("$", not(hasKey("ExcludeFilters")))
                .body("EnableTagEnrichment", equalTo(true));

        json(region, "StopOTelEnrichment", "{}").then().statusCode(200);
        json(region, "GetOTelEnrichment", "{}")
                .then().statusCode(200)
                .body("Status", equalTo("Stopped"))
                .body("$", not(hasKey("IncludeFilters")))
                .body("$", not(hasKey("CreatedAt")));
        json(region, "UpdateOTelEnrichment", "{}")
                .then().statusCode(404)
                .header("x-amzn-query-error", "ResourceNotFoundException;Sender")
                .body("message", equalTo("OTel enrichment is not enabled for this account"));
    }

    @Test
    void enrichmentWithoutTagsNeedsNothingAndStaysInItsRegionAndAccount() {
        String region = "il-central-1";
        json(region, "StartOTelEnrichment", "{\"EnableTagEnrichment\":false}")
                .then().statusCode(200)
                .body("EnableTagEnrichment", equalTo(false))
                .body("$", not(hasKey("IncludeFilters")));

        json("me-central-1", "GetOTelEnrichment", "{}").then().statusCode(200).body("Status", equalTo("Stopped"));
        given().contentType("application/x-amz-json-1.0")
                .header("Authorization", auth("111122223333", region))
                .header("X-Amz-Target", "GraniteServiceVersion20100801.GetOTelEnrichment")
                .body("{}").post("/")
                .then().statusCode(200).body("Status", equalTo("Stopped"));

        json(region, "StopOTelEnrichment", "{}").then().statusCode(200);
        json(region, "StopOTelEnrichment", "{}").then().statusCode(200);
    }

    @Test
    void aMalformedNamespaceIsRefusedAsAwsWordsIt() {
        json("ap-east-2", "StartOTelEnrichment", "{\"IncludeFilters\":[{\"Namespace\":\":Bad\"}]}")
                .then().statusCode(400)
                .header("x-amzn-query-error", "ValidationError;Sender")
                .body("message", equalTo("1 validation error detected: Value ':Bad' at "
                        + "'includeFilters.1.member.namespace' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [^:].*"));
    }

    @Test
    void aSelectorNamingMetricsWithoutANamespaceIsRefusedOverQuery() {
        query("il-central-1", Map.of("Action", "StartOTelEnrichment", "EnableTagEnrichment", "false",
                "IncludeFilters.member.1.MetricNames.member.1", "CPUUtilization"))
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value null at "
                        + "'includeFilters.1.member.namespace' failed to satisfy constraint: Member must not be null"));
    }

    @Test
    void aMalformedUpdateKeepsTheRunningConfiguration() {
        String region = "eu-south-2";
        json(region, "StartOTelEnrichment",
                "{\"EnableTagEnrichment\":false,\"IncludeFilters\":[{\"Namespace\":\"AWS/EC2\"}]}")
                .then().statusCode(200);

        json(region, "UpdateOTelEnrichment", "{\"IncludeFilters\":{}}")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("Start of structure or map found where not expected."));
        json(region, "UpdateOTelEnrichment", "{\"IncludeFilters\":[{\"MetricNames\":\"CPUUtilization\"}]}")
                .then().statusCode(400)
                .body("message", equalTo("Expected list or null"));
        json(region, "UpdateOTelEnrichment", "{\"EnableTagEnrichment\":\"maybe\"}")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("STRING_VALUE can not be converted to an Boolean"));
        json(region, "GetOTelEnrichment", "{}")
                .then().statusCode(200)
                .body("IncludeFilters[0].Namespace", equalTo("AWS/EC2"))
                .body("EnableTagEnrichment", equalTo(false));

        json(region, "StopOTelEnrichment", "{}").then().statusCode(200);
    }

    /** Two selectors for one namespace in a list are refused over JSON and Query alike, and change nothing. */
    @Test
    void aListNamingOneNamespaceTwiceIsRefusedOverEachWireAndChangesNothing() {
        String region = "ap-southeast-6";
        json(region, "StartOTelEnrichment", "{\"EnableTagEnrichment\":false,\"IncludeFilters\":["
                + "{\"Namespace\":\"AWS/SQS\",\"MetricNames\":[\"NumberOfMessagesSent\"]},"
                + "{\"Namespace\":\"AWS/SQS\",\"MetricNames\":[\"NumberOfMessagesReceived\"]}]}")
                .then().statusCode(400)
                .header("x-amzn-query-error", "ValidationError;Sender")
                .body("message", equalTo(OTelEnrichmentService.ONE_SELECTOR_PER_NAMESPACE));
        json(region, "GetOTelEnrichment", "{}").then().statusCode(200).body("Status", equalTo("Stopped"));

        json(region, "StartOTelEnrichment",
                "{\"EnableTagEnrichment\":false,\"IncludeFilters\":[{\"Namespace\":\"AWS/EC2\"}]}")
                .then().statusCode(200);
        query(region, Map.of("Action", "UpdateOTelEnrichment",
                "ExcludeFilters.member.1.Namespace", "AWS/EC2",
                "ExcludeFilters.member.2.Namespace", "AWS/EC2",
                "ExcludeFilters.member.2.MetricNames.member.1", "CPUUtilization"))
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(OTelEnrichmentService.ONE_SELECTOR_PER_NAMESPACE));
        json(region, "GetOTelEnrichment", "{}")
                .then().statusCode(200)
                .body("IncludeFilters[0].Namespace", equalTo("AWS/EC2"))
                .body("$", not(hasKey("ExcludeFilters")));

        json(region, "StopOTelEnrichment", "{}").then().statusCode(200);
    }

    @Test
    void aTagSettingSentAsAStringIsReadAsTheBooleanItNames() {
        String region = "ap-southeast-7";
        json(region, "StartOTelEnrichment", "{\"EnableTagEnrichment\":\"false\"}")
                .then().statusCode(200)
                .body("EnableTagEnrichment", equalTo(false));

        json(region, "StopOTelEnrichment", "{}").then().statusCode(200);
    }

    @Test
    void theQueryWireAnswersTheSameEnrichment() {
        String region = "ca-west-1";
        query(region, Map.of("Action", "StartOTelEnrichment", "EnableTagEnrichment", "false",
                "IncludeFilters.member.1.Namespace", "AWS/EC2",
                "IncludeFilters.member.1.MetricNames.member.1", "CPUUtilization"))
                .then().statusCode(200)
                .body("StartOTelEnrichmentResponse.StartOTelEnrichmentResult.IncludeFilters.member.Namespace",
                        equalTo("AWS/EC2"))
                .body("StartOTelEnrichmentResponse.StartOTelEnrichmentResult.EnableTagEnrichment", equalTo("false"));
        query(region, Map.of("Action", "GetOTelEnrichment"))
                .then().statusCode(200)
                .body("GetOTelEnrichmentResponse.GetOTelEnrichmentResult.Status", equalTo("Running"))
                .body("GetOTelEnrichmentResponse.GetOTelEnrichmentResult.IncludeFilters.member.MetricNames.member",
                        equalTo("CPUUtilization"));

        query(region, Map.of("Action", "StopOTelEnrichment")).then().statusCode(200);
        query(region, Map.of("Action", "UpdateOTelEnrichment"))
                .then().statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("ResourceNotFoundException"))
                .body("ErrorResponse.Error.Message", equalTo("OTel enrichment is not enabled for this account"));
    }

    @Test
    void aNameXmlCannotCarryIsWrittenCleanedOverQuery() {
        String region = "ap-southeast-5";
        query(region, Map.of("Action", "StartOTelEnrichment", "EnableTagEnrichment", "false",
                "IncludeFilters.member.1.Namespace", "Ctl\u0001",
                "IncludeFilters.member.1.MetricNames.member.1", "M\u0002"))
                .then().statusCode(200)
                .body("StartOTelEnrichmentResponse.StartOTelEnrichmentResult.IncludeFilters.member.Namespace",
                        equalTo("Ctl�"))
                .body("StartOTelEnrichmentResponse.StartOTelEnrichmentResult.IncludeFilters.member.MetricNames"
                        + ".member", equalTo("M�"));
        json(region, "GetOTelEnrichment", "{}")
                .then().statusCode(200)
                .body("IncludeFilters[0].Namespace", equalTo("Ctl\u0001"));

        query(region, Map.of("Action", "StopOTelEnrichment")).then().statusCode(200);
    }

    @Test
    void theCborWireAnswersTimestampsAsTimestamps() throws Exception {
        String region = "mx-central-1";
        JsonNode started = CBOR.readTree(cbor(region, "StartOTelEnrichment", Map.of("EnableTagEnrichment", false))
                .then().statusCode(200).extract().asByteArray());
        assertTrue(started.path("CreatedAt").isNumber(), started.toString());
        assertFalse(started.path("EnableTagEnrichment").asBoolean(true), started.toString());

        JsonNode running = CBOR.readTree(cbor(region, "GetOTelEnrichment", Map.of())
                .then().statusCode(200).extract().asByteArray());
        assertEquals("Running", running.path("Status").asString());
        assertEquals(started.path("CreatedAt").asDouble(), running.path("CreatedAt").asDouble());

        cbor(region, "StopOTelEnrichment", Map.of()).then().statusCode(200);
    }

    private static Response json(String region, String operation, String body) {
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", auth(ACCOUNT, region))
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body(body).post("/");
    }

    private static Response query(String region, Map<String, String> params) {
        return given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(ACCOUNT, region))
                .formParams(params).formParam("Version", "2010-08-01")
                .post("/");
    }

    private static Response cbor(String region, String operation, Map<String, Object> body) throws Exception {
        return given().contentType("application/cbor").accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor")
                .header("Authorization", auth(ACCOUNT, region))
                .body(CBOR.writeValueAsBytes(body))
                .post("/service/GraniteServiceVersion20100801/operation/" + operation);
    }

    private static Response observabilityAdmin(String region, String path) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261203/" + region
                        + "/observabilityadmin/aws4_request, SignedHeaders=host, Signature=abc")
                .contentType("application/json").body("{}")
                .when().post(path);
    }

    private static String auth(String account, String region) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261203/" + region
                + "/monitoring/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
