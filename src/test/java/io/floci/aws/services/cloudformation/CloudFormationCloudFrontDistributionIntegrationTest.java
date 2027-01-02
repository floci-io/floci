package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.KeyGroup;
import io.floci.aws.services.cloudfront.model.OriginAccessControl;
import io.floci.aws.services.cloudfront.model.PublicKey;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.xml.HasXPath.hasXPath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * End-to-end check that CloudFormation provisions an {@code AWS::CloudFront::Distribution} for real
 * (into {@link io.floci.aws.services.cloudfront.CloudFrontService}) rather than stubbing
 * it: {@code Fn::GetAtt DomainName} resolves to the assigned {@code *.cloudfront.net} domain (closes
 * #1147, where it previously returned the raw {@code LogicalId.DomainName} token), and the provisioned
 * distribution actually serves its S3 origin.
 */
@QuarkusTest
class CloudFormationCloudFrontDistributionIntegrationTest {

    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
    private static final String CACHING_OPTIMIZED = "658327ea-f89d-4fab-a63d-7e88639e58f6";
    private static final String ALL_VIEWER_EXCEPT_HOST_HEADER = "b689b0a8-53d0-40ab-baf2-68738e2966ac";
    private static final String EXAMPLE_ORIGIN = """
            {"Id": "origin", "DomainName": "origin.example.com",
             "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}}""";
    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    @Inject
    S3Service s3Service;

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    AcmService acmService;

    @Test
    void createStackProvisionsBrowsableDistributionWithResolvedDomainName() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-cf-content-" + suffix;
        String alias = "cfn-viewer-" + suffix + ".example.test";
        String stackName = "cfn-cloudfront-stack-" + suffix;

        s3Service.createBucket(bucket, "us-east-1");
        s3Service.putObject(bucket, "index.html",
                ("CFN-INDEX-" + suffix).getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
        OriginAccessControl oac = new OriginAccessControl();
        oac.setName("cfn-oac-" + suffix);
        oac.setSigningBehavior("always");
        oac.setSigningProtocol("sigv4");
        oac.setOriginAccessControlOriginType("s3");
        oac = cloudFrontService.createOriginAccessControl(oac);

        String template = """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "DefaultRootObject": "index.html",
                          "Aliases": ["%s"],
                          "Origins": [
                            {
                              "Id": "s3-origin",
                              "DomainName": "%s.s3.us-east-1.amazonaws.com",
                              "OriginAccessControlId": "%s",
                              "OriginCustomHeaders": [
                                {"HeaderName": "X-Origin-Verify", "HeaderValue": "cfn-secret"}
                              ],
                              "S3OriginConfig": { "OriginAccessIdentity": "" }
                            }
                          ],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "s3-origin",
                            "ViewerProtocolPolicy": "allow-all",
                            "ResponseHeadersPolicyId": "60669652-455b-4ae9-85a4-c4c02393f86c"
                          },
                          "CacheBehaviors": [{
                            "PathPattern": "/api/*",
                            "TargetOriginId": "s3-origin",
                            "ViewerProtocolPolicy": "allow-all",
                            "ResponseHeadersPolicyId": "67f7725c-6f97-4210-82d7-5512b31e9d03"
                          }]
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "DistDomain": {"Value": {"Fn::GetAtt": ["Dist", "DomainName"]}},
                    "DistId": {"Value": {"Ref": "Dist"}}
                  }
                }
                """.formatted(alias, bucket, oac.getId());

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        // Stack completes and Fn::GetAtt(Dist, DomainName) resolves to a real *.cloudfront.net domain
        // (not the unresolved "Dist.DomainName" token).
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString(".cloudfront.net"))
            .body(not(containsString("Dist.DomainName")));

        Distribution provisioned = distributionsWithAlias(alias).getFirst();
        assertEquals(
                oac.getId(),
                provisioned.getConfig().getOrigins().getFirst().getOriginAccessControlId());
        assertEquals(List.of(Map.of("HeaderName", "X-Origin-Verify", "HeaderValue", "cfn-secret")),
                provisioned.getConfig().getOrigins().getFirst().getCustomHeaders());
        assertEquals("60669652-455b-4ae9-85a4-c4c02393f86c",
                provisioned.getConfig().getDefaultCacheBehavior().getResponseHeadersPolicyId());
        assertEquals(List.of("67f7725c-6f97-4210-82d7-5512b31e9d03"),
                provisioned.getConfig().getCacheBehaviors().stream()
                .map(behavior -> behavior.getResponseHeadersPolicyId())
                .toList());

        // The provisioned distribution is browsable: a request to its alias serves the S3 origin's
        // default root object.
        given()
            .header("Host", alias)
            .header("Origin", "https://viewer.example")
        .when()
            .get("/")
        .then()
            .statusCode(200)
            .header("Access-Control-Allow-Origin", equalTo("*"))
            .body(containsString("CFN-INDEX-" + suffix));
    }

    @Test
    void updateStackUpdatesDistributionInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-cf-update-" + suffix;
        String alias = "cfn-update-" + suffix + ".example.test";
        String stackName = "cfn-cloudfront-update-" + suffix;
        s3Service.createBucket(bucket, "us-east-1");

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", updateTemplate(alias, bucket, "before-" + suffix))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Distribution original = distributionsWithAlias(alias).getFirst();

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", updateTemplate(alias, bucket, "after-" + suffix))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        List<Distribution> matching = distributionsWithAlias(alias);
        assertEquals(1, matching.size(), "UpdateStack must not leak a second distribution");
        Distribution updated = matching.getFirst();
        assertEquals(original.getId(), updated.getId());
        assertEquals(original.getDomainName(), updated.getDomainName());
        assertEquals("after-" + suffix, updated.getConfig().getComment());
    }

    @Test
    void preservesTrustedKeyGroupsOnDefaultAndOrderedBehaviors() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String alias = "cfn-private-" + suffix + ".example.test";
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        PublicKey publicKey = new PublicKey();
        publicKey.setCallerReference("cfn-key-reference-" + suffix);
        publicKey.setName("cfn-key-" + suffix);
        publicKey.setEncodedKey("-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(
                        generator.generateKeyPair().getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----");
        publicKey = cloudFrontService.createPublicKey(publicKey);
        KeyGroup defaultKeyGroup = createKeyGroup("cfn-default-" + suffix, publicKey.getId());
        KeyGroup orderedKeyGroupA = createKeyGroup("cfn-ordered-a-" + suffix, publicKey.getId());
        KeyGroup orderedKeyGroupB = createKeyGroup("cfn-ordered-b-" + suffix, publicKey.getId());
        String template = """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "Aliases": ["%s"],
                          "Origins": [{
                            "Id": "s3-origin",
                            "DomainName": "private-content.s3.us-east-1.amazonaws.com",
                            "S3OriginConfig": {"OriginAccessIdentity": ""}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "s3-origin",
                            "ViewerProtocolPolicy": "allow-all",
                            "TrustedKeyGroups": ["%s"]
                          },
                          "CacheBehaviors": [{
                            "PathPattern": "/private/*",
                            "TargetOriginId": "s3-origin",
                            "ViewerProtocolPolicy": "allow-all",
                            "TrustedKeyGroups": ["%s", "%s"]
                          }]
                        }
                      }
                    }
                  }
                }
                """.formatted(
                        alias,
                        defaultKeyGroup.getId(),
                        orderedKeyGroupA.getId(),
                        orderedKeyGroupB.getId());

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", "cfn-cloudfront-private-" + suffix)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus("cfn-cloudfront-private-" + suffix, "CREATE_COMPLETE");
        Distribution distribution = distributionsWithAlias(alias).getFirst();
        assertEquals(List.of(defaultKeyGroup.getId()),
                distribution.getConfig().getDefaultCacheBehavior().getTrustedKeyGroups());
        assertEquals(List.of(orderedKeyGroupA.getId(), orderedKeyGroupB.getId()),
                distribution.getConfig().getCacheBehaviors().getFirst().getTrustedKeyGroups());
    }

    @Test
    void createStackWithAnOutOfRangeOriginConnectionSettingFailsTheStack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-bad-attempts-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "Origins": [{
                            "Id": "o1",
                            "DomainName": "origin.example.com",
                            "ConnectionAttempts": 4,
                            "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "o1",
                            "ViewerProtocolPolicy": "allow-all"
                          }
                        }
                      }
                    }
                  }
                }
                """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "ROLLBACK_COMPLETE");
        // On AWS the stack fails because CloudFront rejects the out-of-range value; the
        // service-level check makes the CloudFormation path share that one copy.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>ROLLBACK_COMPLETE</StackStatus>"))
            .body(containsString("failed to create: [Dist]"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(
                    "The parameter ConnectionAttempts must be between 1 and 3."));
    }

    @Test
    void aliasesReturnedByAnIntrinsicReachTheDistribution() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-alias-intrinsic-" + suffix;
        String chosen = "cfn-if-" + suffix + ".example.test";
        String splitFirst = "cfn-split-a-" + suffix + ".example.test";
        String splitSecond = "cfn-split-b-" + suffix + ".example.test";
        String template = """
                {
                  "Parameters": {
                    "Domain": {"Type": "String", "Default": "%s"},
                    "Split": {"Type": "String", "Default": "%s"}
                  },
                  "Conditions": {"HasDomain": {"Fn::Not": [{"Fn::Equals": [{"Ref": "Domain"}, ""]}]}},
                  "Resources": {
                    "IfDist": %s,
                    "SplitDist": %s
                  }
                }
                """.formatted(chosen, splitFirst + "," + splitSecond,
                aliasedDistribution("{\"Fn::If\": [\"HasDomain\", [{\"Ref\": \"Domain\"}], {\"Ref\": \"AWS::NoValue\"}]}"),
                aliasedDistribution("{\"Fn::Split\": [\",\", {\"Ref\": \"Split\"}]}"));

        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");

        assertEquals(List.of(chosen), cloudFrontService.getDistribution(
                CfnRequests.physicalId(stackName, "IfDist", CFN_AUTH)).getConfig().getAliases());
        assertEquals(List.of(splitFirst, splitSecond), cloudFrontService.getDistribution(
                CfnRequests.physicalId(stackName, "SplitDist", CFN_AUTH)).getConfig().getAliases());
    }

    @Test
    void aliasesLeftOutByAFalseConditionLeaveTheDistributionWithoutAliases() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-alias-novalue-" + suffix;
        String template = """
                {
                  "Parameters": {"Domain": {"Type": "String", "Default": ""}},
                  "Conditions": {"HasDomain": {"Fn::Not": [{"Fn::Equals": [{"Ref": "Domain"}, ""]}]}},
                  "Resources": {"Dist": %s}
                }
                """.formatted(aliasedDistribution(
                "{\"Fn::If\": [\"HasDomain\", [{\"Ref\": \"Domain\"}], {\"Ref\": \"AWS::NoValue\"}]}"));

        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");

        List<String> aliases = cloudFrontService.getDistribution(
                CfnRequests.physicalId(stackName, "Dist", CFN_AUTH)).getConfig().getAliases();
        assertEquals(List.of(), aliases == null ? List.of() : aliases);
    }

    @Test
    void updateStackAddsAliasesToADistributionCreatedWithoutThem() {
        // Pins behavior that predates this change: upstream already applied a changed Aliases on update.
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-alias-update-" + suffix;
        String alias = "cfn-alias-update-" + suffix + ".example.test";
        CfnRequests.deploy("CreateStack", stackName,
                "{\"Resources\": {\"Dist\": " + aliasedDistribution("[]") + "}}", CFN_AUTH, "CREATE_COMPLETE");
        String distributionId = CfnRequests.physicalId(stackName, "Dist", CFN_AUTH);

        String updated = """
                {
                  "Parameters": {"Domain": {"Type": "String", "Default": "%s"}},
                  "Conditions": {"HasDomain": {"Fn::Not": [{"Fn::Equals": [{"Ref": "Domain"}, ""]}]}},
                  "Resources": {"Dist": %s}
                }
                """.formatted(alias, aliasedDistribution(
                "[{\"Fn::If\": [\"HasDomain\", {\"Ref\": \"Domain\"}, {\"Ref\": \"AWS::NoValue\"}]}]"));
        CfnRequests.deploy("UpdateStack", stackName, updated, CFN_AUTH, "UPDATE_COMPLETE");

        assertEquals(distributionId, CfnRequests.physicalId(stackName, "Dist", CFN_AUTH));
        assertEquals(List.of(alias), cloudFrontService.getDistribution(distributionId).getConfig().getAliases());
    }

    @Test
    void cacheBehaviorMembersReachTheDistribution() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-behaviors-" + suffix;
        String behavior = """
                "TargetOriginId": "origin",
                "ViewerProtocolPolicy": "redirect-to-https",
                "AllowedMethods": ["GET", "HEAD", "OPTIONS", "PUT", "PATCH", "POST", "DELETE"],
                "CachedMethods": ["GET", "HEAD"],
                "Compress": true,
                "CachePolicyId": "%s",
                "OriginRequestPolicyId": "%s"
                """.formatted(CACHING_DISABLED, ALL_VIEWER_EXCEPT_HOST_HEADER);
        String template = distributionStack("""
                "DefaultCacheBehavior": {%s},
                "CacheBehaviors": [{"PathPattern": "/uploads/*", %s}]
                """.formatted(behavior, behavior));

        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");
        String distributionId = CfnRequests.physicalId(stackName, "Dist", CFN_AUTH);

        for (String path : List.of("DefaultCacheBehavior", "CacheBehaviors.Items.CacheBehavior")) {
            XmlPath config = given()
            .when()
                .get("/2020-05-31/distribution/" + distributionId + "/config")
            .then()
                .statusCode(200)
                .extract().xmlPath();
            String prefix = "DistributionConfig." + path + ".";
            assertEquals(CACHING_DISABLED, config.getString(prefix + "CachePolicyId"));
            assertEquals(ALL_VIEWER_EXCEPT_HOST_HEADER, config.getString(prefix + "OriginRequestPolicyId"));
            assertEquals("true", config.getString(prefix + "Compress"));
            assertEquals(List.of("GET", "HEAD", "OPTIONS", "PUT", "PATCH", "POST", "DELETE"),
                    config.getList(prefix + "AllowedMethods.Items.Method"));
            assertEquals(List.of("GET", "HEAD"),
                    config.getList(prefix + "AllowedMethods.CachedMethods.Items.Method"));
            assertEquals("", config.getString(prefix + "ForwardedValues"),
                    "a behavior with a cache policy carries no legacy ForwardedValues");
        }
    }

    @Test
    void updateStackChangesTheCacheBehaviorInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-behavior-update-" + suffix;
        CfnRequests.deploy("CreateStack", stackName, behaviorTemplate(CACHING_OPTIMIZED, "[\"GET\", \"HEAD\"]"),
                CFN_AUTH, "CREATE_COMPLETE");
        String distributionId = CfnRequests.physicalId(stackName, "Dist", CFN_AUTH);

        CfnRequests.deploy("UpdateStack", stackName, behaviorTemplate(CACHING_DISABLED,
                "[\"GET\", \"HEAD\", \"OPTIONS\", \"PUT\", \"PATCH\", \"POST\", \"DELETE\"]"),
                CFN_AUTH, "UPDATE_COMPLETE");

        assertEquals(distributionId, CfnRequests.physicalId(stackName, "Dist", CFN_AUTH));
        DefaultCacheBehavior behavior = cloudFrontService.getDistribution(distributionId).getConfig()
                .getDefaultCacheBehavior();
        assertEquals(CACHING_DISABLED, behavior.getCachePolicyId());
        assertEquals(List.of("GET", "HEAD", "OPTIONS", "PUT", "PATCH", "POST", "DELETE"), behavior.getAllowedMethods());
    }

    private static String behaviorTemplate(String cachePolicyId, String allowedMethods) {
        return distributionStack("""
                "DefaultCacheBehavior": {"TargetOriginId": "origin", "ViewerProtocolPolicy": "allow-all",
                  "AllowedMethods": %s, "CachePolicyId": "%s"}
                """.formatted(allowedMethods, cachePolicyId));
    }

    @Test
    void presignedUploadThroughAStackDefinedDistributionLandsInTheBucket() {
        // The behavior's AllowedMethods reach serving: without them the distribution allows GET and HEAD only.
        String bucket = CloudFrontPresignedS3Fixtures.bucket("stack");
        String stackName = "cfn-" + bucket;
        s3Service.createBucket(bucket, CloudFrontPresignedS3Fixtures.REGION);
        String origin = """
                {"Id": "uploads", "DomainName": "%s.s3.%s.amazonaws.com",
                 "S3OriginConfig": {"OriginAccessIdentity": ""}}
                """.formatted(bucket, CloudFrontPresignedS3Fixtures.REGION);
        String template = distributionStack(origin, """
                "DefaultCacheBehavior": {"TargetOriginId": "uploads", "ViewerProtocolPolicy": "allow-all",
                  "AllowedMethods": ["GET", "HEAD", "OPTIONS", "PUT", "PATCH", "POST", "DELETE"],
                  "CachedMethods": ["GET", "HEAD"],
                  "CachePolicyId": "%s", "OriginRequestPolicyId": "%s"}
                """.formatted(CACHING_DISABLED, ALL_VIEWER_EXCEPT_HOST_HEADER));
        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");
        Distribution distribution = cloudFrontService.getDistribution(
                CfnRequests.physicalId(stackName, "Dist", CFN_AUTH));
        byte[] body = ("upload-" + bucket).getBytes(StandardCharsets.UTF_8);
        PresignedRequest presigned = CloudFrontPresignedS3Fixtures.presignPut(bucket, "uploads/a.png", body.length);

        CloudFrontPresignedS3Fixtures.toDistribution(distribution, presigned)
            .contentType(CloudFrontPresignedS3Fixtures.CONTENT_TYPE)
            .body(body)
        .when()
            .put(CloudFrontPresignedS3Fixtures.pathAndQuery(presigned))
        .then()
            .statusCode(200);
        given()
        .when()
            .get("/" + bucket + "/uploads/a.png")
        .then()
            .statusCode(200)
            .body(equalTo("upload-" + bucket));
    }

    @Test
    void edgeAssociationsTheApiRefusesAreRefusedOnBothBehaviorKinds() {
        // The API parser refuses these as it reads the XML; a stack's distribution reaches only the
        // service's check, so both behavior kinds are covered here.
        String functionOnDefault = """
                "DefaultCacheBehavior": {"TargetOriginId": "origin", "ViewerProtocolPolicy": "allow-all",
                  "FunctionAssociations": [{"EventType": "origin-request",
                    "FunctionARN": "arn:aws:cloudfront::000000000000:function/f"}]}
                """;
        String lambdaOnOrdered = """
                "DefaultCacheBehavior": {"TargetOriginId": "origin", "ViewerProtocolPolicy": "allow-all"},
                "CacheBehaviors": [{"PathPattern": "/api/*", "TargetOriginId": "origin",
                  "ViewerProtocolPolicy": "allow-all",
                  "LambdaFunctionAssociations": [{"EventType": "origin-response"}]}]
                """;
        Map<String, String> cases = Map.of(
                functionOnDefault, "The event type for the CloudFront function association is not valid.",
                lambdaOnOrdered, "The Lambda function association must include a LambdaFunctionARN.");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            String stackName = "cfn-cloudfront-edge-assoc-" + Long.toString(System.nanoTime(), 36);
            CfnRequests.deploy("CreateStack", stackName, distributionStack(c.getKey()), CFN_AUTH,
                    "ROLLBACK_COMPLETE");

            assertEquals(c.getValue(), CfnStackWaits.failedResourceReason(stackName, CFN_AUTH));
        }
    }

    @Test
    void aNegativeErrorCachingMinTtlIsRefusedOnCreateAndUpdate() {
        String refusal = "The parameter ErrorCachingMinTTL is not within allowed range.";
        String suffix = Long.toString(System.nanoTime(), 36);
        String refused = "cfn-cloudfront-negative-ttl-" + suffix;
        CfnRequests.deploy("CreateStack", refused, errorResponseTemplate(-1), CFN_AUTH, "ROLLBACK_COMPLETE");
        assertEquals(refusal, CfnStackWaits.failedResourceReason(refused, CFN_AUTH));

        String updated = "cfn-cloudfront-negative-ttl-update-" + suffix;
        CfnRequests.deploy("CreateStack", updated, errorResponseTemplate(0), CFN_AUTH, "CREATE_COMPLETE");
        String distributionId = CfnRequests.physicalId(updated, "Dist", CFN_AUTH);
        CfnRequests.deploy("UpdateStack", updated, errorResponseTemplate(-1), CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(refusal, CfnStackWaits.failedResourceReason(updated, CFN_AUTH));
        assertEquals(List.of(Map.of("ErrorCode", "502", "ErrorCachingMinTTL", "0")),
                cloudFrontService.getDistribution(distributionId).getConfig().getCustomErrorResponses());
    }

    private static String errorResponseTemplate(int errorCachingMinTtl) {
        return distributionStack("""
                "DefaultCacheBehavior": {"TargetOriginId": "origin", "ViewerProtocolPolicy": "allow-all"},
                "CustomErrorResponses": [{"ErrorCode": 502, "ErrorCachingMinTTL": %d}]
                """.formatted(errorCachingMinTtl));
    }

    private static String aliasedDistribution(String aliases) {
        return distributionResource("""
                "Aliases": %s,
                "DefaultCacheBehavior": {"TargetOriginId": "origin", "ViewerProtocolPolicy": "allow-all"}
                """.formatted(aliases));
    }

    /** A template whose only resource, {@code Dist}, is {@link #distributionResource} around {@code members}. */
    private static String distributionStack(String members) {
        return distributionStack(EXAMPLE_ORIGIN, members);
    }

    /** A template whose only resource, {@code Dist}, is a distribution in front of {@code origin}. */
    private static String distributionStack(String origin, String members) {
        return "{\"Resources\": {\"Dist\": " + distributionResource(origin, members) + "}}";
    }

    /**
     * An enabled distribution resource in front of one custom origin, {@code origin.example.com} with the
     * id {@code origin}, with {@code members} added to its {@code DistributionConfig}: the cache behaviors
     * and whatever else the test varies.
     */
    private static String distributionResource(String members) {
        return distributionResource(EXAMPLE_ORIGIN, members);
    }

    /** An enabled distribution resource whose only origin is {@code origin}, with {@code members} added. */
    private static String distributionResource(String origin, String members) {
        return """
                {
                  "Type": "AWS::CloudFront::Distribution",
                  "Properties": {
                    "DistributionConfig": {
                      "Enabled": true,
                      "Origins": [%s],
                      %s
                    }
                  }
                }
                """.formatted(origin, members);
    }

    private KeyGroup createKeyGroup(String name, String publicKeyId) {
        KeyGroup keyGroup = new KeyGroup();
        keyGroup.setName(name);
        keyGroup.setItems(List.of(publicKeyId));
        return cloudFrontService.createKeyGroup(keyGroup);
    }

    private List<Distribution> distributionsWithAlias(String alias) {
        return cloudFrontService.listDistributions(null, 1000).stream()
                .filter(distribution -> distribution.getConfig() != null
                        && distribution.getConfig().getAliases() != null
                        && distribution.getConfig().getAliases().contains(alias))
                .toList();
    }

    private static String updateTemplate(String alias, String bucket, String comment) {
        return """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "Comment": "%s",
                          "Aliases": ["%s"],
                          "Origins": [{
                            "Id": "s3-origin",
                            "DomainName": "%s.s3.us-east-1.amazonaws.com",
                            "S3OriginConfig": {"OriginAccessIdentity": ""}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "s3-origin",
                            "ViewerProtocolPolicy": "allow-all"
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(comment, alias, bucket);
    }

    @Test
    void createStackCarriesTheConnectionModeOntoTheDistribution() {
        String stackName = "cfn-cloudfront-tenant-only-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "ConnectionMode": "tenant-only",
                          "Origins": [{
                            "Id": "origin",
                            "DomainName": "origin.example.com",
                            "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "origin",
                            "ViewerProtocolPolicy": "redirect-to-https"
                          }
                        }
                      }
                    }
                  }
                }
                """;

        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");
        String distributionId = CfnRequests.physicalId(stackName, "Dist", CFN_AUTH);

        given()
        .when()
            .get("/2020-05-31/distribution/" + distributionId)
        .then()
            .statusCode(200)
            .body(hasXPath("//*[local-name()='DistributionConfig']/*[local-name()='ConnectionMode']",
                    equalTo("tenant-only")));
    }

    @Test
    void createStackRefusesSslv3WithSniOnlyOnTheViewerCertificate() {
        String stackName = "cfn-cloudfront-sslv3-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "Origins": [{
                            "Id": "origin",
                            "DomainName": "origin.example.com",
                            "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "origin",
                            "ViewerProtocolPolicy": "redirect-to-https"
                          },
                          "ViewerCertificate": {
                            "AcmCertificateArn": "%s",
                            "SslSupportMethod": "sni-only",
                            "MinimumProtocolVersion": "SSLv3"
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted("arn:aws:acm:us-east-1:000000000000:certificate/" + UUID.randomUUID());

        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName, CFN_AUTH), containsString(
                "You cannot specify SSLv3 as the minimum protocol version if you only want to "
                        + "support only clients that support Server Name Indication (SNI)."));
    }

    @Test
    void createStackCarriesTheViewerCertificateOntoTheDistribution() {
        String stackName = "cfn-cloudfront-viewer-cert-" + Long.toString(System.nanoTime(), 36);
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator()
                .generateSelfSignedCertificate("cfn.certs.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        String certificateArn = acmService.importCertificate(
                pair.certificatePem(), pair.privateKeyPem(), null, null, Map.of(), "us-east-1").getArn();
        String template = """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "Origins": [{
                            "Id": "origin",
                            "DomainName": "origin.example.com",
                            "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "origin",
                            "ViewerProtocolPolicy": "redirect-to-https"
                          },
                          "ViewerCertificate": {
                            "AcmCertificateArn": "%s",
                            "SslSupportMethod": "sni-only",
                            "MinimumProtocolVersion": "TLSv1.2_2021"
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(certificateArn);

        CfnRequests.deploy("CreateStack", stackName, template, CFN_AUTH, "CREATE_COMPLETE");
        String distributionId = CfnRequests.physicalId(stackName, "Dist", CFN_AUTH);

        given()
        .when()
            .get("/2020-05-31/distribution/" + distributionId)
        .then()
            .statusCode(200)
            .body(hasXPath("//*[local-name()='ViewerCertificate']/*[local-name()='ACMCertificateArn']",
                    equalTo(certificateArn)))
            .body(hasXPath("//*[local-name()='ViewerCertificate']/*[local-name()='SSLSupportMethod']",
                    equalTo("sni-only")))
            .body(hasXPath("//*[local-name()='ViewerCertificate']/*[local-name()='MinimumProtocolVersion']",
                    equalTo("TLSv1.2_2021")));
    }

    @Test
    void replacingTheViewerCertificateMovesTheDistributionOverBeforeTheOldOneIsDeleted() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-cloudfront-cert-swap-" + suffix;
        CfnRequests.deploy("CreateStack", stackName, certificateAndDistributionTemplate("old-" + suffix),
                CFN_AUTH, "CREATE_COMPLETE");
        String oldCertificateArn = CfnRequests.physicalId(stackName, "Cert", CFN_AUTH);
        String distributionId = CfnRequests.physicalId(stackName, "Dist", CFN_AUTH);
        assertThat(viewerCertificateArn(distributionId), equalTo(oldCertificateArn));

        CfnRequests.deploy("UpdateStack", stackName, certificateAndDistributionTemplate("new-" + suffix),
                CFN_AUTH, "UPDATE_COMPLETE");

        String newCertificateArn = CfnRequests.physicalId(stackName, "Cert", CFN_AUTH);
        assertThat(newCertificateArn, not(equalTo(oldCertificateArn)));
        assertThat(viewerCertificateArn(distributionId), equalTo(newCertificateArn));
        AwsException gone = assertThrows(AwsException.class,
                () -> acmService.describeCertificate(oldCertificateArn, "us-east-1"));
        assertEquals("ResourceNotFoundException", gone.getErrorCode());
        assertEquals(newCertificateArn, acmService.describeCertificate(newCertificateArn, "us-east-1").getArn());
    }

    private static String certificateAndDistributionTemplate(String certificateDomainLabel) {
        return """
                {
                  "Resources": {
                    "Cert": {
                      "Type": "AWS::CertificateManager::Certificate",
                      "Properties": {"DomainName": "%s.cfn-cloudfront.example.test"}
                    },
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "Origins": [{
                            "Id": "origin",
                            "DomainName": "origin.example.com",
                            "CustomOriginConfig": {"OriginProtocolPolicy": "https-only"}
                          }],
                          "DefaultCacheBehavior": {
                            "TargetOriginId": "origin",
                            "ViewerProtocolPolicy": "redirect-to-https"
                          },
                          "ViewerCertificate": {
                            "AcmCertificateArn": {"Ref": "Cert"},
                            "SslSupportMethod": "sni-only",
                            "MinimumProtocolVersion": "TLSv1.2_2021"
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(certificateDomainLabel);
    }

    private static String viewerCertificateArn(String distributionId) {
        return given()
        .when()
            .get("/2020-05-31/distribution/" + distributionId)
        .then()
            .statusCode(200)
            .extract().xmlPath()
            .getString("**.find { it.name() == 'ACMCertificateArn' }");
    }
}
