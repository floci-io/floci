package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.CachePolicy;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * Each row proves that rollback restores a resource's previous configuration after an in-place update.
 * Any property the update adds must be gone again after rollback.
 */
@QuarkusTest
class CloudFormationRollbackReplayIntegrationTest {
    @InjectSpy
    CloudFrontService cloudFrontService;

    private static final String TEMPLATE = """
            {"Resources": {
              "Subject": {"Type": "%s", "Properties": %s}%s%s
            }}
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("resources")
    void failedUpdateRestoresPreviousConfiguration(
            String resourceType, String beforeProperties, String updateProperties, String supportingResources,
            Function<String, ?> readConfiguration, String addedValue) {
        String stackName = "rollback-" + resourceType.replace("::", "-") + "-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            String createTemplate = TEMPLATE.formatted(resourceType, beforeProperties, supportingResources, "");
            CfnStackWaits.createStack(cfn, stackName, createTemplate, "CREATE_COMPLETE");
            try {
                String physicalId = CfnRequests.physicalIdUnauthenticated(stackName, "Subject");
                Object originalConfiguration = readConfiguration.apply(physicalId);
                assertNotNull(originalConfiguration, "Original configuration");

                String updateTemplate = TEMPLATE.formatted(resourceType, updateProperties, supportingResources,
                        CfnStackWaits.failingResourceAfter("Subject"));
                CfnStackWaits.updateStack(cfn, stackName, updateTemplate, "UPDATE_ROLLBACK_COMPLETE");

                assertTrue(cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents()
                        .reversed().stream()
                        .takeWhile(event -> !"UPDATE_ROLLBACK_IN_PROGRESS".equals(event.resourceStatusAsString()))
                        .anyMatch(event -> "Subject".equals(event.logicalResourceId())
                                && physicalId.equals(event.physicalResourceId())
                                && "UPDATE_COMPLETE".equals(event.resourceStatusAsString())),
                        "The resource reached UPDATE_COMPLETE before the rollback");
                assertEquals(physicalId, CfnRequests.physicalIdUnauthenticated(stackName, "Subject"));
                assertEquals(originalConfiguration, readConfiguration.apply(physicalId), "Restored configuration");

                CfnStackWaits.updateStack(cfn, stackName,
                        TEMPLATE.formatted(resourceType, updateProperties, supportingResources, ""), "UPDATE_COMPLETE");
                assertTrue(readConfiguration.apply(CfnRequests.physicalIdUnauthenticated(stackName, "Subject"))
                        .toString().contains(addedValue), "The update without a failure applies " + addedValue);
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    @Test
    void rollbackRestoresResourcesInTheReverseOfTheUpdateOrder() {
        String stackName = "rollback-order-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Conditions": {"UseControl": {"Fn::Equals": ["%s", "on"]}}, "Resources": {
                  "Dist": {"Type": "AWS::CloudFront::Distribution", "Properties": {"DistributionConfig": {
                    "Enabled": true,
                    "Origins": [{"Id": "o", "DomainName": "b.s3.amazonaws.com", "S3OriginConfig": {"OriginAccessIdentity": ""},
                      "OriginAccessControlId": {"Fn::If": ["UseControl", {"Ref": "Control"}, {"Ref": "AWS::NoValue"}]}}],
                    "DefaultCacheBehavior": {"TargetOriginId": "o", "ViewerProtocolPolicy": "allow-all"}}}},
                  "Control": {"Type": "AWS::CloudFront::OriginAccessControl", "Properties": {"OriginAccessControlConfig": {
                    "Name": {"Ref": "AWS::StackName"}, "SigningProtocol": "sigv4", "SigningBehavior": "always",
                    "OriginAccessControlOriginType": "%s"}}}%s
                }}
                """;
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, template.formatted("on", "s3", ""), "CREATE_COMPLETE");
            try {
                String failing = CfnStackWaits.failingResourceAfter("Control")
                        .replace("\"Control\"", "[\"Dist\", \"Control\"]");
                CfnStackWaits.updateStack(cfn, stackName, template.formatted("off", "lambda", failing),
                        "UPDATE_ROLLBACK_COMPLETE");
                String controlId = CfnRequests.physicalIdUnauthenticated(stackName, "Control");
                assertTrue(cloudFrontConfiguration("distribution", "DistributionConfig")
                        .apply(CfnRequests.physicalIdUnauthenticated(stackName, "Dist")).toString().contains(controlId),
                        "Distribution uses the control again");
                assertTrue(cloudFrontConfiguration("origin-access-control", "OriginAccessControlConfig")
                        .apply(controlId).toString().contains("text=s3"), "Control type restored");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    @ParameterizedTest(name = "delete of the new object fails: {0}")
    @ValueSource(booleans = {false, true})
    void rollbackFailsWhenTheOriginalWasDeletedAfterItsUpdate(boolean newObjectDeleteFails) {
        String stackName = "rollback-gone-" + Long.toString(System.nanoTime(), 36);
        Object[] row = resources().findFirst().orElseThrow().get();
        AtomicBoolean deleted = new AtomicBoolean();
        AtomicBoolean deleteFailed = new AtomicBoolean();
        doAnswer(call -> {
            if (newObjectDeleteFails && deleted.get() && deleteFailed.compareAndSet(false, true)) {
                throw new IllegalStateException("delete of the new object fails once");
            }
            return call.callRealMethod();
        }).when(cloudFrontService).deleteCachePolicy(anyString(), any());
        doAnswer(call -> {
            Object updated = call.callRealMethod();
            if (!deleted.get()) {
                cloudFrontService.deleteCachePolicy(call.getArgument(0), ((CachePolicy) updated).getEtag());
                deleted.set(true);
            }
            return updated;
        }).when(cloudFrontService).updateCachePolicy(anyString(), anyString(), any());
        try (CloudFormationClient cfn =
                     AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stackName, TEMPLATE.formatted(row[0], row[1], "", ""), "CREATE_COMPLETE");
            try {
                String template = TEMPLATE.formatted(row[0], row[2], "", CfnStackWaits.failingResourceAfter("Subject"));
                cfn.updateStack(request -> request.stackName(stackName).templateBody(template));
                CfnStackWaits.StackState result = CfnStackWaits.awaitTerminal(stackName);
                assertTrue(deleted.get(), "The original was deleted after its update");
                assertEquals("UPDATE_ROLLBACK_FAILED", result.status(), "Rollback to a deleted original");
                assertEquals(newObjectDeleteFails, deleteFailed.get(), "The delete of the new object failed once");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
            assertTrue(cloudFrontService.listCachePolicies(null, 1000).stream()
                    .noneMatch(policy -> stackName.equals(policy.getName())), "No policy of the stack is left");
        }
    }

    private static Stream<Arguments> resources() {
        return Stream.of(cloudFrontResources(), iotResources(), wafResources()).flatMap(Function.identity());
    }

    private static Stream<Arguments> cloudFrontResources() {
        String cachePolicy = """
                {"CachePolicyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "DefaultTTL": %d,
                  "MinTTL": 0,
                  "MaxTTL": 300,
                  "ParametersInCacheKeyAndForwardedToOrigin": {
                    "EnableAcceptEncodingGzip": false,
                    "CookiesConfig": {"CookieBehavior": "none"},
                    "HeadersConfig": {"HeaderBehavior": "none"},
                    "QueryStringsConfig": {"QueryStringBehavior": "none"}
                  }%s
                }}""";
        String distribution = """
                {"DistributionConfig": {
                  "Enabled": true,
                  "Comment": "%s",
                  "Origins": [{
                    "Id": "origin",
                    "DomainName": "origin.example.test",
                    "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                  }],
                  "DefaultCacheBehavior": {
                    "TargetOriginId": "origin",
                    "ViewerProtocolPolicy": "redirect-to-https"
                  }%s
                }}""";
        String keyGroup = """
                {"KeyGroupConfig": {
                  "Name": {"Fn::Sub": "${AWS::StackName}%s"},
                  "Items": [{"Ref": "Key"}]%s
                }}""";
        String publicKey = """
                {"PublicKeyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "CallerReference": {"Ref": "AWS::StackName"},
                  "EncodedKey": "-----BEGIN PUBLIC KEY-----\\nMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtPINCE+SWDStHthVbH3EANZmV0Sd\\n\
                Uk8h257ywg6Q5zz7ker4BZdT4wI2bO+f8qxqDVl7UWnUPZs5oe6pbf/5aw==\\n-----END PUBLIC KEY-----\\n"%s
                }}""";
        String keyResource = """
                , "Key": {"Type": "AWS::CloudFront::PublicKey", "Properties": %s}
                """.formatted(publicKey.formatted(""));
        String originAccessControl = """
                {"OriginAccessControlConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "SigningProtocol": "sigv4",
                  "OriginAccessControlOriginType": "s3",
                  "SigningBehavior": "%s"%s
                }}""";
        String originRequestPolicy = """
                {"OriginRequestPolicyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "HeadersConfig": {"HeaderBehavior": "none"},
                  "QueryStringsConfig": {"QueryStringBehavior": "none"},
                  "CookiesConfig": {"CookieBehavior": "%s"}%s
                }}""";
        String responseHeadersPolicy = """
                {"ResponseHeadersPolicyConfig": {
                  "Name": {"Ref": "AWS::StackName"},
                  "SecurityHeadersConfig": {"ContentTypeOptions": {"Override": %s}}%s
                }}""";

        String addedComment = ", \"Comment\": \"added\"";
        return Stream.of(
                Arguments.of("AWS::CloudFront::CachePolicy",
                        cachePolicy.formatted(30, ""),
                        cachePolicy.formatted(60, addedComment),
                        "", cloudFrontConfiguration("cache-policy", "CachePolicyConfig"), "added"),
                Arguments.of("AWS::CloudFront::Distribution",
                        distribution.formatted("before", ""),
                        distribution.formatted("after", ", \"DefaultRootObject\": \"index.html\""),
                        "", cloudFrontConfiguration("distribution", "DistributionConfig"), "index.html"),
                Arguments.of("AWS::CloudFront::KeyGroup",
                        keyGroup.formatted("", ""),
                        keyGroup.formatted("-updated", addedComment),
                        keyResource, cloudFrontConfiguration("key-group", "KeyGroupConfig"), "added"),
                Arguments.of("AWS::CloudFront::OriginAccessControl",
                        originAccessControl.formatted("always", ""),
                        originAccessControl.formatted("never", ", \"Description\": \"added\""),
                        "", cloudFrontConfiguration("origin-access-control", "OriginAccessControlConfig"), "added"),
                Arguments.of("AWS::CloudFront::OriginRequestPolicy",
                        originRequestPolicy.formatted("none", ""),
                        originRequestPolicy.formatted("all", addedComment),
                        "", cloudFrontConfiguration("origin-request-policy", "OriginRequestPolicyConfig"), "added"),
                Arguments.of("AWS::CloudFront::PublicKey",
                        publicKey.formatted(""),
                        publicKey.formatted(addedComment),
                        "", cloudFrontConfiguration("public-key", "PublicKeyConfig"), "added"),
                Arguments.of("AWS::CloudFront::ResponseHeadersPolicy",
                        responseHeadersPolicy.formatted(true, ""),
                        responseHeadersPolicy.formatted(false, addedComment),
                        "", cloudFrontConfiguration("response-headers-policy", "ResponseHeadersPolicyConfig"), "added"));
    }

    private static Stream<Arguments> iotResources() {
        String policy = """
                {"PolicyDocument": {
                  "Version": "2012-10-17",
                  "Statement": [{"Effect": "Allow", "Action": "iot:%s", "Resource": "*"}]
                }%s}""";
        String thing = """
                {"AttributePayload": {"Attributes": {"SerialNumber": "%s"%s}}}""";
        String topicRule = """
                {"TopicRulePayload": {
                  "Sql": "SELECT * FROM '%s'",
                  "Actions": [{"Sqs": {"QueueUrl": {"Ref": "Queue"}, "RoleArn": {"Fn::GetAtt": ["RuleRole", "Arn"]}}}]%s
                }}""";
        String ruleResources = """
                , "Queue": {"Type": "AWS::SQS::Queue"},
                "RuleRole": {"Type": "AWS::IAM::Role", "Properties": {
                  "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                    {"Effect": "Allow", "Principal": {"Service": "iot.amazonaws.com"}, "Action": "sts:AssumeRole"}
                  ]}
                }}""";
        return Stream.of(
                Arguments.of("AWS::IoT::Policy",
                        policy.formatted("Connect", ""),
                        policy.formatted("Publish", ", \"Tags\": [{\"Key\": \"stack\", \"Value\": \"added\"}]"),
                        "", iotConfiguration("policies", "policyArn", "defaultVersionId"), "Publish"),
                Arguments.of("AWS::IoT::Thing",
                        thing.formatted("SN-1", ""),
                        thing.formatted("SN-2", ", \"Location\": \"lab\""),
                        "", iotConfiguration("things", "thingArn", "version", "lastModifiedDate"), "SN-2"),
                Arguments.of("AWS::IoT::TopicRule",
                        topicRule.formatted("rollback/before", ""),
                        topicRule.formatted("rollback/after", ", \"Description\": \"added\""),
                        ruleResources, iotConfiguration("rules", "ruleArn"), "rollback/after"));
    }

    private static Stream<Arguments> wafResources() {
        String ipSet = """
                {"Scope": "REGIONAL", "IPAddressVersion": "IPV4", "Addresses": ["%s"]%s}""";
        String webAcl = """
                {"Scope": "REGIONAL", "DefaultAction": {"%s": {}},
                 "VisibilityConfig": {"SampledRequestsEnabled": true, "CloudWatchMetricsEnabled": true,
                                      "MetricName": {"Ref": "AWS::StackName"}}%s}""";
        String addedDescription = ", \"Description\": \"added\"";
        return Stream.of(
                Arguments.of("AWS::WAFv2::IPSet",
                        ipSet.formatted("192.0.2.0/24", ""),
                        ipSet.formatted("198.51.100.0/24", addedDescription),
                        "", wafConfiguration("IPSet"), "198.51.100.0/24"),
                Arguments.of("AWS::WAFv2::WebACL",
                        webAcl.formatted("Allow", ""),
                        webAcl.formatted("Block", addedDescription),
                        "", wafConfiguration("WebACL"), "Block"));
    }

    private static Function<String, List<Map<String, Object>>> iotConfiguration(
            String path, String arnField, String... changingFields) {
        return physicalId -> {
            Map<String, Object> configuration = given().get("/" + path + "/" + physicalId)
                    .then().statusCode(200).extract().jsonPath().getMap("$");
            for (String field : changingFields) {
                configuration.remove(field);
            }
            Map<String, Object> tags = given().queryParam("resourceArn", configuration.get(arnField))
                    .get("/tags").then().statusCode(200).extract().jsonPath().getMap("$");
            return List.of(configuration, tags);
        };
    }

    private static Function<String, List<Map<String, Object>>> wafConfiguration(String type) {
        return physicalId -> {
            String[] idParts = physicalId.split("\\|");
            Map<String, Object> response = wafRead("Get" + type, """
                    {"Name": "%s", "Id": "%s", "Scope": "%s"}""".formatted(idParts[0], idParts[1], idParts[2]));
            response.remove("LockToken");
            Map<?, ?> resource = (Map<?, ?>) response.get(type);
            Map<String, Object> tags = wafRead("ListTagsForResource", """
                    {"ResourceARN": "%s"}""".formatted(resource.get("ARN")));
            return List.of(response, tags);
        };
    }

    private static Map<String, Object> wafRead(String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSWAF_20190729." + action)
                .body(body).post("/").then().statusCode(200).extract().jsonPath().getMap("$");
    }

    private static Function<String, XmlParser.XmlElement> cloudFrontConfiguration(String path, String configElement) {
        return physicalId -> {
            String xml = given().get("/2020-05-31/" + path + "/" + physicalId)
                    .then().statusCode(200).extract().asString();
            return XmlParser.extractElementTree(xml, configElement);
        };
    }
}
