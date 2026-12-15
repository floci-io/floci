package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.ResourceMetricSelection;
import software.amazon.awssdk.services.cloudwatch.model.ResourceMetricsConfiguration;
import software.amazon.awssdk.services.cloudwatch.model.ResourceNotFoundException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::CloudWatch::ResourceMetricsConfiguration}, the detailed monitoring configuration of a replication group
 * as a stack resource, each test in a Region of its own.
 */
@QuarkusTest
class CloudFormationResourceMetricsConfigurationIntegrationTest {
    // An account of its own, so no other test configures the same ARNs.
    private static final String ACCOUNT = "848484848484";

    @Test
    void theStackConfiguresTheGroupUpdatesInPlaceReplacesOnANewArnAndDeletesOnDelete() {
        String region = "eu-north-1";
        String stack = "cfn-resource-metrics-" + UUID.randomUUID();
        String first = group(region, "first");
        String second = group(region, "second");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, template(first, """
                        , "MetricSelections": [{"IncludeMetrics": ["valkey.memory.used"]}]""", ""), "CREATE_COMPLETE");

                ResourceMetricsConfiguration configured = get(cloudWatch, first);
                assertEquals(first, CfnStackWaits.output(created, "ConfigRef"));
                assertEquals(configured.createdAt(), Instant.parse(CfnStackWaits.output(created, "ConfigCreatedAt")));
                assertEquals(configured.updatedAt(), Instant.parse(CfnStackWaits.output(created, "ConfigUpdatedAt")));
                assertEquals(List.of(selection("valkey.memory.used")), configured.metricSelections());

                Stack dropped = CfnStackWaits.updateStack(cfn, stack, template(first, "", ""), "UPDATE_COMPLETE");
                ResourceMetricsConfiguration everything = get(cloudWatch, first);
                assertFalse(everything.hasMetricSelections(), "a dropped list collects every detailed metric");
                assertEquals(configured.createdAt(), everything.createdAt());
                assertEquals(everything.updatedAt(), Instant.parse(CfnStackWaits.output(dropped, "ConfigUpdatedAt")));

