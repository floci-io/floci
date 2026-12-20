package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The "meaning of public" rules S3 Block Public Access applies to a bucket policy. S3 assumes a
 * policy is public and then looks for a reason it is not: a wildcard principal is public unless
 * the statement pins one of the recognised condition keys to a fixed, wildcard-free value.
 */
class S3PublicPolicyStatusTest {

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void wildcardPrincipalAllowIsPublic() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:PutObject","Effect":"Allow"}]}
                """));
    }

    @Test
    void wildcardAwsPrincipalAllowIsPublic() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":{"AWS":"*"},"Resource":"arn:aws:s3:::b/*",
                "Action":"s3:GetObject","Effect":"Allow"}]}
                """));
    }

    @Test
    void wildcardPrincipalDenyIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:*","Effect":"Deny"}]}
                """));
    }

    @Test
    void fixedPrincipalAllowIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":{"AWS":"arn:aws:iam::111122223333:root"},
                "Resource":"arn:aws:s3:::b/*","Action":"s3:GetObject","Effect":"Allow"}]}
                """));
    }

    @Test
    void servicePrincipalAllowIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":{"Service":"cloudtrail.amazonaws.com"},
                "Resource":"arn:aws:s3:::b/*","Action":"s3:PutObject","Effect":"Allow"}]}
                """));
    }

    @Test
    void wildcardPrincipalPinnedToAFixedSourceVpcIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:PutObject","Effect":"Allow",
                "Condition":{"StringEquals":{"aws:SourceVpc":"vpc-91237329"}}}]}
                """));
    }

    @Test
    void wildcardPrincipalWithAWildcardSourceVpcIsPublic() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:PutObject","Effect":"Allow",
                "Condition":{"StringLike":{"aws:SourceVpc":"vpc-*"}}}]}
                """));
    }

    @Test
    void wildcardPrincipalPinnedToAFixedPrincipalArnIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"ArnEquals":{"aws:PrincipalArn":"arn:aws:iam::111122223333:role/app"}}}]}
                """));
    }

    @Test
    void principalArnResourceWildcardWithFixedAccountIsNotPublic() {
        for (String condition : List.of(
                "\"ArnLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::111122223333:role/app-*\"}",
                "\"StringLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::111122223333:role/app-*\"}")) {
            assertFalse(isPublic("""
                    {"Statement":[{"Principal":{"AWS":"*"},"Resource":"arn:aws:s3:::b/*",
                    "Action":"s3:GetObject","Effect":"Allow","Condition":{%s}}]}
                    """.formatted(condition)), condition);
        }
    }

    @Test
    void principalOrSourceArnWithWildcardAccountOrUnfixedSourceArnIsPublic() {
        for (String condition : List.of(
                "\"ArnLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::*:role/app-*\"}",
                "\"ArnLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::11112222333?:role/app\"}",
                "\"ArnLike\":{\"aws:PrincipalArn\":\"arn:aws:iam:::role/app-*\"}",
                "\"ArnLike\":{\"aws:PrincipalArn\":\"*\"}",
                "\"ArnLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::111122223333:role/${aws:username}\"}",
                "\"ArnLike\":{\"aws:SourceArn\":\"arn:aws:s3:::*\"}",
                "\"ArnLike\":{\"aws:SourceArn\":\"arn:aws:lambda:us-east-1:111122223333:function:app-*\"}")) {
            assertTrue(isPublic("""
                    {"Statement":[{"Principal":{"AWS":"*"},"Resource":"arn:aws:s3:::b/*",
                    "Action":"s3:GetObject","Effect":"Allow","Condition":{%s}}]}
                    """.formatted(condition)), condition);
        }
    }

    @Test
    void wildcardPrincipalPinnedToAFixedSourceAccountIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"StringEquals":{"aws:SourceAccount":"111122223333"}}}]}
                """));
    }

    @Test
    void forAnyValueWithAFixedPrincipalOrgIdIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"ForAnyValue:StringLike":{"aws:PrincipalOrgID":["o-a1b2c3d4e5"]}}}]}
                """));
    }

    @Test
    void forAllValuesOrAWildcardOrgIdDoesNotNarrowPublicAccess() {
        for (String operator : new String[] {"ForAllValues:StringLike", "ForAnyValue:StringLike"}) {
            String organization = operator.startsWith("ForAllValues") ? "o-a1b2c3d4e5" : "o-*";
            assertTrue(isPublic("""
                    {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                    "Condition":{"%s":{"aws:PrincipalOrgID":["%s"]}}}]}
                    """.formatted(operator, organization)));
        }
    }

    @Test
    void aPrincipalOrgPathAloneIsPublic() {
        // S3's page names its principal keys only by example, and the IAM user guide names the ones it reads,
        // aws:PrincipalOrgID, aws:PrincipalAccount and aws:PrincipalArn; no AWS page names aws:PrincipalOrgPaths.
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"ForAnyValue:StringLike":{"aws:PrincipalOrgPaths":
                ["o-a1b2c3d4e5/r-ab12/ou-ab12-11111111/"]}}}]}
                """));
    }

    @Test
    void accessPointNameWildcardWithFixedAccountIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"arn:aws:s3:::b/*",
                "Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"ArnLike":{"s3:DataAccessPointArn":
                "arn:aws:s3:us-west-2:123456789012:accesspoint/*"}}}]}
                """));
    }

    @Test
    void accessPointArnWithWildcardAccountIsPublic() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"arn:aws:s3:::b/*",
                "Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"ArnLike":{"s3:DataAccessPointArn":
                "arn:aws:s3:us-west-2:*:accesspoint/*"}}}]}
                """));
    }

    @Test
    void negatedOrOptionalConditionDoesNotMakePolicyNonPublic() {
        for (String operator : new String[] {"StringNotEquals", "StringEqualsIfExists", "IpAddress"}) {
            assertTrue(isPublic("""
                    {"Statement":[{"Principal":"*","Resource":"*",
                    "Action":"s3:GetObject","Effect":"Allow",
                    "Condition":{"%s":{"aws:SourceAccount":"123456789012"}}}]}
                    """.formatted(operator)));
        }
    }

    @Test
    void anUnrecognisedConditionKeyDoesNotMakeAWildcardPrincipalPrivate() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"StringEquals":{"s3:x-amz-acl":"bucket-owner-full-control"}}}]}
                """));
    }

    @Test
    void aPolicyVariableIsNotAFixedValue() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"StringEquals":{"aws:userid":"${aws:userid}"}}}]}
                """));
    }

    @Test
    void aNarrowSourceIpRangeIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"IpAddress":{"aws:SourceIp":"203.0.113.0/24"}}}]}
                """));
    }

    @Test
    void aVeryBroadSourceIpRangeIsPublic() {
        assertTrue(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow",
                "Condition":{"IpAddress":{"aws:SourceIp":"0.0.0.0/1"}}}]}
                """));
    }

    @Test
    void onePublicStatementMakesTheWholePolicyPublic() {
        assertTrue(isPublic("""
                {"Statement":[
                  {"Principal":{"Service":"cloudtrail.amazonaws.com"},"Resource":"arn:aws:s3:::b/*",
                   "Action":"s3:PutObject","Effect":"Allow"},
                  {"Principal":{"AWS":"arn:aws:iam::444455556666:root"},"Resource":"arn:aws:s3:::b/*",
                   "Action":"s3:GetObject","Effect":"Allow"},
                  {"Principal":"*","Resource":"arn:aws:s3:::b/*","Action":"s3:GetObject","Effect":"Allow"}
                ]}
                """));
    }

    @Test
    void removingThePublicStatementMakesThePolicyNonPublic() {
        assertFalse(isPublic("""
                {"Statement":[
                  {"Principal":{"Service":"cloudtrail.amazonaws.com"},"Resource":"arn:aws:s3:::b/*",
                   "Action":"s3:PutObject","Effect":"Allow"},
                  {"Principal":{"AWS":"arn:aws:iam::444455556666:root"},"Resource":"arn:aws:s3:::b/*",
                   "Action":"s3:GetObject","Effect":"Allow"}
                ]}
                """));
    }

    @Test
    void notPrincipalAllowIsPublic() {
        assertTrue(isPublic("""
                {"Statement":[{"NotPrincipal":{"AWS":"arn:aws:iam::111122223333:root"},
                "Resource":"*","Action":"s3:GetObject","Effect":"Allow"}]}
                """));
    }

    @Test
    void anAllowSpelledInAnotherCaseIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"Principal":"*","Resource":"*","Action":"s3:PutObject","Effect":"allow"}]}
                """));
    }

    @Test
    void aNotPrincipalThatNamesNobodyIsStillPublic() {
        // S3 "begins by assuming that the policy is public" and calls it non-public only when it
        // grants "only to fixed values" of a principal or a recognised condition key (S3 User
        // Guide, "The meaning of public"). A NotPrincipal pins no principal to a fixed value, so
        // the status stays public even where the readers that decide a request, held to who the
        // statement covers, grant nobody anything.
        for (String notPrincipal : List.of("[]", "[123]", "{}", "{\"AWS\":[]}")) {
            assertTrue(isPublic("{\"Statement\":[{\"NotPrincipal\":" + notPrincipal
                    + ",\"Resource\":\"*\",\"Action\":\"s3:GetObject\",\"Effect\":\"Allow\"}]}"),
                    notPrincipal);
        }
    }

    @Test
    void notPrincipalWildcardIsNotPublic() {
        assertFalse(isPublic("""
                {"Statement":[{"NotPrincipal":"*",
                "Resource":"*","Action":"s3:GetObject","Effect":"Allow"}]}
                """));
    }

    @Test
    void aSingleStatementObjectIsEvaluated() {
        assertTrue(isPublic("""
                {"Statement":{"Principal":"*","Resource":"*","Action":"s3:GetObject","Effect":"Allow"}}
                """));
    }

    @Test
    void anAbsentOrUnparseablePolicyIsNotPublic() {
        assertFalse(isPublic(null));
        assertFalse(isPublic(""));
        assertFalse(isPublic("not json"));
    }

    private boolean isPublic(String policy) {
        return S3PublicAccessEvaluator.policyIsPublic(objectMapper, policy);
    }
}
