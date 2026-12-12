package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.RequestPrincipal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.s3.S3PublicAccessEvaluator.PublicAccessDecision.ALLOW;
import static io.floci.aws.services.s3.S3PublicAccessEvaluator.PublicAccessDecision.DENY;
import static io.floci.aws.services.s3.S3PublicAccessEvaluator.PublicAccessDecision.NEUTRAL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3PublicAccessEvaluatorTest {

    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();
    private static final String BUCKET = "public-bucket";
    private static final String BUCKET_ARN = "arn:aws:s3:::" + BUCKET;
    private static final String OBJECT_ARN = BUCKET_ARN + "/folder/object.txt";
    private static final IamPolicyEvaluator EVALUATOR = new IamPolicyEvaluator(OBJECT_MAPPER);
    private static final RequestPrincipal CLOUDFRONT = RequestPrincipal.service("cloudfront.amazonaws.com");

    /** What the bucket policy decides for an anonymous caller whose request offers no condition keys. */
    private static S3PublicAccessEvaluator.PublicAccessDecision anonymous(String policy, String action,
                                                                         String resourceArn) {
        return S3PublicAccessEvaluator.publicPolicyDecision(EVALUATOR, policy, action, resourceArn, Map.of());
    }

    private static boolean allows(String policy, String action, String resourceArn) {
        return anonymous(policy, action, resourceArn) == ALLOW;
    }

    /** What the bucket policy decides for {@code principal} offering {@code context}. */
    private static S3PublicAccessEvaluator.PublicAccessDecision decision(String policy, RequestPrincipal principal,
                                                                        Map<String, List<String>> context) {
        return S3PublicAccessEvaluator.policyDecision(EVALUATOR, policy, principal, "s3:GetObject", OBJECT_ARN,
                context);
    }

    @Test
    void blankPolicyDoesNotAllow() {
        assertFalse(allows("", "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void invalidJsonDoesNotAllow() {
        assertFalse(allows("{not-json", "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void publicStringPrincipalAllowsMatchingObjectAction() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertTrue(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void publicAwsPrincipalAllowsMatchingBucketAction() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":{"AWS":"*"},
                  "Action":["s3:ListBucket"],
                  "Resource":["arn:aws:s3:::public-bucket"]
                }}""";

        assertTrue(allows(policy, "s3:ListBucket", BUCKET_ARN));
    }

    @Test
    void publicPrincipalArrayAllowsMatchingAction() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":["arn:aws:iam::123456789012:root","*"],
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertTrue(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void nonPublicPrincipalDoesNotAllow() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::123456789012:root"},
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void aGrantWhoseConditionTheRequestDoesNotMeetDoesNotAllowAnonymousRead() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*",
                  "Condition":{"StringEquals":{"aws:PrincipalAccount":"123456789012"}}
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void cloudFrontServicePrincipalRequiresMatchingSourceArn() {
        String distributionArn =
                "arn:aws:cloudfront::000000000000:distribution/EDISTRIBUTION";
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":{"Service":"cloudfront.amazonaws.com"},
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*",
                  "Condition":{"StringEquals":{"AWS:SourceArn":"%s"}}
                }}""".formatted(distributionArn);

        assertEquals(ALLOW, decision(policy, CLOUDFRONT, Map.of("aws:sourcearn", List.of(distributionArn))));
        assertEquals(NEUTRAL, decision(policy, CLOUDFRONT,
                Map.of("AWS:SourceArn", List.of("arn:aws:cloudfront::000000000000:distribution/EOTHER"))));
    }

    @Test
    void principalIsAwsServiceBoolRequiresTheMatchingContextValue() {
        String userArn = "arn:aws:iam::123456789012:user/alice";
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":{"AWS":"%s"},
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*",
                  "Condition":{"Bool":{"aws:PrincipalIsAWSService":"false"}}
                }}""".formatted(userArn);

        RequestPrincipal user = RequestPrincipal.iam(userArn);
        assertEquals(ALLOW, decision(policy, user, Map.of("aws:PrincipalIsAWSService", List.of("false"))));
        assertEquals(NEUTRAL, decision(policy, user, Map.of("aws:PrincipalIsAWSService", List.of("true"))));
        assertEquals(NEUTRAL, decision(policy, user, Map.of()));
    }

    @Test
    void cloudFrontOaiPrincipalMatchesAwsPrincipal() {
        String oaiArn =
                "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity EIDENTITY";
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":{"AWS":"%s"},
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""".formatted(oaiArn);

        assertEquals(ALLOW, decision(policy, RequestPrincipal.iam(oaiArn), Map.of()));
        String otherOaiArn = "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity EOTHER";
        assertEquals(NEUTRAL, decision(policy, RequestPrincipal.iam(otherOaiArn), Map.of()));
    }

    @Test
    void principalConditionalDenyOnlyAppliesWhenConditionMatches() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {
                    "Effect":"Allow",
                    "Principal":{"Service":"cloudfront.amazonaws.com"},
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*"
                  },
                  {
                    "Effect":"Deny",
                    "Principal":{"Service":"cloudfront.amazonaws.com"},
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*",
                    "Condition":{"StringEquals":{"AWS:SourceArn":
                      "arn:aws:cloudfront::000000000000:distribution/EBLOCKED"}}
                  }
                ]}""";

        assertEquals(ALLOW, decision(policy, CLOUDFRONT,
                Map.of("AWS:SourceArn", List.of("arn:aws:cloudfront::000000000000:distribution/EALLOWED"))));
        assertEquals(DENY, decision(policy, CLOUDFRONT,
                Map.of("AWS:SourceArn", List.of("arn:aws:cloudfront::000000000000:distribution/EBLOCKED"))));
    }

    @Test
    void anEffectSpelledInAnotherCaseDoesNotAllowAnonymousRead() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"allow",
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
        assertEquals(NEUTRAL, decision(policy, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice"), Map.of()));
    }

    @Test
    void aNotPrincipalThatNamesNobodyDoesNotAllowAnonymousRead() {
        for (String notPrincipal : List.of("[]", "[123]", "{}", "{\"AWS\":[]}")) {
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\","
                    + "\"NotPrincipal\":" + notPrincipal + ","
                    + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::public-bucket/*\"}}";

            assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN), notPrincipal);
            assertEquals(NEUTRAL, decision(policy, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice"),
                    Map.of()), notPrincipal);
        }
    }

    @Test
    void missingEffectDoesNotAllowAnonymousRead() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void explicitDenyOverridesAllow() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {
                    "Effect":"Allow",
                    "Principal":"*",
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*"
                  },
                  {
                    "Effect":"Deny",
                    "Principal":"*",
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/folder/object.txt"
                  }
                ]}""";

        assertEquals(DENY, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    /**
     * A deny limited by a condition refuses only the requests meeting it, as IAM evaluates any statement: a deny on a
     * key the request does not offer leaves the public grant standing.
     */
    @Test
    void aConditionalDenyRefusesOnlyTheRequestsMeetingItsCondition() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {
                    "Effect":"Allow",
                    "Principal":"*",
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*"
                  },
                  {
                    "Effect":"Deny",
                    "Principal":"*",
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*",
                    "Condition":{"StringEquals":{"aws:SourceVpc":"vpc-123"}}
                  }
                ]}""";

        assertEquals(ALLOW, anonymous(policy, "s3:GetObject", OBJECT_ARN));
        assertEquals(DENY, S3PublicAccessEvaluator.publicPolicyDecision(EVALUATOR, policy, "s3:GetObject", OBJECT_ARN,
                Map.of("aws:SourceVpc", List.of("vpc-123"))));
    }

    /** A grant limited by a condition allows the requests meeting it. */
    @Test
    void aGrantWhoseConditionTheRequestMeetsAllowsAnonymousRead() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:ListBucket",
                  "Resource":"arn:aws:s3:::public-bucket",
                  "Condition":{"StringLike":{"s3:prefix":"public/*"}}
                }}""";

        assertEquals(ALLOW, S3PublicAccessEvaluator.publicPolicyDecision(EVALUATOR, policy, "s3:ListBucket", BUCKET_ARN,
                Map.of("s3:prefix", List.of("public/reports/"))));
        assertEquals(NEUTRAL, S3PublicAccessEvaluator.publicPolicyDecision(EVALUATOR, policy, "s3:ListBucket",
                BUCKET_ARN, Map.of("s3:prefix", List.of("private/"))));
    }

    @Test
    void wildcardActionAndResourceMatch() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:Get*",
                  "Resource":"arn:aws:s3:::public-bucket/folder/*"
                }}""";

        assertTrue(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void notActionAllowsWhenRequestedActionIsNotExcluded() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "NotAction":"s3:PutObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertTrue(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void notActionDoesNotAllowWhenRequestedActionIsExcluded() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "NotAction":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void notResourceAllowsWhenRequestedResourceIsNotExcluded() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "NotResource":"arn:aws:s3:::other-bucket/*"
                }}""";

        assertTrue(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void notResourceDoesNotAllowWhenRequestedResourceIsExcluded() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "NotResource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void notPrincipalAllowsAnonymousWhenOnlySpecificPrincipalIsExcluded() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "NotPrincipal":{"AWS":"arn:aws:iam::123456789012:root"},
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertTrue(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void notPrincipalWildcardDoesNotAllowAnonymous() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "NotPrincipal":"*",
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertEquals(NEUTRAL, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void denyWithNotPrincipalOverridesAllowWhenAnonymousIsNotExcluded() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {
                    "Effect":"Allow",
                    "Principal":"*",
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*"
                  },
                  {
                    "Effect":"Deny",
                    "NotPrincipal":{"AWS":"arn:aws:iam::123456789012:root"},
                    "Action":"s3:GetObject",
                    "Resource":"arn:aws:s3:::public-bucket/*"
                  }
                ]}""";

        assertEquals(DENY, anonymous(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void actionMismatchDoesNotAllow() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:PutObject",
                  "Resource":"arn:aws:s3:::public-bucket/*"
                }}""";

        assertFalse(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

    @Test
    void resourceMismatchDoesNotAllow() {
        String policy = """
                {"Version":"2012-10-17","Statement":{
                  "Effect":"Allow",
                  "Principal":"*",
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:::other-bucket/*"
                }}""";

        assertFalse(allows(policy, "s3:GetObject", OBJECT_ARN));
    }

}