                Stack replaced = CfnStackWaits.updateStack(cfn, stack, template(second, """
                        , "MetricSelections": [{"IncludeMetrics": ["valkey.keyspace.hits"]}]""", ""),
                        "UPDATE_COMPLETE");
                assertEquals(second, CfnStackWaits.output(replaced, "ConfigRef"));
                assertEquals(List.of(selection("valkey.keyspace.hits")), get(cloudWatch, second).metricSelections());
                assertGone(cloudWatch, first);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertGone(cloudWatch, second);
        }
    }

    @Test
    void aSelectionReadingAReplacedResourceTakesItsNewValue() {
        String region = "ap-southeast-3";
        String stack = "cfn-resource-metrics-" + UUID.randomUUID();
        String arn = group(region, "source");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, template(arn, """
                        , "MetricSelections": [{"IncludeMetrics": [{"Ref": "Source"}]}]""", source("metric.a")),
                        "CREATE_COMPLETE");
                assertEquals(List.of(selection("metric.a")), get(cloudWatch, arn).metricSelections());

                CfnStackWaits.updateStack(cfn, stack, template(arn, """
                        , "MetricSelections": [{"IncludeMetrics": [{"Ref": "Source"}]}]""", source("metric.b")),
                        "UPDATE_COMPLETE");
                assertEquals(List.of(selection("metric.b")), get(cloudWatch, arn).metricSelections());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aFailedUpdatePutsThePreviousSelectionsAndArnBack() {
        String region = "ca-west-1";
        String stack = "cfn-resource-metrics-" + UUID.randomUUID();
        String arn = group(region, "kept");
        String other = group(region, "rolled-back");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, template(arn, """
                        , "MetricSelections": [{"IncludeMetrics": ["valkey.memory.used"]}]""", ""), "CREATE_COMPLETE");
                ResourceMetricsConfiguration before = get(cloudWatch, arn);

                CfnStackWaits.updateStack(cfn, stack, template(arn, """
                        , "MetricSelections": [{"IncludeMetrics": ["valkey.keyspace.hits"]}]""",
                        CfnStackWaits.failingResourceAfter("Config")), "UPDATE_ROLLBACK_COMPLETE");
                ResourceMetricsConfiguration restored = get(cloudWatch, arn);
                assertEquals(before.metricSelections(), restored.metricSelections());
                assertEquals(before.createdAt(), restored.createdAt());

                CfnStackWaits.updateStack(cfn, stack, template(other, "",
                        CfnStackWaits.failingResourceAfter("Config")), "UPDATE_ROLLBACK_COMPLETE");
                assertGone(cloudWatch, other);
                assertEquals(before.metricSelections(), get(cloudWatch, arn).metricSelections());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertGone(cloudWatch, arn);
        }
    }

    @Test
    void aCreateForAConfiguredArnFailsAsAlreadyExistsAndLeavesTheConfigurationInPlace() {
        String region = "me-central-1";
        String stack = "cfn-resource-metrics-" + UUID.randomUUID();
        String arn = group(region, "taken");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            cloudWatch.createResourceMetricsConfiguration(request -> request.resourceArn(arn)
                    .metricSelections(selection("valkey.memory.used")));
            try {
                CfnStackWaits.createStack(cfn, stack, template(arn, "", ""), "ROLLBACK_COMPLETE");
                assertEquals("Resource of type 'AWS::CloudWatch::ResourceMetricsConfiguration' with identifier '"
                        + arn + "' already exists.", CfnStackWaits.failedResourceReason(stack, authorization(region)));
                assertEquals(List.of(selection("valkey.memory.used")), get(cloudWatch, arn).metricSelections());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
                cloudWatch.deleteResourceMetricsConfiguration(request -> request.resourceArn(arn));
            }
        }
    }

    @Test
    void aReplacedConfigurationAlreadyGoneIsTakenAsDeleted() {
        String region = "il-central-1";
        String stack = "cfn-resource-metrics-" + UUID.randomUUID();
        String gone = group(region, "gone");
        String next = group(region, "next");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(region));
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT,
                     Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, template(gone, "", ""), "CREATE_COMPLETE");
                cloudWatch.deleteResourceMetricsConfiguration(request -> request.resourceArn(gone));

                CfnStackWaits.updateStack(cfn, stack, template(next, "", ""), "UPDATE_COMPLETE");

                List<StackEvent> failed = cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents()
                        .stream().filter(event -> "DELETE_FAILED".equals(event.resourceStatusAsString())).toList();
                assertEquals(List.of(), failed, "the cleanup takes the missing configuration as deleted");
                get(cloudWatch, next);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("invalidResources")
    void aResourceTheModelOrCloudWatchRefusesFailsWithItsMessage(String properties, String reason) {
        String region = "sa-east-1";
        String stack = "cfn-resource-metrics-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.of(region))) {
            try {
                CfnStackWaits.createStack(cfn, stack, """
                        {"Resources": {"Config": {"Type": "AWS::CloudWatch::ResourceMetricsConfiguration",
                                                  "Properties": %s}}}""".formatted(properties), "ROLLBACK_COMPLETE");
                String failure = CfnStackWaits.failedResourceReason(stack, authorization(region));
                assertTrue(failure.contains(reason), "reason " + failure + " lacks " + reason);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    static Stream<Arguments> invalidResources() {
        return Stream.of(
                Arguments.of("{}", "required key [ResourceArn] not found"),
                Arguments.of("{\"ResourceArn\": \"replicationgroup:not-an-arn\"}",
                        "failed validation constraint for keyword [pattern]"),
                Arguments.of("""
                        {"ResourceArn": "arn:aws:elasticache:sa-east-1:848484848484:replicationgroup:g",
                         "MetricSelections": [{}]}""", "required key [IncludeMetrics] not found"),
                Arguments.of("{\"ResourceArn\": \"arn:aws:dynamodb:sa-east-1:848484848484:table/orders\"}",
                        "Unsupported resource type"),
                Arguments.of("""
                        {"ResourceArn": "arn:aws:elasticache:sa-east-1:848484848484:replicationgroup:g",
                         "CreatedAt": "2026-12-04T10:00:00Z"}""",
                        "CreatedAt is a ReadOnly property which cannot be specified in the template"));
    }

    /** The configuration of {@code arn}, with {@code properties} after its ARN, then {@code more} resources. */
    private static String template(String arn, String properties, String more) {
        return """
                {"Resources": {
                  "Config": {"Type": "AWS::CloudWatch::ResourceMetricsConfiguration",
                             "Properties": {"ResourceArn": "%s"%s}}%s},
                 "Outputs": {
                  "ConfigRef": {"Value": {"Ref": "Config"}},
                  "ConfigCreatedAt": {"Value": {"Fn::GetAtt": ["Config", "CreatedAt"]}},
                  "ConfigUpdatedAt": {"Value": {"Fn::GetAtt": ["Config", "UpdatedAt"]}}}}
                """.formatted(arn, properties, more);
    }

    /** An SSM parameter named {@code name}, whose {@code Ref} is that name. */
    private static String source(String name) {
        return """
                ,
                "Source": {"Type": "AWS::SSM::Parameter",
                           "Properties": {"Name": "%s", "Type": "String", "Value": "v"}}""".formatted(name);
    }

    private static String group(String region, String name) {
        return "arn:aws:elasticache:" + region + ":" + ACCOUNT + ":replicationgroup:" + name;
    }

    private static ResourceMetricSelection selection(String metric) {
        return ResourceMetricSelection.builder().includeMetrics(metric).build();
    }

    private static ResourceMetricsConfiguration get(CloudWatchClient cloudWatch, String arn) {
        return cloudWatch.getResourceMetricsConfiguration(request -> request.resourceArn(arn))
                .resourceMetricsConfiguration();
    }

    private static void assertGone(CloudWatchClient cloudWatch, String arn) {
        assertThrows(ResourceNotFoundException.class, () -> get(cloudWatch, arn), arn);
    }

    private static String authorization(String region) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261204/" + region
                + "/cloudformation/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
