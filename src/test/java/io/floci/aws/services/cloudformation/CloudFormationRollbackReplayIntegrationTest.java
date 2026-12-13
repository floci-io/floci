package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.function.Function;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each row proves that rollback restores a resource's previous configuration after an in-place update.
 * Any property the update adds must be gone again after rollback.
 */
@QuarkusTest
class CloudFormationRollbackReplayIntegrationTest {
    private static final String TEMPLATE = """
            {"Resources": {
              "Subject": {"Type": "%s", "Properties": %s}%s%s
            }}
            """;

    @ParameterizedTest(name = "{0}")
    @MethodSource("resources")
    void failedUpdateRestoresPreviousConfiguration(
            String resourceType, String beforeProperties, String updateProperties, String supportingResources,
            Function<String, ?> readConfiguration) {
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
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    private static Stream<Arguments> resources() {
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
                        "", cloudFrontConfiguration("cache-policy", "CachePolicyConfig")),
                Arguments.of("AWS::CloudFront::Distribution",
                        distribution.formatted("before", ""),
                        distribution.formatted("after", ", \"DefaultRootObject\": \"index.html\""),
                        "", cloudFrontConfiguration("distribution", "DistributionConfig")),
                Arguments.of("AWS::CloudFront::KeyGroup",
                        keyGroup.formatted("", ""),
                        keyGroup.formatted("-updated", addedComment),
                        keyResource, cloudFrontConfiguration("key-group", "KeyGroupConfig")),
                Arguments.of("AWS::CloudFront::OriginAccessControl",
                        originAccessControl.formatted("always", ""),
                        originAccessControl.formatted("never", ", \"Description\": \"added\""),
                        "", cloudFrontConfiguration("origin-access-control", "OriginAccessControlConfig")),
                Arguments.of("AWS::CloudFront::OriginRequestPolicy",
                        originRequestPolicy.formatted("none", ""),
                        originRequestPolicy.formatted("all", addedComment),
                        "", cloudFrontConfiguration("origin-request-policy", "OriginRequestPolicyConfig")),
                Arguments.of("AWS::CloudFront::PublicKey",
                        publicKey.formatted(""),
                        publicKey.formatted(addedComment),
                        "", cloudFrontConfiguration("public-key", "PublicKeyConfig")),
                Arguments.of("AWS::CloudFront::ResponseHeadersPolicy",
                        responseHeadersPolicy.formatted(true, ""),
                        responseHeadersPolicy.formatted(false, addedComment),
                        "", cloudFrontConfiguration("response-headers-policy", "ResponseHeadersPolicyConfig")));
    }

    private static Function<String, XmlParser.XmlElement> cloudFrontConfiguration(String path, String configElement) {
        return physicalId -> {
            String xml = given().get("/2020-05-31/" + path + "/" + physicalId)
                    .then().statusCode(200).extract().asString();
            return XmlParser.extractElementTree(xml, configElement);
        };
    }
}
