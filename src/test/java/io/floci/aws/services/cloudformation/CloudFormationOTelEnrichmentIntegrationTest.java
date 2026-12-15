package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.GetOTelEnrichmentResponse;
import software.amazon.awssdk.services.cloudwatch.model.OTelEnrichmentMetricSelector;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::ObservabilityAdmin::TelemetryEnrichment} and {@code AWS::CloudWatch::OTelEnrichment}, the account's
 * resource tags for telemetry and its OTel enrichment as stack resources, each test in a Region of its own.
 */
@QuarkusTest
class CloudFormationOTelEnrichmentIntegrationTest {
    // An account of its own, so no other test starts or stops either feature in it.
    private static final String ACCOUNT = "696969696969";
    private static final String TELEMETRY = """
            "Tags": {"Type": "AWS::ObservabilityAdmin::TelemetryEnrichment", "Properties": {"Scope": "ACCOUNT"}}""";

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theStackStartsBothFeaturesUpdatesTheFiltersInPlaceAndStopsBothOnDelete() {
        String region = "eu-north-1";
        String stack = "cfn-otel-enrichment-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent"]}],
                        "ExcludeFilters": [{"Namespace": "AWS/EC2"}]""", ""), "CREATE_COMPLETE");

                assertEquals("ACCOUNT", CfnStackWaits.output(created, "TagsRef"));
                assertEquals("RUNNING", CfnStackWaits.output(created, "TagsStatus"));
                assertEquals(ACCOUNT, CfnStackWaits.output(created, "EnrichmentRef"));
                assertEquals(ACCOUNT, CfnStackWaits.output(created, "EnrichmentAccount"));
                assertEquals("RUNNING", CfnStackWaits.output(created, "EnrichmentStatus"));
                telemetryStatus(region).then().statusCode(200).body("Status", equalTo("Running"));
                GetOTelEnrichmentResponse running = cloudWatch.getOTelEnrichment(request -> { });
                assertEquals("Running", running.statusAsString());
                assertEquals(List.of(selector("AWS/SQS", "NumberOfMessagesSent")), running.includeFilters());
                assertEquals(List.of(selector("AWS/EC2")), running.excludeFilters());

                CfnStackWaits.updateStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": "AWS/Lambda"}]""", ""), "UPDATE_COMPLETE");
                GetOTelEnrichmentResponse updated = cloudWatch.getOTelEnrichment(request -> { });
                assertEquals(List.of(selector("AWS/Lambda")), updated.includeFilters());
                assertFalse(updated.hasExcludeFilters() && !updated.excludeFilters().isEmpty(),
                        "a list the template drops is cleared: " + updated.excludeFilters());
                assertEquals(running.createdAt(), updated.createdAt());

                CfnStackWaits.updateStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": "AWS/Lambda"}],
                        "ExcludeFilters": [{"Namespace": "AWS/EBS"}]""", ""), "UPDATE_COMPLETE");
                assertEquals(List.of(selector("AWS/EBS")),
                        cloudWatch.getOTelEnrichment(request -> { }).excludeFilters());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertEquals("Stopped", cloudWatch.getOTelEnrichment(request -> { }).statusAsString());
            telemetryStatus(region).then().statusCode(200).body("Status", equalTo("Stopped"));
        }
    }

    @Test
    void aFilterReadingAReplacedResourceTakesItsNewValue() {
        String region = "ap-southeast-3";
        String stack = "cfn-otel-enrichment-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": {"Ref": "Source"}}]""", source("CustomA")),
                        "CREATE_COMPLETE");
                assertEquals(List.of(selector("CustomA")),
                        cloudWatch.getOTelEnrichment(request -> { }).includeFilters());

                // A new Name replaces the parameter, so the filter's Ref, unchanged in the template, reads a new name.
                CfnStackWaits.updateStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": {"Ref": "Source"}}]""", source("CustomB")),
                        "UPDATE_COMPLETE");
                assertEquals(List.of(selector("CustomB")),
                        cloudWatch.getOTelEnrichment(request -> { }).includeFilters());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void enrichmentNeedsResourceTagsOnTelemetryRunningFirst() {
        String region = "eu-west-3";
        String stack = "cfn-otel-enrichment-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, """
                        {"Resources": {"Enrichment": {"Type": "AWS::CloudWatch::OTelEnrichment"}}}""",
                        "ROLLBACK_COMPLETE");
                assertReason(cfn, stack, "Enrichment", "CREATE_FAILED",
                        "Before calling this operation, you must enable resource tags on telemetry for your account.");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aCreateWhileEitherFeatureRunsFailsAsAlreadyExistsAndLeavesItRunning() {
        String region = "ap-south-2";
        String telemetryStack = "cfn-telemetry-enrichment-" + UUID.randomUUID();
        String enrichmentStack = "cfn-otel-enrichment-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                observabilityAdmin(region, "/StartTelemetryEnrichment").then().statusCode(202);
                cloudWatch.startOTelEnrichment(request -> request.includeFilters(selector("AWS/EBS")));
                try {
                    CfnStackWaits.createStack(cfn, telemetryStack, "{\"Resources\": {" + TELEMETRY + "}}",
                            "ROLLBACK_COMPLETE");
                    assertReason(cfn, telemetryStack, "Tags", "CREATE_FAILED", "Resource of type"
                            + " 'AWS::ObservabilityAdmin::TelemetryEnrichment' with identifier 'ACCOUNT' already"
                            + " exists.");
                    CfnStackWaits.createStack(cfn, enrichmentStack, """
                            {"Resources": {"Enrichment": {"Type": "AWS::CloudWatch::OTelEnrichment"}}}""",
                            "ROLLBACK_COMPLETE");
                    assertReason(cfn, enrichmentStack, "Enrichment", "CREATE_FAILED", "Resource of type"
                            + " 'AWS::CloudWatch::OTelEnrichment' with identifier '" + ACCOUNT + "' already exists.");
                } finally {
                    CfnStackWaits.deleteStack(cfn, telemetryStack);
                    CfnStackWaits.deleteStack(cfn, enrichmentStack);
                }

                telemetryStatus(region).then().statusCode(200).body("Status", equalTo("Running"));
                GetOTelEnrichmentResponse kept = cloudWatch.getOTelEnrichment(request -> { });
                assertEquals("Running", kept.statusAsString());
                assertEquals(List.of(selector("AWS/EBS")), kept.includeFilters());
            } finally {
                cloudWatch.stopOTelEnrichment(request -> { });
                observabilityAdmin(region, "/StopTelemetryEnrichment").then().statusCode(202);
            }
        }
    }

    @Test
    void aFailedUpdatePutsThePreviousFiltersBack() {
        String region = "ca-west-1";
        String stack = "cfn-otel-enrichment-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": "AWS/SQS"}],
                        "ExcludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent"]}]""",
                        ""), "CREATE_COMPLETE");
                GetOTelEnrichmentResponse before = cloudWatch.getOTelEnrichment(request -> { });

                CfnStackWaits.updateStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": "AWS/Lambda"}]""",
                        CfnStackWaits.failingResourceAfter("Enrichment")), "UPDATE_ROLLBACK_COMPLETE");

                GetOTelEnrichmentResponse after = cloudWatch.getOTelEnrichment(request -> { });
                assertEquals(before.statusAsString(), after.statusAsString());
                assertEquals(before.includeFilters(), after.includeFilters());
                assertEquals(before.excludeFilters(), after.excludeFilters());
                assertEquals(before.createdAt(), after.createdAt());

                // 60 and 41 selectors pass the schema's 100 a list, and the service refuses 101 across both.
                CfnStackWaits.updateStack(cfn, stack, template("\"IncludeFilters\": [" + selectors("Include", 60)
                        + "], \"ExcludeFilters\": [" + selectors("Exclude", 41) + "]", ""), "UPDATE_ROLLBACK_COMPLETE");
                assertReason(cfn, stack, "Enrichment", "UPDATE_FAILED",
                        "A maximum of 100 filters is allowed across IncludeFilters and ExcludeFilters combined.");
                assertEquals(before.includeFilters(), cloudWatch.getOTelEnrichment(request -> { }).includeFilters());

                // Two selectors for one namespace pass the schema's unique items, being different, and the service
                // refuses them.
                CfnStackWaits.updateStack(cfn, stack, template("""
                        "IncludeFilters": [{"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent"]},
                          {"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesReceived"]}]""", ""),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertReason(cfn, stack, "Enrichment", "UPDATE_FAILED", "rejects more than one selector for the "
                        + "same namespace within a direction.");
                assertEquals(before.includeFilters(), cloudWatch.getOTelEnrichment(request -> { }).includeFilters());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("invalidResources")
    void aResourceTheSchemaRefusesFailsWithTheValidationsMessage(String resource, String reason) {
        String region = "sa-east-1";
        String stack = "cfn-otel-enrichment-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, "{\"Resources\": {\"Invalid\": " + resource + "}}",
                        "ROLLBACK_COMPLETE");
                assertReason(cfn, stack, "Invalid", "CREATE_FAILED", reason);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            telemetryStatus(region).then().statusCode(404);
        }
    }

    static Stream<Arguments> invalidResources() {
        return Stream.of(
                Arguments.of("""
                        {"Type": "AWS::ObservabilityAdmin::TelemetryEnrichment", "Properties": {"Scope": "REGION"}}""",
                        "Model validation failed (#/Scope: failed validation constraint for keyword [enum])"),
                Arguments.of("""
                        {"Type": "AWS::ObservabilityAdmin::TelemetryEnrichment"}""",
                        "required key [Scope] not found"),
                Arguments.of("""
                        {"Type": "AWS::CloudWatch::OTelEnrichment", "Properties": {"IncludeFilters": "AWS/SQS"}}""",
                        "Property [IncludeFilters] expected type: JSONArray, found: String"),
                Arguments.of("""
                        {"Type": "AWS::CloudWatch::OTelEnrichment",
                         "Properties": {"ExcludeFilters": [{"MetricNames": ["CPUUtilization"]}]}}""",
                        "required key [Namespace] not found"),
                Arguments.of("""
                        {"Type": "AWS::CloudWatch::OTelEnrichment",
                         "Properties": {"IncludeFilters": [{"Namespace": ":AWS/SQS"}]}}""",
                        "failed validation constraint for keyword [pattern]"),
                Arguments.of("""
                        {"Type": "AWS::CloudWatch::OTelEnrichment",
                         "Properties": {"IncludeFilters": [{"Namespace": "AWS/SQS"}, {"Namespace": "AWS/SQS"}]}}""",
                        "Model validation failed (#/IncludeFilters: array items are not unique)"),
                Arguments.of("""
                        {"Type": "AWS::CloudWatch::OTelEnrichment", "Properties": {"IncludeFilters": [
                          {"Namespace": "AWS/SQS", "MetricNames": ["NumberOfMessagesSent", "NumberOfMessagesSent"]}]}}""",
                        "Model validation failed (#/IncludeFilters/0/MetricNames: array items are not unique)"));
    }

    /** Both resources, the enrichment with {@code filters} after resource tags for telemetry, then {@code more}. */
    private static String template(String filters, String more) {
        return """
                {"Resources": {
                  %s,
                  "Enrichment": {"Type": "AWS::CloudWatch::OTelEnrichment", "DependsOn": "Tags",
                                 "Properties": {%s}}%s},
                 "Outputs": {
                  "TagsRef": {"Value": {"Ref": "Tags"}},
                  "TagsStatus": {"Value": {"Fn::GetAtt": ["Tags", "Status"]}},
                  "EnrichmentRef": {"Value": {"Ref": "Enrichment"}},
                  "EnrichmentAccount": {"Value": {"Fn::GetAtt": ["Enrichment", "AccountId"]}},
                  "EnrichmentStatus": {"Value": {"Fn::GetAtt": ["Enrichment", "Status"]}}}}
                """.formatted(TELEMETRY, filters, more);
    }

    /** An SSM parameter named {@code name}, whose {@code Ref} is that name. */
    private static String source(String name) {
        return """
                ,
                "Source": {"Type": "AWS::SSM::Parameter",
                           "Properties": {"Name": "%s", "Type": "String", "Value": "v"}}""".formatted(name);
    }

    private static String selectors(String prefix, int count) {
        return IntStream.range(0, count).mapToObj(i -> "{\"Namespace\": \"" + prefix + i + "\"}")
                .collect(Collectors.joining(", "));
    }

    private static OTelEnrichmentMetricSelector selector(String namespace, String... metricNames) {
        return OTelEnrichmentMetricSelector.builder().namespace(namespace)
                .metricNames(metricNames.length == 0 ? null : List.of(metricNames)).build();
    }

    private static void assertReason(CloudFormationClient cfn, String stack, String logicalId, String status,
                                     String expected) {
        List<StackEvent> events = cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents();
        String reason = events.stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + status + " event for " + logicalId + ": " + events));
        assertTrue(reason.contains(expected), "reason " + reason + " lacks " + expected);
    }

    private static Response telemetryStatus(String region) {
        return observabilityAdmin(region, "/GetTelemetryEnrichmentStatus");
    }

    private static Response observabilityAdmin(String region, String path) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261204/" + region
                        + "/observabilityadmin/aws4_request, SignedHeaders=host, Signature=abc")
                .contentType("application/json").body("{}")
                .when().post(path);
    }
}
