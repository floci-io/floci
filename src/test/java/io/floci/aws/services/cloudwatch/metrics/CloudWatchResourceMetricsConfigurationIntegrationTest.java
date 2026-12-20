package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.elasticache.ReplicationGroupDeleted;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Resource metrics configurations over the three wires CloudWatch speaks, in one account of their own. */
@QuarkusTest
class CloudWatchResourceMetricsConfigurationIntegrationTest {
    private static final String ACCOUNT = "797979797979";
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @Inject
    Event<ReplicationGroupDeleted> groupDeleted;

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aConfigurationIsCreatedReadReplacedAndDeletedOverJson() {
        String region = "eu-central-2";
        String arn = group(region, "json-lifecycle");
        json(region, "CreateResourceMetricsConfiguration", """
                {"ResourceArn":"%s","MetricSelections":[{"IncludeMetrics":["valkey.memory.used"]}]}
                """.formatted(arn))
                .then().statusCode(200)
                .body("ResourceMetricsConfiguration.ResourceArn", equalTo(arn))
                .body("ResourceMetricsConfiguration.MetricSelections[0].IncludeMetrics",
                        contains("valkey.memory.used"))
                .body("ResourceMetricsConfiguration.CreatedAt", notNullValue())
                .body("ResourceMetricsConfiguration.UpdatedAt", notNullValue());
        json(region, "CreateResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(409)
                .body("__type", equalTo("ConflictException"))
                .body("message", equalTo("This operation attempted to create a resource that already exists."));

        json(region, "UpdateResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("ResourceMetricsConfiguration.ResourceArn", equalTo(arn))
                .body("ResourceMetricsConfiguration", not(hasKey("MetricSelections")));
        json(region, "GetResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("ResourceMetricsConfiguration", not(hasKey("MetricSelections")));

        json(region, "DeleteResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("$", anEmptyMap());
        json(region, "GetResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(404)
                .header("x-amzn-query-error", "ResourceNotFoundException;Sender")
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("The named resource does not exist."));
    }

    /** The refusals AWS was recorded answering over JSON, its body naming the validation shape by its Coral id. */
    @Test
    void anArnOfAnotherResourceTypeIsRefusedAsAwsAnswers() {
        String region = "us-west-2";
        String instance = "arn:aws:ec2:us-west-2:" + ACCOUNT + ":instance/i-0123456789abcdef0";
        for (String operation : List.of("CreateResourceMetricsConfiguration", "GetResourceMetricsConfiguration",
                "UpdateResourceMetricsConfiguration", "DeleteResourceMetricsConfiguration")) {
            assertValidationError(json(region, operation, "{\"ResourceArn\":\"" + instance + "\"}"),
                    "Unsupported resource type");
        }
        assertValidationError(json(region, "CreateResourceMetricsConfiguration",
                "{\"ResourceArn\":\"arn:aws:sqs:us-west-2:" + ACCOUNT + ":no-type\","
                        + "\"MetricSelections\":[{\"IncludeMetrics\":[\"CPUUtilization\"]}]}"),
                "ARN is missing resource type");
        assertValidationError(json(region, "CreateResourceMetricsConfiguration", """
                {"ResourceArn":"%s","MetricSelections":[{"IncludeMetrics":["CPUUtilization"]},
                 {"IncludeMetrics":["DiskReadOps"]}]}
                """.formatted(instance)), "1 validation error detected: Value '[ResourceMetricSelection("
                + "includeMetrics=[CPUUtilization]), ResourceMetricSelection(includeMetrics=[DiskReadOps])]' at"
                + " 'metricSelections' failed to satisfy constraint: Member must have length less than or equal to 1");
    }

    @Test
    void theQueryWireAnswersTheSameConfiguration() {
        String region = "ap-northeast-3";
        String arn = group(region, "query-lifecycle");
        String created = "CreateResourceMetricsConfigurationResponse.CreateResourceMetricsConfigurationResult"
                + ".ResourceMetricsConfiguration";
        query(region, Map.of("Action", "CreateResourceMetricsConfiguration", "ResourceArn", arn,
                "MetricSelections.member.1.IncludeMetrics.member.1", "valkey.memory.used",
                "MetricSelections.member.1.IncludeMetrics.member.2", "valkey.keyspace.hits"))
                .then().statusCode(200)
                .body(created + ".ResourceArn", equalTo(arn))
                .body(created + ".MetricSelections.member.IncludeMetrics.member",
                        contains("valkey.memory.used", "valkey.keyspace.hits"))
                .body(created + ".CreatedAt", notNullValue());
        query(region, Map.of("Action", "GetResourceMetricsConfiguration", "ResourceArn", arn))
                .then().statusCode(200)
                .body("GetResourceMetricsConfigurationResponse.GetResourceMetricsConfigurationResult"
                        + ".ResourceMetricsConfiguration.ResourceArn", equalTo(arn));
        json(region, "GetResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("ResourceMetricsConfiguration.MetricSelections[0].IncludeMetrics",
                        contains("valkey.memory.used", "valkey.keyspace.hits"));

        query(region, Map.of("Action", "UpdateResourceMetricsConfiguration", "ResourceArn", arn,
                "MetricSelections", ""))
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value '[]' at"
                        + " 'metricSelections' failed to satisfy constraint: Member must have length greater than"
                        + " or equal to 1"));

        query(region, Map.of("Action", "DeleteResourceMetricsConfiguration", "ResourceArn", arn))
                .then().statusCode(200);
        query(region, Map.of("Action", "DeleteResourceMetricsConfiguration", "ResourceArn", arn))
                .then().statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("ResourceNotFoundException"))
                .body("ErrorResponse.Error.Message", equalTo("The named resource does not exist."));
        query(region, Map.of("Action", "GetResourceMetricsConfiguration",
                "ResourceArn", "arn:aws:dynamodb:ap-northeast-3:" + ACCOUNT + ":table/t"))
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("Unsupported resource type"));
    }

    @Test
    void aQueryListWithGapsKeepsEveryIndexItSends() {
        String region = "me-south-1";
        String arn = group(region, "query-gaps");
        json(region, "CreateResourceMetricsConfiguration", """
                {"ResourceArn":"%s","MetricSelections":[{"IncludeMetrics":["valkey.memory.used"]}]}
                """.formatted(arn))
                .then().statusCode(200);

        query(region, Map.of("Action", "UpdateResourceMetricsConfiguration", "ResourceArn", arn,
                "MetricSelections.member.2.IncludeMetrics.member.3", "valkey.keyspace.misses",
                "MetricSelections.member.2.IncludeMetrics.member.1", "valkey.keyspace.hits"))
                .then().statusCode(200)
                .body("UpdateResourceMetricsConfigurationResponse.UpdateResourceMetricsConfigurationResult"
                        + ".ResourceMetricsConfiguration.MetricSelections.member.IncludeMetrics.member",
                        contains("valkey.keyspace.hits", "valkey.keyspace.misses"));
        json(region, "GetResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(200)
                .body("ResourceMetricsConfiguration.MetricSelections[0].IncludeMetrics",
                        contains("valkey.keyspace.hits", "valkey.keyspace.misses"));

        query(region, Map.of("Action", "DeleteResourceMetricsConfiguration", "ResourceArn", arn))
                .then().statusCode(200);
    }

    @Test
    void theCborWireAnswersTimestampsAsTimestamps() throws Exception {
        String region = "ap-southeast-4";
        String arn = group(region, "cbor");
        JsonNode created = CBOR.readTree(cbor(region, "CreateResourceMetricsConfiguration",
                Map.of("ResourceArn", arn, "MetricSelections", List.of(Map.of("IncludeMetrics",
                        List.of("valkey.memory.used")))))
                .then().statusCode(200).extract().asByteArray()).path("ResourceMetricsConfiguration");
        assertTrue(created.path("CreatedAt").isNumber(), created.toString());
        assertEquals("valkey.memory.used", created.path("MetricSelections").path(0).path("IncludeMetrics").path(0)
                .asString(), created.toString());

        JsonNode read = CBOR.readTree(cbor(region, "GetResourceMetricsConfiguration", Map.of("ResourceArn", arn))
                .then().statusCode(200).extract().asByteArray()).path("ResourceMetricsConfiguration");
        assertEquals(created.path("CreatedAt").asDouble(), read.path("CreatedAt").asDouble());

        cbor(region, "DeleteResourceMetricsConfiguration", Map.of("ResourceArn", arn)).then().statusCode(200);
    }

    @Test
    void deletingTheReplicationGroupDeletesItsConfiguration() {
        String region = "eu-west-2";
        String arn = group(region, "deleted");
        String kept = group(region, "kept");
        for (String group : List.of(arn, kept)) {
            json(region, "CreateResourceMetricsConfiguration", "{\"ResourceArn\":\"" + group + "\"}")
                    .then().statusCode(200);
        }

        RequestScopes.runAs(ACCOUNT, region, () -> groupDeleted.fire(new ReplicationGroupDeleted(arn)));

        json(region, "GetResourceMetricsConfiguration", "{\"ResourceArn\":\"" + arn + "\"}")
                .then().statusCode(404);
        json(region, "DeleteResourceMetricsConfiguration", "{\"ResourceArn\":\"" + kept + "\"}")
                .then().statusCode(200);
    }

    private static String group(String region, String name) {
        return "arn:aws:elasticache:" + region + ":" + ACCOUNT + ":replicationgroup:" + name;
    }

    private static void assertValidationError(Response response, String message) {
        response.then().statusCode(400)
                .header("x-amzn-query-error", "ValidationError;Sender")
                .body("__type", equalTo("com.amazon.coral.validate#ValidationException"))
                .body("message", equalTo(message));
    }

    private static Response json(String region, String operation, String body) {
        return given().contentType("application/x-amz-json-1.0")
                .header("Authorization", auth(region))
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body(body).post("/");
    }

    private static Response query(String region, Map<String, String> params) {
        return given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(region))
                .formParams(params).formParam("Version", "2010-08-01")
                .post("/");
    }

    private static Response cbor(String region, String operation, Map<String, Object> body) throws Exception {
        return given().contentType("application/cbor").accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor")
                .header("Authorization", auth(region))
                .body(CBOR.writeValueAsBytes(body))
                .post("/service/GraniteServiceVersion20100801/operation/" + operation);
    }

    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261204/" + region
                + "/monitoring/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
