package io.floci.aws.services.iam;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsServiceNamespaces;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.DecisionRecord;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * SCP semantics in policy evaluation: service control policies gate the decision before
 * identity policies, an action must be allowed at every organization level, and a deny
 * at any level wins regardless of identity-policy allows.
 */
class IamPolicyEvaluatorTest {

    private static final String ALLOW_ALL =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Action\":\"*\",\"Resource\":\"*\"}]}";
    private static final String ALLOW_S3_ONLY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Action\":\"s3:*\",\"Resource\":\"*\"}]}";
    private static final String DENY_S3 =
            "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                    + "{\"Effect\":\"Deny\",\"Action\":\"s3:*\",\"Resource\":\"*\"}]}";

    private static final String MALFORMED = "{\"Version\":\"2012-10-17\",\"Statement\":[";

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @Test
    void globMatchingWithRepeatedWildcardsDoesNotBacktrackExponentially() {
        String pattern = "*a".repeat(10) + "*b";
        String value = "a".repeat(40);

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertFalse(IamPolicyEvaluator.caseSensitiveGlobMatches(pattern, value));
            assertFalse(IamPolicyEvaluator.globMatches(pattern, value));
            assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("*a?*b", "zzacccb"));
        });
    }

    @Test
    void supportedConditionOperatorsIncludeQuantifiersAndIfExists() {
        assertTrue(IamPolicyEvaluator.isSupportedConditionOperator("IpAddress"));
        assertTrue(IamPolicyEvaluator.isSupportedConditionOperator("ForAnyValue:StringLikeIfExists"));
        assertTrue(IamPolicyEvaluator.isSupportedConditionOperator("Null"));
        assertFalse(IamPolicyEvaluator.isSupportedConditionOperator("NullIfExists"));
        assertFalse(IamPolicyEvaluator.isSupportedConditionOperator("IpAddres"));
        assertFalse(IamPolicyEvaluator.isSupportedConditionOperator("forallvalues:StringEquals"));
    }

    @Test
    void numericAndBooleanScalarConditionValuesAreCompared() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:ListBucket",
                  "Resource":"*","Condition":{"NumericLessThanEquals":{"s3:max-keys":10},
                  "StringEquals":{"aws:MultiFactorAuthPresent":true}}}]}""";
        Map<String, List<String>> within = Map.of("s3:max-keys", List.of("10"),
                "aws:MultiFactorAuthPresent", List.of("true"));
        Map<String, List<String>> over = Map.of("s3:max-keys", List.of("11"),
                "aws:MultiFactorAuthPresent", List.of("true"));

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), "s3:ListBucket", "*", within));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "s3:ListBucket", "*", over));
    }

    @Test
    void openTunnelConditionKeysScopeAnAllowToPortAddressAndDuration() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2-instance-connect:OpenTunnel","Resource":"*","Condition":{
                  "NumericEquals":{"ec2-instance-connect:remotePort":22},
                  "IpAddress":{"ec2-instance-connect:privateIpAddress":"10.0.0.0/24"},
                  "NumericLessThanEquals":{"ec2-instance-connect:maxTunnelDuration":600}}}]}""";
        String action = "ec2-instance-connect:OpenTunnel";
        String port = "ec2-instance-connect:remotePort";
        String ip = "ec2-instance-connect:privateIpAddress";
        String max = "ec2-instance-connect:maxTunnelDuration";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), action, "*",
                Map.of(port, List.of("22"), ip, List.of("10.0.0.5"), max, List.of("300"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), action, "*",
                Map.of(port, List.of("3389"), ip, List.of("10.0.0.5"), max, List.of("300"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), action, "*",
                Map.of(port, List.of("22"), ip, List.of("10.0.1.5"), max, List.of("300"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), action, "*",
                Map.of(port, List.of("22"), ip, List.of("10.0.0.5"), max, List.of("900"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), action, "*",
                Map.of(port, List.of("22"), ip, List.of("10.0.0.5"))), "a key the caller never supplies");
    }

    @Test
    void nullConditionReadsUnquotedBooleanValues() {
        String requireAbsent = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:ListBucket",
                  "Resource":"*","Condition":{"Null":{"aws:TokenIssueTime":true}}}]}""";
        String requirePresent = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:ListBucket",
                  "Resource":"*","Condition":{"Null":{"aws:TokenIssueTime":false}}}]}""";
        Map<String, List<String>> absent = Map.of();
        Map<String, List<String>> present = Map.of("aws:TokenIssueTime", List.of("2030-01-01T00:00:00Z"));

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(requireAbsent), "s3:ListBucket", "*", absent));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(requireAbsent), "s3:ListBucket", "*", present));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(requirePresent), "s3:ListBucket", "*", absent));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(requirePresent), "s3:ListBucket", "*", present));
    }

    @Test
    void wildcardMatchesLiteralAsteriskInValue() {
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("a*", "a*b"));
        assertTrue(IamPolicyEvaluator.globMatches("A*", "a*b"));
    }

    @Test
    void resourceDenyMatchesS3KeyContainingLiteralAsterisk() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:GetObject","Resource":"*"},
                  {"Effect":"Deny","Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:::bucket/private/*"}
                ]}""";
        CallerContext caller = CallerContext.of(List.of(policy));

        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/private/*x", null));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/public/*x", null));
    }

    private static CallerContext adminWithScps(List<List<String>> scpLevels) {
        return CallerContext.of(List.of(ALLOW_ALL)).withScpLevels(scpLevels);
    }

    @Test
    void withoutScpLevelsIdentityDecides() {
        CallerContext caller = CallerContext.of(List.of(ALLOW_ALL));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
    }

    @Test
    void resolvedResourceAllowCompletesIdentityImplicitDeny() {
        CallerContext caller = CallerContext.of(List.of());

        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void identityExplicitDenyOverridesResolvedResourceAllow() {
        CallerContext caller = CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"s3:GetObject","Resource":"*"}
                ]}"""));

        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void resolvedResourceExplicitDenyOverridesIdentityAllow() {
        CallerContext caller = CallerContext.of(List.of(ALLOW_ALL));

        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.EXPLICIT_DENY,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void crossAccountIdentityAllowRequiresResourceAllow() {
        CallerContext caller = CallerContext.of(List.of(ALLOW_ALL));

        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.NEUTRAL,
                ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void aGrantToTheCallersOwnAccountDelegatesToItsIdentityPolicies() {
        // IAM User Guide, "AWS account principals": naming an account "delegates authority to the
        // account", so within it the caller's own policies decide; a grant naming the caller
        // itself, or anyone, grants on its own.
        String accountGrant = resourcePolicy("Allow", "\"Principal\":{\"AWS\":\"arn:aws:iam::123456789012:root\"}");
        String everyoneGrant = resourcePolicy("Allow", "\"Principal\":{\"AWS\":\"*\"}");
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        ResourcePolicyDecision delegated = resourceDecision(accountGrant, alice);

        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, delegated);
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of()),
                delegated, ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of(ALLOW_ALL)),
                delegated, ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of()),
                resourceDecision(everyoneGrant, alice), ResourceAccountRelationship.SAME_ACCOUNT,
                "s3:GetObject", "arn:aws:s3:::b/k", null));
    }

    @Test
    void aKeyPolicyAllowingNeitherTheCallerNorItsAccountLeavesItsIdentityPoliciesNoEffect() {
        // KMS developer guide, "Key policies in AWS KMS": "Without permission from the key policy, IAM policies that
        // allow permissions have no effect".
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        String delegatingOther = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::123456789012:root\"},\"Action\":\"kms:DescribeKey\","
                + "\"Resource\":\"*\"}]}";
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        ResourcePolicyDecision encrypt = IamPolicyEvaluator.withRequirement(evaluator.evaluateResourcePolicyFor(
                List.of(delegatingOther), alice, "kms:Encrypt", key, null), true, "kms:Encrypt", key);

        assertEquals(ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, encrypt);
        DecisionRecord refused = evaluator.explain(CallerContext.of(List.of(ALLOW_ALL)), encrypt,
                ResourceAccountRelationship.SAME_ACCOUNT, "kms:Encrypt", key, null);
        assertEquals(Decision.DENY, refused.decision());
        assertEquals(IamPolicyEvaluator.PolicyLayer.RESOURCE, refused.refusal().layer());
        // The action the key policy does delegate is the identity policies' to decide.
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of(ALLOW_ALL)),
                IamPolicyEvaluator.withRequirement(evaluator.evaluateResourcePolicyFor(List.of(delegatingOther),
                        alice, "kms:DescribeKey", key, null), true, "kms:DescribeKey", key),
                ResourceAccountRelationship.SAME_ACCOUNT, "kms:DescribeKey", key, null));
    }

    /**
     * A key policy is evaluated without the keys read for identity policies alone: the KMS developer guide gives
     * {@code kms:ResourceAliases} "IAM policies only", so a key policy's deny on it has nothing to match, while one on
     * {@code kms:KeySpec}, which key policies read, refuses; an identity policy reads both.
     */
    @Test
    void aKeyPolicyIsEvaluatedWithoutTheKeysIdentityPoliciesAloneRead() {
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        Map<String, List<String>> ctx = Map.of("kms:ResourceAliases", List.of("alias/finance-key"),
                "kms:KeySpec", List.of("SYMMETRIC_DEFAULT"));
        String byAlias = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                + "\"Action\":\"kms:DescribeKey\",\"Resource\":\"*\",\"Condition\":{\"ForAnyValue:StringEquals\":"
                + "{\"kms:ResourceAliases\":\"alias/finance-key\"}}}]}";
        String bySpec = byAlias.replace("ForAnyValue:StringEquals", "StringEquals")
                .replace("\"kms:ResourceAliases\":\"alias/finance-key\"", "\"kms:KeySpec\":\"SYMMETRIC_DEFAULT\"");

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                evaluator.evaluateResourcePolicyFor(List.of(byAlias), alice, "kms:DescribeKey", key, ctx));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                evaluator.evaluateResourcePolicyFor(List.of(bySpec), alice, "kms:DescribeKey", key, ctx));
        String identityByAlias = byAlias.replace(",\"Principal\":\"*\"", "");
        assertEquals(Decision.DENY, evaluator.evaluate(CallerContext.of(List.of(ALLOW_ALL, identityByAlias)), null,
                "kms:DescribeKey", key, ctx));
    }

    /**
     * A key policy is evaluated without the key's stored tags: the KMS developer guide gives
     * {@code aws:ResourceTag/tag-key} "IAM policy only", so a key policy's deny on a tag has nothing to match, while an
     * identity policy's does. Only a KMS key's tags are dropped: a bucket policy still reads its resource's tags, and
     * so does a policy evaluated on a KMS alias, a type the table gives no tags.
     */
    @Test
    void aKeyPolicyIsEvaluatedWithoutTheKeysTags() {
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        Map<String, List<String>> ctx = Map.of("aws:ResourceTag/Team", List.of("finance"));
        String byTag = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                + "\"Action\":\"*\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:ResourceTag/team\":\"finance\"}}}]}";

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                evaluator.evaluateResourcePolicyFor(List.of(byTag), alice, "kms:DescribeKey", key, ctx));
        assertEquals(Decision.DENY, evaluator.evaluate(CallerContext.of(List.of(ALLOW_ALL,
                byTag.replace(",\"Principal\":\"*\"", ""))), null, "kms:DescribeKey", key, ctx));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicyFor(List.of(byTag), alice,
                "s3:GetObject", "arn:aws:s3:::finance-bucket/report.csv", ctx));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicyFor(List.of(byTag), alice,
                "kms:DescribeKey", "arn:aws:kms:us-east-1:123456789012:alias/finance-key", ctx));
    }

    @Test
    void onlyAResourceWhosePolicyMustAllowAndHasOneIsRefusedForWantOfIt() {
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        // A key that does not exist has no policy, and its service answers for it.
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                IamPolicyEvaluator.withRequirement(ResourcePolicyDecision.NEUTRAL, false, "kms:Encrypt", key));
        // An alias has no policy of its own, and a bucket's policy is one of either family's to allow.
        assertEquals(ResourcePolicyDecision.NEUTRAL, IamPolicyEvaluator.withRequirement(
                ResourcePolicyDecision.NEUTRAL, true, "kms:DescribeKey",
                "arn:aws:kms:us-east-1:123456789012:alias/app"));
        // Another service's action checked on the key is none of those its policy gives.
        assertEquals(ResourcePolicyDecision.NEUTRAL, IamPolicyEvaluator.withRequirement(
                ResourcePolicyDecision.NEUTRAL, true, "kinesis:StartStreamEncryption", key));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                IamPolicyEvaluator.withRequirement(ResourcePolicyDecision.NEUTRAL, true, "s3:GetObject",
                        "arn:aws:s3:::b/k"));
        for (ResourcePolicyDecision decided : List.of(ResourcePolicyDecision.ALLOW,
                ResourcePolicyDecision.ALLOW_DIRECT, ResourcePolicyDecision.ALLOW_ACCOUNT,
                ResourcePolicyDecision.EXPLICIT_DENY)) {
            assertEquals(decided, IamPolicyEvaluator.withRequirement(decided, true, "kms:Encrypt", key));
        }
        // A caller its identity policies do not allow is refused for that first, as without the requirement.
        assertEquals(IamPolicyEvaluator.PolicyLayer.IDENTITY, evaluator.explain(CallerContext.of(List.of()),
                ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, ResourceAccountRelationship.SAME_ACCOUNT,
                "kms:Encrypt", key, null).refusal().layer());
    }

    @Test
    void aKmsGrantAllowsTheRequestWithoutTheCallersPoliciesAcrossAccountsTooButNotPastAnExplicitDeny() {
        // KMS developer guide: users and roles in another account "cannot use the KMS key until you attach IAM policies
        // that delegate those permissions, or use grants to manage access to the KMS key", and "a caller can be denied
        // access by an explicit DENY statement [...] in the key policy, IAM policy, or grant".
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        for (ResourceAccountRelationship relationship : ResourceAccountRelationship.values()) {
            assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of()),
                    ResourcePolicyDecision.GRANT, relationship, "kms:Encrypt", key, null), relationship.name());
        }
        String denyEncrypt = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Action\":\"kms:Encrypt\",\"Resource\":\"*\"}]}";
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                CallerContext.of(List.of(ALLOW_ALL, denyEncrypt)), ResourcePolicyDecision.GRANT,
                ResourceAccountRelationship.CROSS_ACCOUNT, "kms:Encrypt", key, null));
    }

    @Test
    void aGrantToTheCallersAccountIsTheOwnersHalfOfACrossAccountGrant() {
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of(ALLOW_ALL)),
                ResourcePolicyDecision.ALLOW_ACCOUNT, ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(CallerContext.of(List.of()),
                ResourcePolicyDecision.ALLOW_ACCOUNT, ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject", "arn:aws:s3:::b/k", null));
    }

    @Test
    void aGrantNamingTheCallerWinsOverOneNamingOnlyItsAccount() {
        String both = resourcePolicy("Allow",
                "\"Principal\":{\"AWS\":[\"123456789012\",\"arn:aws:iam::123456789012:role/App\"]}");

        assertEquals(ResourcePolicyDecision.ALLOW, resourceDecision(both, RequestPrincipal.roleSession(
                "arn:aws:sts::123456789012:assumed-role/App/s", "arn:aws:iam::123456789012:role/App")));
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, resourceDecision(both, RequestPrincipal.roleSession(
                "arn:aws:sts::123456789012:assumed-role/Other/s", "arn:aws:iam::123456789012:role/Other")));
    }

    @Test
    void crossAccountResourceAllowRequiresIdentityAllow() {
        CallerContext caller = CallerContext.of(List.of());

        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void crossAccountAccessAllowsWhenIdentityAndResourcePoliciesAllow() {
        CallerContext caller = CallerContext.of(List.of(ALLOW_ALL));

        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void sameAccountDirectUserGrantBypassesBoundaryImplicitDeny() {
        CallerContext caller = new CallerContext(
                List.of(),
                null,
                """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:*","Resource":"*"}
                ]}""");

        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW_DIRECT,
                ResourceAccountRelationship.SAME_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void sameAccountWildcardGrantRemainsLimitedByBoundary() {
        CallerContext caller = new CallerContext(
                List.of(),
                null,
                """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:*","Resource":"*"}
                ]}""");

        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.SAME_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void sameAccountDirectUserGrantDoesNotBypassBoundaryExplicitDeny() {
        CallerContext caller = new CallerContext(
                List.of(),
                null,
                DENY_S3);

        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                ResourcePolicyDecision.ALLOW_DIRECT,
                ResourceAccountRelationship.SAME_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/key",
                null));
    }

    @Test
    void aSameAccountDirectGrantPassesTheSessionPolicysImplicitDenyButNotItsExplicitOne() {
        // The IAM User Guide: permissions granted directly to a session "are not limited by an implicit deny in an
        // identity-based policy, a permissions boundary, or session policy". A grant to the role stays limited.
        CallerContext session = new CallerContext(List.of(), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:*","Resource":"*"}]}""",
                null);

        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(session,
                ResourcePolicyDecision.ALLOW_DIRECT, ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject",
                "arn:aws:s3:::bucket/key", null));
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(session, ResourcePolicyDecision.ALLOW,
                ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", "arn:aws:s3:::bucket/key", null));
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                new CallerContext(List.of(), DENY_S3, null), ResourcePolicyDecision.ALLOW_DIRECT,
                ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", "arn:aws:s3:::bucket/key", null));
    }

    @Test
    void scpDenyWinsOverIdentityAllow() {
        CallerContext caller = adminWithScps(List.of(List.of(DENY_S3)));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "ec2:DescribeInstances", "*", null));
    }

    @Test
    void actionMustBeAllowedAtEveryLevel() {
        // Root allows everything, the OU level only allows s3.
        CallerContext caller = adminWithScps(List.of(List.of(ALLOW_ALL), List.of(ALLOW_S3_ONLY)));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "ec2:DescribeInstances", "*", null));
    }

    @Test
    void scpAllowIsNotAGrant() {
        // SCPs permit s3 but the identity has no policy allowing it: still denied.
        CallerContext caller = CallerContext.of(List.of())
                .withScpLevels(List.of(List.of(ALLOW_ALL)));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
    }

    @Test
    void unparseableScpDeniesEvenWhenTheLevelAlsoHoldsFullAwsAccess() {
        // FullAWSAccess is attached to every target, so a level almost always carries it
        // alongside the customer's guardrail. Dropping the malformed guardrail would leave
        // FullAWSAccess allowing the action — the ceiling has to fail closed instead.
        CallerContext caller = adminWithScps(List.of(List.of(MALFORMED, ALLOW_ALL)));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
    }

    @Test
    void allUnparseableScpsInALevelDeny() {
        CallerContext caller = adminWithScps(List.of(List.of(MALFORMED)));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
    }

    @Test
    void unparseableIdentityPolicyDoesNotAffectOtherPolicies() {
        // Only the SCP ceiling fails closed; identity evaluation keeps skipping bad documents.
        CallerContext caller = CallerContext.of(List.of(MALFORMED, ALLOW_ALL));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
    }

    @Test
    void emptyLevelIsFullAwsAccessSemantics() {
        CallerContext caller = adminWithScps(List.of(List.of(), List.of(ALLOW_ALL)));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "*", null));
    }

    @Test
    void singleValuedConditionKeyStillMatchesUnderTheMultiValuedContext() {
        // A plain (non-set) operator against a one-element list keeps today's semantics:
        // the first value is compared against the OR of the policy's condition values.
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
               "Condition":{"StringEquals":{"aws:PrincipalArn":"arn:aws:iam::111122223333:user/alice"}}}
            ]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "s3:GetObject", "arn:aws:s3:::bucket/key",
                Map.of("aws:PrincipalArn", List.of("arn:aws:iam::111122223333:user/alice"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "s3:GetObject", "arn:aws:s3:::bucket/key",
                Map.of("aws:PrincipalArn", List.of("arn:aws:iam::111122223333:user/bob"))));
    }

    private static final String LEADING_KEYS_FOR_ALL = """
        {"Version":"2012-10-17","Statement":[
          {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
           "Condition":{"ForAllValues:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
        ]}""";

    @Test
    void forAllValuesRequiresEveryContextValueToMatch() {
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(LEADING_KEYS_FOR_ALL), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(LEADING_KEYS_FOR_ALL), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_bob"))));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(LEADING_KEYS_FOR_ALL), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice", "USER_alice_2"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(LEADING_KEYS_FOR_ALL), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice", "USER_bob"))));
    }

    @Test
    void forAnyValueRequiresAtLeastOneContextValueToMatch() {
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"ForAnyValue:StringEquals":{"dynamodb:LeadingKeys":["USER_alice"]}}}
            ]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_bob", "USER_alice"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_bob", "USER_carol"))));
    }

    @Test
    void emptySetMatchesForAllValuesAndNotForAnyValue() {
        // AWS: ForAllValues over an empty set is vacuously true; ForAnyValue is false.
        String anyValue = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"ForAnyValue:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
            ]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(LEADING_KEYS_FOR_ALL), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.<String>of())));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(anyValue), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.<String>of())));
    }

    @Test
    void forAllValuesMatchesWhenTheKeyIsAbsent() {
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(LEADING_KEYS_FOR_ALL), "dynamodb:GetItem", "*", Map.of()));
        assertEquals(Decision.ALLOW, evaluator.evaluate(CallerContext.of(List.of(LEADING_KEYS_FOR_ALL)),
                List.of(), "dynamodb:GetItem", "*", Map.of()));
    }

    @Test
    void forAllValuesExplicitDenyMatchesWhenTheKeyIsAbsent() {
        String deny = LEADING_KEYS_FOR_ALL.replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
        assertEquals(Decision.DENY, evaluator.evaluate(CallerContext.of(List.of(ALLOW_ALL, deny)),
                List.of(), "dynamodb:GetItem", "*", Map.of()));
        assertEquals(IamPolicyEvaluator.SimulationDecision.EXPLICIT_DENY, evaluator.simulatePrincipalPolicy(
                CallerContext.of(List.of(ALLOW_ALL, deny)), "dynamodb:GetItem", "*", Map.of()));
    }

    @Test
    void forAllValuesMissingKeyStillRequiresOtherConditionKeysToMatch() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"ForAllValues:StringLike":{
                     "dynamodb:LeadingKeys":["USER_alice*"],"aws:TagKeys":["environment"]}}}
                ]}""";
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "dynamodb:GetItem", "*",
                Map.of("aws:TagKeys", List.of("unapproved"))));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), "dynamodb:GetItem", "*",
                Map.of("aws:TagKeys", List.of("environment"))));
    }

    @Test
    void unknownForAllValuesOperatorsDoNotMatchMissingKeys() {
        for (String operator : List.of("ForAllValues:StringTypo", "ForAllValues:ForAnyValue:StringLike")) {
            String allow = """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                       "Condition":{"%s":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
                    ]}""".formatted(operator);
            String deny = allow.replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
            assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                    List.of(allow), "dynamodb:GetItem", "*", Map.of()));
            assertEquals(Decision.DENY, evaluator.evaluate(CallerContext.of(List.of(allow)),
                    List.of(), "dynamodb:GetItem", "*", Map.of()));
            assertEquals(IamPolicyEvaluator.SimulationDecision.ALLOWED, evaluator.simulatePrincipalPolicy(
                    CallerContext.of(List.of(ALLOW_ALL, deny)), "dynamodb:GetItem", "*", Map.of()));
            assertEquals(Decision.ALLOW, evaluator.evaluate(CallerContext.of(List.of(ALLOW_ALL, deny)),
                    List.of(), "dynamodb:GetItem", "*", Map.of()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ForAllValues:StringTypoIfExists", "ForAnyValue:StringTypoIfExists",
            "StringTypoIfExists", "ForAllValues:Null", "ForAnyValue:Null", "NullIfExists",
            "ForAllValues:NullIfExists", "ForAnyValue:NullIfExists"})
    void unsupportedOperatorsCannotBypassConditionChecks(String operator) {
        String allow = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"%s":{"dynamodb:LeadingKeys":["true"]}}}
                ]}""".formatted(operator);
        String deny = allow.replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
        List<Map<String, List<String>>> contexts = List.of(Map.of(),
                Map.of("dynamodb:LeadingKeys", List.of()),
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice")));
        for (Map<String, List<String>> context : contexts) {
            assertFalse(IamPolicyEvaluator.isSupportedConditionOperator(operator));
            assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                    List.of(allow), "dynamodb:GetItem", "*", context));
            assertEquals(Decision.DENY, evaluator.evaluate(CallerContext.of(List.of(allow)),
                    List.of(), "dynamodb:GetItem", "*", context));
            assertEquals(IamPolicyEvaluator.SimulationDecision.ALLOWED, evaluator.simulatePrincipalPolicy(
                    CallerContext.of(List.of(ALLOW_ALL, deny)), "dynamodb:GetItem", "*", context));
            assertEquals(Decision.ALLOW, evaluator.evaluate(CallerContext.of(List.of(ALLOW_ALL, deny)),
                    List.of(), "dynamodb:GetItem", "*", context));
        }
    }

    @Test
    void setOperatorComposesWithIfExists() {
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"ForAnyValue:StringEqualsIfExists":{"dynamodb:LeadingKeys":["USER_alice"]}}}
            ]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*", Map.of()));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_bob"))));
    }

    @Test
    void nullGuardBlocksTheVacuousForAllValuesAllowWhenTheKeyIsAbsent() {
        // The idiomatic AWS pairing: ForAllValues plus Null:false so the vacuous
        // empty-set truth cannot grant access when the key was never populated.
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{
                 "ForAllValues:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]},
                 "Null":{"dynamodb:LeadingKeys":"false"}}}
            ]}""";

        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*", Map.of()));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice"))));
    }

    @Test
    void setOperatorPrefixIsMatchedCaseSensitively() {
        // AWS spells these exactly "ForAllValues:" / "ForAnyValue:". A different spelling is
        // an unknown operator and must not silently behave like the real thing.
        String allValues = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"forallvalues:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
            ]}""";
        String anyValue = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"forAnyValue:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
            ]}""";

        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(allValues), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(anyValue), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice"))));
    }

    @Test
    void negatedOperatorOnAnAbsentKeyHolds() {
        // IAM User Guide, condition operators: when the condition requires that the key is not
        // matched and the key is not present, the condition is true. A Deny written that way
        // applies to a request that does not carry the key.
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sqs:SendMessage","Resource":"*"},
              {"Effect":"Deny","Action":"sqs:SendMessage","Resource":"*",
               "Condition":{"ArnNotLike":{"aws:SourceArn":"arn:aws:sns:us-east-1:111122223333:*"}}}
            ]}""";

        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "sqs:SendMessage", "*", Map.of()));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "sqs:SendMessage", "*",
                Map.of("aws:SourceArn", List.of("arn:aws:sns:us-east-1:999999999999:topic"))));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "sqs:SendMessage", "*",
                Map.of("aws:SourceArn", List.of("arn:aws:sns:us-east-1:111122223333:topic"))));
    }

    @Test
    void negatedSetOperatorOnAnAbsentKeyKeepsTheSetOperatorRule() {
        // The set operators have their own rule for an absent key: ForAnyValue with a Deny effect
        // evaluates as no match when the key is not present (IAM User Guide, set operators).
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*"},
              {"Effect":"Deny","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"ForAnyValue:StringNotEquals":{"dynamodb:Attributes":["name"]}}}
            ]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*", Map.of()));
    }

    @Test
    void forAllValuesWithANegatedOperatorAndsAcrossThePolicyValues() {
        // The deny-list idiom for dynamodb:Attributes: allow only while none of the
        // attributes the request touches is one of the forbidden names. AWS ANDs the
        // negated match across the listed values; an OR would let "ssn" through as long
        // as it differed from "secret".
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"ForAllValues:StringNotEquals":{"dynamodb:Attributes":["secret","ssn"]}}}
            ]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:Attributes", List.of("name", "email"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:Attributes", List.of("name", "ssn"))));
    }

    @Test
    void nullTreatsAPresentButEmptySetAsAbsent() {
        // Same idiomatic pairing as the key-absent case, but here the key is present with an
        // empty set. AWS treats an empty-set key as nonexistent for Null, so the Null:false
        // guard must still block the vacuous ForAllValues allow.
        String policy = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{
                 "ForAllValues:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]},
                 "Null":{"dynamodb:LeadingKeys":"false"}}}
            ]}""";

        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of())));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(
                List.of(policy), "dynamodb:GetItem", "*",
                Map.of("dynamodb:LeadingKeys", List.of("USER_alice"))));
    }

    @Test
    void sameDocumentIsParsedOnce() throws Exception {
        ObjectMapper mapper = spy(JacksonConfig.jsonMapper());
        IamPolicyEvaluator cachingEvaluator = new IamPolicyEvaluator(mapper);
        CallerContext caller = CallerContext.of(List.of(ALLOW_S3_ONLY));

        assertEquals(Decision.ALLOW, cachingEvaluator.evaluate(caller, null, "s3:GetObject", "*", null));
        assertEquals(Decision.DENY, cachingEvaluator.evaluate(caller, null, "sqs:SendMessage", "*", null));

        verify(mapper, times(1)).readTree(anyString());
    }

    @Test
    void malformedDocumentIsParsedOnceAndStillDeniesScpLevel() throws Exception {
        ObjectMapper mapper = spy(JacksonConfig.jsonMapper());
        IamPolicyEvaluator cachingEvaluator = new IamPolicyEvaluator(mapper);
        CallerContext caller = adminWithScps(List.of(List.of(MALFORMED, ALLOW_ALL)));

        assertEquals(Decision.DENY, cachingEvaluator.evaluate(caller, null, "s3:GetObject", "*", null));
        assertEquals(Decision.DENY, cachingEvaluator.evaluate(caller, null, "s3:GetObject", "*", null));

        verify(mapper, times(1)).readTree(MALFORMED);
        verify(mapper, times(1)).readTree(ALLOW_ALL);
    }

    @Test
    void cacheIsClearedWhenBoundIsExceeded() throws Exception {
        ObjectMapper mapper = spy(JacksonConfig.jsonMapper());
        IamPolicyEvaluator cachingEvaluator = new IamPolicyEvaluator(mapper);
        String first = sidDocument(0);
        cachingEvaluator.evaluate(CallerContext.of(List.of(first)), null, "s3:GetObject", "*", null);
        for (int i = 1; i <= IamPolicyEvaluator.MAX_CACHED_DOCUMENTS; i++) {
            cachingEvaluator.evaluate(CallerContext.of(List.of(sidDocument(i))), null, "s3:GetObject", "*", null);
        }

        cachingEvaluator.evaluate(CallerContext.of(List.of(first)), null, "s3:GetObject", "*", null);

        verify(mapper, times(2)).readTree(first);
    }

    @Test
    void actionMatchingIsCaseInsensitive() {
        String mixedCase = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"S3:GetObject\",\"Resource\":\"arn:aws:s3:::bucket/*\"},"
                + "{\"Effect\":\"Deny\",\"NotAction\":\"s3:*\",\"Resource\":\"*\"}]}";
        CallerContext caller = CallerContext.of(List.of(mixedCase));

        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:getobject", "arn:aws:s3:::bucket/key", null));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "S3:GETOBJECT", "arn:aws:s3:::bucket/key", null));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "SQS:SendMessage", "arn:aws:sqs:us-east-1:000000000000:q", null));
    }

    @Test
    void resourceMatchingIsCaseSensitive() {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"iam:GetUser\","
                + "\"Resource\":\"arn:aws:iam::000000000000:user/Bob\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"arn:aws:s3:::bucket/Private/*\"}]}";
        CallerContext caller = CallerContext.of(List.of(policy));

        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "iam:GetUser", "arn:aws:iam::000000000000:user/Bob", null));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "iam:GetUser", "arn:aws:iam::000000000000:user/bob", null));
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/Private/report.csv", null));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/private/report.csv", null));
    }

    @Test
    void notResourceMatchingIsCaseSensitive() {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Deny\",\"Action\":\"s3:*\","
                + "\"NotResource\":\"arn:aws:s3:::bucket/Public/*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}]}";
        CallerContext caller = CallerContext.of(List.of(policy));

        assertEquals(Decision.ALLOW,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/Public/index.html", null));
        assertEquals(Decision.DENY,
                evaluator.evaluate(caller, null, "s3:GetObject", "arn:aws:s3:::bucket/public/index.html", null));
    }

    private static String sidDocument(int sid) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"S" + sid + "\",\"Effect\":\"Allow\","
                + "\"Action\":\"s3:*\",\"Resource\":\"*\"}]}";
    }

    @Test
    void evaluatesResourcePolicyPrincipalTypes() {
        // Wildcard '*'
        String wildcard = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(wildcard), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(wildcard), null, "s3:GetObject", "arn:aws:s3:::b/k", null));

        // AWS wildcard '{"AWS":"*"}'
        String awsWildcard = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(awsWildcard), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        // IAM User Guide, "All principals": "For anonymous users, the following elements are equivalent".
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(awsWildcard), null, "s3:GetObject", "arn:aws:s3:::b/k", null));

        // Specific IAM user ARN
        String userPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::123456789012:user/alice"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, evaluator.evaluateResourcePolicy(
                List.of(userPolicy), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(userPolicy), "arn:aws:iam::123456789012:user/bob", "s3:GetObject", "arn:aws:s3:::b/k", null));

        // IAM role matches assumed-role ARN
        String rolePolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::123456789012:role/r"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(rolePolicy), "arn:aws:sts::123456789012:assumed-role/r/sess", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(rolePolicy), "arn:aws:sts::123456789012:assumed-role/other/sess", "s3:GetObject", "arn:aws:s3:::b/k", null));

        // The same in the China partition: the session's role and the root principal are matched
        // in the partition the ARNs carry, not a fixed arn:aws:
        String chinaRolePolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws-cn:iam::123456789012:role/r"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(chinaRolePolicy), "arn:aws-cn:sts::123456789012:assumed-role/r/sess", "s3:GetObject", "arn:aws-cn:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(rolePolicy), "arn:aws-cn:sts::123456789012:assumed-role/r/sess", "s3:GetObject", "arn:aws-cn:s3:::b/k", null));
        String chinaRootPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws-cn:iam::123456789012:root"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, evaluator.evaluateResourcePolicy(
                List.of(chinaRootPolicy), "arn:aws-cn:iam::123456789012:user/alice", "s3:GetObject", "arn:aws-cn:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(chinaRootPolicy), "arn:aws-cn:iam::999999999999:user/bob", "s3:GetObject", "arn:aws-cn:s3:::b/k", null));
        // An account id is scoped to its partition: the China root grant does not reach the
        // commercial account of the same number, nor the other way round.
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(chinaRootPolicy), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        String commercialRootPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::123456789012:root"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(commercialRootPolicy), "arn:aws-cn:iam::123456789012:user/alice", "s3:GetObject", "arn:aws-cn:s3:::b/k", null));

        // 12-digit account ID and root ARN match account principals
        String acctPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"123456789012"},"Action":"s3:*","Resource":"*"}]}""";
        String rootPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::123456789012:root"},"Action":"s3:*","Resource":"*"}]}""";
        for (String p : List.of(acctPolicy, rootPolicy)) {
            assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, evaluator.evaluateResourcePolicy(
                    List.of(p), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
            assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                    List.of(p), "arn:aws:iam::999999999999:user/bob", "s3:GetObject", "arn:aws:s3:::b/k", null));
        }

        // Service principal and array of principals
        String servicePolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicyFor(List.of(servicePolicy),
                RequestPrincipal.service("lambda.amazonaws.com"), "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(List.of(servicePolicy),
                RequestPrincipal.service("ec2.amazonaws.com"), "s3:GetObject", "arn:aws:s3:::b/k", null));
        // An IAM caller is never a service, whatever its name says.
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(servicePolicy), "lambda.amazonaws.com", "s3:GetObject", "arn:aws:s3:::b/k", null));

        String arrayPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":["arn:aws:iam::123456789012:user/alice","arn:aws:iam::123456789012:user/bob"]},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, evaluator.evaluateResourcePolicy(
                List.of(arrayPolicy), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, evaluator.evaluateResourcePolicy(
                List.of(arrayPolicy), "arn:aws:iam::123456789012:user/bob", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(arrayPolicy), "arn:aws:iam::123456789012:user/charlie", "s3:GetObject", "arn:aws:s3:::b/k", null));
    }

    @Test
    void eachPrincipalTypeMatchesOnlyTheCallersItCanName() {
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        RequestPrincipal sns = RequestPrincipal.service("sns.amazonaws.com");
        // {"Service": "*"} is not a form AWS accepts: it matches no one, an IAM caller least of all.
        String serviceWildcard = resourcePolicy("Allow", "\"Principal\":{\"Service\":\"*\"}");
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(serviceWildcard, alice));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(serviceWildcard, sns));
        // Federated names callers of its own kind, never an IAM identity; CanonicalUser names one
        // account by its canonical ID, never every account.
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(resourcePolicy("Allow", "\"Principal\":{\"Federated\":\"*\"}"), alice));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(resourcePolicy("Allow", "\"Principal\":{\"CanonicalUser\":\"*\"}"), alice));
        // {"AWS": "*"} covers services too: an FIS Deny pausing DynamoDB replication names the
        // replication service that way. Any other AWS entry names IAM identities only.
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                resourceDecision(resourcePolicy("Deny", "\"Principal\":{\"AWS\":\"*\"}"), sns));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(resourcePolicy("Allow", "\"Principal\":{\"AWS\":\"123456789012\"}"), sns));
        // A Service entry names one service, exactly.
        String snsOnly = resourcePolicy("Allow", "\"Principal\":{\"Service\":\"sns.amazonaws.com\"}");
        assertEquals(ResourcePolicyDecision.ALLOW, resourceDecision(snsOnly, sns));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(snsOnly, RequestPrincipal.service("sqs.amazonaws.com")));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(snsOnly, alice));
        // NotPrincipal is typed the same way.
        String allButSns = resourcePolicy("Deny", "\"NotPrincipal\":{\"Service\":\"sns.amazonaws.com\"}");
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, resourceDecision(allButSns, alice));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(allButSns, sns));
    }

    @Test
    void aRoleSessionMatchesItsRoleByTheRolesOwnArn() {
        // The session ARN names the role without its path; the role's own ARN keeps it. A grant naming the session
        // itself grants to it directly.
        RequestPrincipal session = RequestPrincipal.roleSession(
                "arn:aws:sts::111111111111:assumed-role/App/s", "arn:aws:iam::111111111111:role/team/App");
        assertEquals(ResourcePolicyDecision.ALLOW, resourceDecision(resourcePolicy("Allow",
                "\"Principal\":{\"AWS\":\"arn:aws:iam::111111111111:role/team/App\"}"), session));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(resourcePolicy("Allow",
                "\"Principal\":{\"AWS\":\"arn:aws:iam::111111111111:role/App\"}"), session));
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, resourceDecision(resourcePolicy("Allow",
                "\"Principal\":{\"AWS\":\"arn:aws:sts::111111111111:assumed-role/App/s\"}"), session));
    }

    @Test
    void aServicePrincipalIsDecidedByTheResourcePolicyAlone() {
        String sns = "sns.amazonaws.com";
        String allowSns = resourcePolicy("Allow", "\"Principal\":{\"Service\":\"sns.amazonaws.com\"}");
        // No identity policy, boundary or SCP stands behind a service: silence denies.
        assertEquals(Decision.DENY, evaluator.evaluateServicePrincipal(null, sns, "sqs:SendMessage", "*", null));
        assertEquals(Decision.DENY, evaluator.evaluateServicePrincipal(
                List.of(resourcePolicy("Allow", "\"Principal\":{\"AWS\":\"123456789012\"}")),
                sns, "sqs:SendMessage", "*", null));
        assertEquals(Decision.ALLOW, evaluator.evaluateServicePrincipal(
                List.of(allowSns), sns, "sqs:SendMessage", "*", null));
        assertEquals(Decision.DENY, evaluator.evaluateServicePrincipal(
                List.of(allowSns, resourcePolicy("Deny", "\"Principal\":{\"AWS\":\"*\"}")),
                sns, "sqs:SendMessage", "*", null));
    }

    @Test
    void aCanonicalUserNamesTheIamIdentitiesOfItsAccount() {
        // S3 bucket policies can name an account by its canonical user ID (IAM User Guide, "AWS
        // account principals"): the 64-hex value S3 reports as owner, which Floci derives from
        // the account. The account ID itself still matches, for policies written when Floci
        // reported the account as the canonical ID.
        String canonical = resourcePolicy("Allow", "\"Principal\":{\"CanonicalUser\":\""
                + AwsCanonicalUserId.forAccount("123456789012") + "\"}");
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT,
                resourceDecision(canonical, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice")));
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, resourceDecision(canonical, RequestPrincipal.roleSession(
                "arn:aws:sts::123456789012:assumed-role/App/s", "arn:aws:iam::123456789012:role/team/App")));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(canonical, RequestPrincipal.iam("arn:aws:iam::210987654321:user/alice")));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(canonical, RequestPrincipal.service("sns.amazonaws.com")));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(canonical, RequestPrincipal.anonymous()));
    }

    @Test
    void aGrantNamingTheRoleSessionIsDirectButOneNamingTheRoleIsNot() {
        // The IAM User Guide: a grant to "an IAM role session ARN" is direct, one to "an IAM role ARN" is "limited by
        // an implicit deny in a permissions boundary or session policy", and those policies "do not limit
        // permissions granted using the aws:PrincipalArn condition key with a wildcard(*) in the Principal element".
        String roleArn = "arn:aws:iam::123456789012:role/team/app";
        RequestPrincipal session = RequestPrincipal.roleSession(
                "arn:aws:sts::123456789012:assumed-role/app/s1", roleArn);
        Map<String, List<String>> ctx = Map.of("aws:PrincipalArn", List.of(roleArn));
        String namingTheSession = resourcePolicy("Allow",
                "\"Principal\":{\"AWS\":\"arn:aws:sts::123456789012:assumed-role/app/s1\"}");
        String namingTheRole = resourcePolicy("Allow", "\"Principal\":{\"AWS\":\"" + roleArn + "\"}");
        String pinnedToTheRole = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*",
              "Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}]}""".formatted(roleArn);

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT,
                evaluator.evaluateResourcePolicyFor(List.of(namingTheSession), session, "s3:GetObject", "*", ctx));
        assertEquals(ResourcePolicyDecision.ALLOW,
                evaluator.evaluateResourcePolicyFor(List.of(namingTheRole), session, "s3:GetObject", "*", ctx));
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT,
                evaluator.evaluateResourcePolicyFor(List.of(pinnedToTheRole), session, "s3:GetObject", "*", ctx));
    }

    @Test
    void aGrantNamingTheFederatedUserIsDirect() {
        // The IAM User Guide: "resource-based policies that grant permissions to a federated user ARN grant
        // permissions directly to the session".
        RequestPrincipal federated = RequestPrincipal.iam("arn:aws:sts::123456789012:federated-user/bob");
        String namingTheSession = resourcePolicy("Allow",
                "\"Principal\":{\"AWS\":\"arn:aws:sts::123456789012:federated-user/bob\"}");

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, evaluator.evaluateResourcePolicyFor(List.of(namingTheSession),
                federated, "s3:GetObject", "*", Map.of("aws:PrincipalArn", List.of(federated.arn()))));
    }

    @Test
    void anAccountWrittenAsTheCanonicalIdStillMatches() {
        String legacy = resourcePolicy("Allow", "\"Principal\":{\"CanonicalUser\":\"123456789012\"}");
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT,
                resourceDecision(legacy, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice")));
    }

    @Test
    void onlyAGrantNamingTheUserExactlyIsDirect() {
        // A grant names a user directly by its exact ARN, or by "*" with aws:PrincipalArn pinned to
        // it. One that reaches the user through a pattern is not direct, and a Deny still wins.
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        Map<String, List<String>> ctx = Map.of("aws:PrincipalArn", List.of(alice.arn()));
        String exact = resourcePolicy("Allow", "\"Principal\":{\"AWS\":\"arn:aws:iam::123456789012:user/alice\"}");
        String pinned = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*",
              "Condition":{"ArnEquals":{"aws:PrincipalArn":"arn:aws:iam::123456789012:user/alice"}}}]}""";
        String pattern = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*"},"Action":"*","Resource":"*",
              "Condition":{"ArnLike":{"aws:PrincipalArn":"arn:aws:iam::123456789012:user/*"}}}]}""";
        String pinnedDeny = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":"*","Action":"*","Resource":"*",
               "Condition":{"StringEquals":{"aws:PrincipalArn":"arn:aws:iam::123456789012:user/alice"}}},
              {"Effect":"Deny","Principal":"*","Action":"*","Resource":"*",
               "Condition":{"ArnEquals":{"aws:PrincipalArn":"arn:aws:iam::123456789012:user/alice"}}}]}""";

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT,
                evaluator.evaluateResourcePolicyFor(List.of(exact), alice, "s3:GetObject", "*", ctx));
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT,
                evaluator.evaluateResourcePolicyFor(List.of(pinned), alice, "s3:GetObject", "*", ctx));
        assertEquals(ResourcePolicyDecision.ALLOW,
                evaluator.evaluateResourcePolicyFor(List.of(pattern), alice, "s3:GetObject", "*", ctx));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                evaluator.evaluateResourcePolicyFor(List.of(pinnedDeny), alice, "s3:GetObject", "*", ctx));
    }

    private static String resourcePolicy(String effect, String principal) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\"," + principal
                + ",\"Action\":\"*\",\"Resource\":\"*\"}]}";
    }

    private ResourcePolicyDecision resourceDecision(String policy, RequestPrincipal principal) {
        return evaluator.evaluateResourcePolicyFor(List.of(policy), principal, "sqs:SendMessage", "*", null);
    }

    @Test
    void evaluatesResourcePolicyDenyAndNotPrincipal() {
        // NotPrincipal inversion: anyone NOT alice is denied; alice is spared when her account is
        // named with her (IAM User Guide, "AWS JSON policy elements: NotPrincipal")
        String notPrincipal = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","NotPrincipal":{"AWS":["arn:aws:iam::123456789012:user/alice","arn:aws:iam::123456789012:root"]},"Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(notPrincipal), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicy(
                List.of(notPrincipal), "arn:aws:iam::123456789012:user/bob", "s3:GetObject", "arn:aws:s3:::b/k", null));

        // Explicit Deny overrides Allow
        String denyWins = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":"*","Action":"s3:*","Resource":"*"},
              {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::123456789012:user/alice"},"Action":"s3:*","Resource":"*"}
            ]}""";
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicy(
                List.of(denyWins), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(denyWins), "arn:aws:iam::123456789012:user/bob", "s3:GetObject", "arn:aws:s3:::b/k", null));

        // Resource policy statement without Principal matches nothing
        String noPrincipal = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(noPrincipal), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k", null));
    }

    @Test
    void aDenysNotPrincipalSparesAnIamCallerOnlyWhenItNamesItsAccountToo() {
        // IAM User Guide, "AWS JSON policy elements: NotPrincipal": without the account ARN, "the
        // policy might deny access to the entire account containing the principal".
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");
        RequestPrincipal session = RequestPrincipal.roleSession(
                "arn:aws:sts::123456789012:assumed-role/App/s", "arn:aws:iam::123456789012:role/App");
        RequestPrincipal root = RequestPrincipal.iam("arn:aws:iam::123456789012:root");

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, resourceDecision(resourcePolicy("Deny",
                "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::123456789012:user/alice\"}"), alice));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, resourceDecision(resourcePolicy("Deny",
                "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::123456789012:role/App\"}"), session));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(resourcePolicy("Deny",
                "\"NotPrincipal\":{\"AWS\":[\"arn:aws:iam::123456789012:role/App\",\"123456789012\"]}"), session));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, resourceDecision(resourcePolicy("Deny",
                "\"NotPrincipal\":{\"AWS\":\"123456789012\"}"), alice));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(resourcePolicy("Deny",
                "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::123456789012:root\"}"), root));
    }

    @Test
    void aDenysNotPrincipalNeverSparesACallerWithAPermissionsBoundary() {
        // IAM User Guide: it "will always deny any IAM principal that has a permissions boundary
        // policy attached, regardless of the values specified in the NotPrincipal element".
        String sparesAlice = resourcePolicy("Deny", "\"NotPrincipal\":{\"AWS\":"
                + "[\"arn:aws:iam::123456789012:user/alice\",\"arn:aws:iam::123456789012:root\"]}");
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");

        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(sparesAlice, alice));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                resourceDecision(sparesAlice, new RequestPrincipal(RequestPrincipal.Type.IAM, alice.arn(), null, null, true)));
    }

    @Test
    void anAllowsNotPrincipalGrantsEveryoneItDoesNotName() {
        // Access Analyzer warns that Allow with NotPrincipal "can grant permissions to anonymous
        // principals"; whoever it names, at any level, is left out.
        String allButAlice = resourcePolicy("Allow",
                "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::123456789012:user/alice\"}");

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(allButAlice, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice")));
        assertEquals(ResourcePolicyDecision.ALLOW,
                resourceDecision(allButAlice, RequestPrincipal.iam("arn:aws:iam::123456789012:user/bob")));
        assertEquals(ResourcePolicyDecision.ALLOW, resourceDecision(allButAlice, RequestPrincipal.anonymous()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"NotPrincipal\":[]",
        "\"NotPrincipal\":[123]",
        "\"NotPrincipal\":{}",
        "\"NotPrincipal\":{\"AWS\":[]}",
        "\"NotPrincipal\":{\"AWS\":123}",
    })
    void aNotPrincipalThatNamesNobodyCoversNobody(String notPrincipal) {
        // A principal is written as a string, so an element whose entries are no strings names
        // nobody, as a NotAction or NotResource naming nothing excludes nothing and so matches
        // nothing. An Allow sparing nobody would otherwise cover every caller there is.
        RequestPrincipal alice = RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice");

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(resourcePolicy("Allow", notPrincipal), alice));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(resourcePolicy("Allow", notPrincipal), RequestPrincipal.anonymous()));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(resourcePolicy("Deny", notPrincipal), alice));
    }

    @Test
    void aPrincipalThatNamesNobodyDecidesTheStatementItIsWrittenIn() {
        // A statement carrying both elements is a shape the grammar does not describe, and the
        // Principal decides it either way, so one naming nobody leaves the statement matching
        // nobody rather than handing the decision to the NotPrincipal beside it.
        String both = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":[],"
                + "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::123456789012:user/alice\"},"
                + "\"Action\":\"*\",\"Resource\":\"*\"}]}";

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(both, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice")));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(both, RequestPrincipal.iam("arn:aws:iam::123456789012:user/bob")));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(both, RequestPrincipal.anonymous()));
    }

    @Test
    void thePrincipalsNamedBesideAnEntryThatIsNoStringAreStillNamed() {
        String allButAlice = resourcePolicy("Allow",
                "\"NotPrincipal\":{\"AWS\":[123,\"arn:aws:iam::123456789012:user/alice\"]}");

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecision(allButAlice, RequestPrincipal.iam("arn:aws:iam::123456789012:user/alice")));
        assertEquals(ResourcePolicyDecision.ALLOW,
                resourceDecision(allButAlice, RequestPrincipal.iam("arn:aws:iam::123456789012:user/bob")));
    }

    @Test
    void evaluatesResourcePolicyConditionsAndIdentityParity() {
        String condPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:*","Resource":"*",
             "Condition":{"StringEquals":{"aws:SecureTransport":"true"}}}]}""";
        assertEquals(ResourcePolicyDecision.ALLOW, evaluator.evaluateResourcePolicy(
                List.of(condPolicy), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k",
                Map.of("aws:SecureTransport", List.of("true"))));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(condPolicy), "arn:aws:iam::123456789012:user/alice", "s3:GetObject", "arn:aws:s3:::b/k",
                Map.of("aws:SecureTransport", List.of("false"))));

        // Identity-based policy without Principal matches regardless of caller principal
        String identityPolicy = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";
        CallerContext caller = CallerContext.of(List.of(identityPolicy))
                .withPrincipalArn("arn:aws:iam::123456789012:user/alice");
        assertEquals(Decision.ALLOW, evaluator.evaluate(
                caller, null, "s3:GetObject", "arn:aws:s3:::b/k", null));
    }

    @Test
    void booleanResourcePolicyConditionAcceptsJsonBooleanValue() {
        String denySignedPrincipal = """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*",
                  "Condition":{"Bool":{"aws:PrincipalIsAWSService":false}}
                }]}""";
        String principal = "arn:aws:iam::123456789012:user/alice";
        String resource = "arn:aws:s3:::bucket/key";

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicy(
                List.of(denySignedPrincipal), principal, "s3:GetObject", resource,
                Map.of("aws:PrincipalIsAWSService", List.of("false"))));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicy(
                List.of(denySignedPrincipal), principal, "s3:GetObject", resource,
                Map.of("aws:PrincipalIsAWSService", List.of("true"))));
    }

    @Test
    void crossAccountEvaluationRequiresBothIdentityAndResourcePolicies() {
        String bucketPolicy = """
            {"Version":"2012-10-17","Statement":[{
              "Effect":"Allow",
              "Principal":{"AWS":"arn:aws:iam::111111111111:user/alice"},
              "Action":"s3:GetObject",
              "Resource":"arn:aws:s3:::account-b-bucket/*"
            }]}""";

        // 1. Cross-account caller without identity permission is denied despite bucket policy allow
        CallerContext callerWithoutIdentity = CallerContext.of(List.of())
                .withPrincipalArn("arn:aws:iam::111111111111:user/alice");
        ResourcePolicyDecision resourceDecision = evaluator.evaluateResourcePolicy(
                List.of(bucketPolicy), "arn:aws:iam::111111111111:user/alice", "s3:GetObject", "arn:aws:s3:::account-b-bucket/file.txt", null);
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, resourceDecision);
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                callerWithoutIdentity,
                resourceDecision,
                ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::account-b-bucket/file.txt",
                null));

        // 2. Cross-account caller with matching identity permission is allowed
        String identityPolicy = """
            {"Version":"2012-10-17","Statement":[{
              "Effect":"Allow",
              "Action":"s3:GetObject",
              "Resource":"arn:aws:s3:::account-b-bucket/*"
            }]}""";
        CallerContext callerWithIdentity = CallerContext.of(List.of(identityPolicy))
                .withPrincipalArn("arn:aws:iam::111111111111:user/alice");
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(
                callerWithIdentity,
                resourceDecision,
                ResourceAccountRelationship.CROSS_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::account-b-bucket/file.txt",
                null));
    }

    @Test
    void sameAccountDirectUserBypassesBoundaryWhileAccountGrantDoesNot() {
        String boundaryOmittingS3 = """
            {"Version":"2012-10-17","Statement":[{
              "Effect":"Allow",
              "Action":"dynamodb:*",
              "Resource":"*"
            }]}""";
        CallerContext caller = new CallerContext(
                List.of(),
                null,
                boundaryOmittingS3,
                null,
                "arn:aws:iam::111111111111:user/alice");

        // Direct user ARN in bucket policy bypasses boundary implicit deny
        String directUserPolicy = """
            {"Version":"2012-10-17","Statement":[{
              "Effect":"Allow",
              "Principal":{"AWS":"arn:aws:iam::111111111111:user/alice"},
              "Action":"s3:GetObject",
              "Resource":"arn:aws:s3:::bucket/*"
            }]}""";
        ResourcePolicyDecision directDecision = evaluator.evaluateResourcePolicy(
                List.of(directUserPolicy), "arn:aws:iam::111111111111:user/alice", "s3:GetObject", "arn:aws:s3:::bucket/k", null);
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, directDecision);
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(
                caller,
                directDecision,
                ResourceAccountRelationship.SAME_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/k",
                null));

        // Account delegation or root grant in bucket policy does not bypass boundary implicit deny
        String accountGrantPolicy = """
            {"Version":"2012-10-17","Statement":[{
              "Effect":"Allow",
              "Principal":{"AWS":"arn:aws:iam::111111111111:root"},
              "Action":"s3:GetObject",
              "Resource":"arn:aws:s3:::bucket/*"
            }]}""";
        ResourcePolicyDecision accountDecision = evaluator.evaluateResourcePolicy(
                List.of(accountGrantPolicy), "arn:aws:iam::111111111111:user/alice", "s3:GetObject", "arn:aws:s3:::bucket/k", null);
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, accountDecision);
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(
                caller,
                accountDecision,
                ResourceAccountRelationship.SAME_ACCOUNT,
                "s3:GetObject",
                "arn:aws:s3:::bucket/k",
                null));
    }

    @Test
    void contextKeysReferencedInCollectsKeysAcrossStatementsAndDocumentsInEncounterOrder() {
        String policyWithTwoKeys = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
               "Condition":{"StringEquals":{"aws:PrincipalArn":"arn:aws:iam::111111111111:user/alice"}}},
              {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
               "Condition":{"ForAllValues:StringLike":{"dynamodb:LeadingKeys":["USER_alice*"]}}}
            ]}""";
        String policyWithOverlappingKey = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:PutObject","Resource":"*",
               "Condition":{"StringEquals":{"aws:PrincipalArn":"arn:aws:iam::111111111111:user/alice",
                                             "s3:VersionId":"abc"}}}]}""";

        List<String> keys = evaluator.contextKeysReferencedIn(List.of(policyWithTwoKeys, policyWithOverlappingKey));

        // Not sorted and not de-duplicated: AWS's own documented example for
        // GetContextKeysForPrincipalPolicy repeats a key referenced by more than one statement.
        assertEquals(List.of("aws:PrincipalArn", "dynamodb:LeadingKeys", "aws:PrincipalArn", "s3:VersionId"), keys);
    }

    @Test
    void contextKeysReferencedInIncludesPolicyVariablesFromResourcePatterns() {
        // AWS's own primary example for this method: a policy variable inside a Resource ARN
        // is reported as a referenced context key, just like a Condition operator's key.
        String policyWithResourceVariable = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:GetItem",
               "Resource":"arn:aws:dynamodb:us-east-2:123456789012:table/${aws:username}",
               "Condition":{"DateGreaterThan":{"aws:CurrentTime":"2015-08-16T12:00:00Z"}}}]}""";

        List<String> keys = evaluator.contextKeysReferencedIn(List.of(policyWithResourceVariable));

        assertEquals(List.of("aws:CurrentTime", "aws:username"), keys);
    }

    @Test
    void contextKeysReferencedInIncludesPolicyVariablesFromConditionValues() {
        // AWS's own documented example: a policy variable used as a Condition VALUE (not just
        // the operator's key) is itself a referenced context key, since its value must also be
        // supplied for correct simulation.
        String policyWithConditionValueVariable = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"s3:GetObject","Resource":"*",
               "Condition":{"StringNotEquals":{"s3:ExistingObjectTag/Team":"${aws:PrincipalTag/Team}"}}}]}""";

        List<String> keys = evaluator.contextKeysReferencedIn(List.of(policyWithConditionValueVariable));

        assertEquals(List.of("s3:ExistingObjectTag/Team", "aws:PrincipalTag/Team"), keys);
    }

    @Test
    void contextKeysReferencedInStripsADefaultValueAndKeepsOnlyTheKeyName() {
        String policyWithDefaultValue = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject",
               "Resource":"arn:aws:s3:::bucket-${aws:PrincipalTag/team, '{{company-wide}}'}/*"}]}""";

        List<String> keys = evaluator.contextKeysReferencedIn(List.of(policyWithDefaultValue));

        assertEquals(List.of("aws:PrincipalTag/team"), keys);
    }

    @Test
    void contextKeysReferencedInExcludesTheSpecialCharacterEscapeVariables() {
        // ${*}, ${?} and ${$} are literal-character substitutions, not context-key references.
        String policyWithEscapes = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject",
               "Resource":"arn:aws:s3:::bucket/${*}/${?}/${$}/${aws:username}"}]}""";

        List<String> keys = evaluator.contextKeysReferencedIn(List.of(policyWithEscapes));

        assertEquals(List.of("aws:username"), keys);
    }

    @Test
    void contextKeysReferencedInReturnsEmptyForStatementsWithoutConditionsOrEmptyInput() {
        assertEquals(List.of(), evaluator.contextKeysReferencedIn(List.of(ALLOW_S3_ONLY)));
        assertEquals(List.of(), evaluator.contextKeysReferencedIn(List.of()));
        assertEquals(List.of(), evaluator.contextKeysReferencedIn(null));
    }

    @Test
    void contextKeysReferencedInSkipsAMalformedDocumentRatherThanThrowing() {
        String validWithKey = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
               "Condition":{"StringEquals":{"aws:PrincipalArn":"arn:aws:iam::111111111111:user/alice"}}}]}""";

        List<String> keys = evaluator.contextKeysReferencedIn(List.of(MALFORMED, validWithKey));

        assertEquals(List.of("aws:PrincipalArn"), keys);
    }

    @Test
    void anAbsentScpChainLeavesEveryServiceReachable() {
        // The management account's case: the reference says it "is not limited by SCPs", so its
        // report lists every service.
        assertEquals(AwsServiceNamespaces.all().size(),
                evaluator.servicesAllowedByScpLevels(null).size());
    }

    @Test
    void aLevelAllowingEverythingLeavesEveryServiceReachable() {
        assertEquals(AwsServiceNamespaces.all().size(),
                evaluator.servicesAllowedByScpLevels(List.of(List.of(ALLOW_ALL))).size());
    }

    @Test
    void theLevelsAreIntersectedAndTheAttachedPoliciesWithinOneAreNot() {
        // FullAWSAccess at the root, S3 only at the OU: the OU's ceiling wins.
        assertEquals(List.of("s3"),
                evaluator.servicesAllowedByScpLevels(
                        List.of(List.of(ALLOW_ALL), List.of(ALLOW_S3_ONLY))));
        // Two policies attached at one level are a union, so both services survive a root that
        // allows everything.
        assertEquals(List.of("dynamodb", "s3"),
                evaluator.servicesAllowedByScpLevels(List.of(List.of(ALLOW_ALL),
                        List.of(ALLOW_S3_ONLY, allowOnly("dynamodb")))));
    }

    @Test
    void levelsThatCannotOverlapLeaveNothingReachable() {
        assertEquals(List.of(), evaluator.servicesAllowedByScpLevels(
                List.of(List.of(ALLOW_S3_ONLY), List.of(allowOnly("dynamodb")))));
    }

    @Test
    void aDenyDropsAServiceOnlyWhenItClosesTheWholeNamespace() {
        // DENY_S3 denies s3:*, so S3 goes.
        assertFalse(evaluator.servicesAllowedByScpLevels(List.of(List.of(DENY_S3))).contains("s3"));
        // One action is not the service: a principal can still reach S3 through everything else.
        String denyOneAction =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:DeleteBucket\","
                        + "\"Resource\":\"*\"}]}";
        assertTrue(evaluator.servicesAllowedByScpLevels(List.of(List.of(denyOneAction)))
                .contains("s3"));
    }

    @Test
    void aConditionalDenyLeavesEveryServiceReachable() {
        // The region guardrail most organizations carry. It bites only outside one region, so
        // every service is still reachable inside it, and treating it as a total deny would report
        // an organization that reaches nothing at all.
        String denyOutsideOneRegion =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringNotEquals\":"
                        + "{\"aws:RequestedRegion\":\"us-east-1\"}}}]}";

        assertEquals(AwsServiceNamespaces.all().size(),
                evaluator.servicesAllowedByScpLevels(List.of(List.of(denyOutsideOneRegion)))
                        .size());
    }

    @Test
    void aDenyScopedToOneResourceLeavesTheServiceReachable() {
        // Denying s3:* on one bucket does not put S3 out of reach: every other bucket is still
        // there, which is the same reading that keeps a service denied one action on the list.
        String denyOneBucket =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:*\","
                        + "\"Resource\":\"arn:aws:s3:::locked-bucket/*\"}]}";

        assertTrue(evaluator.servicesAllowedByScpLevels(List.of(List.of(denyOneBucket)))
                .contains("s3"));
    }

    @Test
    void aNotActionDenyIsTheAllowListIdiomItIsWrittenAs() {
        // The common SCP shape: allow everything, then deny everything that is not S3.
        String denyAllButS3 =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"NotAction\":\"s3:*\","
                        + "\"Resource\":\"*\"}]}";

        assertEquals(List.of("s3"),
                evaluator.servicesAllowedByScpLevels(List.of(List.of(denyAllButS3))));
    }

    @Test
    void levelsAllowingDisjointSingleActionsLeaveNothingReachable() {
        // Both levels allow an S3 action, so a namespace-at-a-time reading intersects S3 with S3
        // and keeps it, although no one action clears both ceilings.
        assertFalse(evaluator.servicesAllowedByScpLevels(
                        List.of(List.of(allowOnlyAction("s3:GetObject")),
                                List.of(allowOnlyAction("s3:PutObject"))))
                .contains("s3"));
        // The same two levels where the actions do overlap keep it.
        assertTrue(evaluator.servicesAllowedByScpLevels(
                        List.of(List.of(allowOnlyAction("s3:Get*")),
                                List.of(allowOnlyAction("s3:GetObject"))))
                .contains("s3"));
    }

    @Test
    void aDenyOnTheOnlyAllowedActionDropsTheService() {
        // The deny closes nothing like the whole namespace, but it closes everything the level
        // allowed, which leaves no S3 action to reach.
        String allowAndDenyOneAction =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"*\"}]}";

        assertFalse(evaluator.servicesAllowedByScpLevels(List.of(List.of(allowAndDenyOneAction)))
                .contains("s3"));
    }

    @Test
    void aDenyOnAWiderPatternThanTheAllowDropsTheService() {
        String allowOneDenyThePrefix =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:Get*\","
                        + "\"Resource\":\"*\"}]}";

        assertFalse(evaluator.servicesAllowedByScpLevels(List.of(List.of(allowOneDenyThePrefix)))
                .contains("s3"));
        // Narrower the other way round: the deny takes GetObject and the allow keeps the rest of
        // the prefix, so the service stays.
        String allowThePrefixDenyOne =
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Action\":\"s3:Get*\","
                        + "\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"*\"}]}";

        assertTrue(evaluator.servicesAllowedByScpLevels(List.of(List.of(allowThePrefixDenyOne)))
                .contains("s3"));
    }

    @Test
    void aWildcardThatIsNotATrailingOneKeepsTheServiceOnTheList() {
        // The documented limit of the probes: s3:*Object and s3:Get* do overlap, at s3:GetObject,
        // but no stand-in action shows it. The service stays on the list rather than coming off
        // it, which is the side the namespace reading was already on.
        assertTrue(evaluator.servicesAllowedByScpLevels(
                        List.of(List.of(allowOnlyAction("s3:Get*")),
                                List.of(allowOnlyAction("s3:*Object"))))
                .contains("s3"));
    }

    @Test
    void anUnreadableGuardrailLeavesNothingReachable() {
        // The same judgement scpAllows makes: the ceiling cannot tell what the document said, and
        // reporting every service would be the permissive answer.
        assertEquals(List.of(),
                evaluator.servicesAllowedByScpLevels(List.of(List.of(ALLOW_ALL, MALFORMED))));
    }

    @Test
    void aLevelWithNoPolicyConstrainsNothing() {
        // AWS keeps FullAWSAccess attached to every target, so a bare level is not a level that
        // denies: it is one that has nothing to say.
        assertEquals(List.of("s3"), evaluator.servicesAllowedByScpLevels(
                List.of(List.of(), List.of(ALLOW_S3_ONLY))));
    }

    /**
     * What a request supplies has to read as a policy document: an object carrying the element the
     * grammar requires of every policy, {@code Statement}, "the main element for a policy. This
     * element is required." A text that does not parse, JSON that is no object, and an object
     * without that element are alike no policy, which is why one sentence refuses all three.
     */
    @Test
    void aSuppliedDocumentReadsAsAPolicyOnlyWithTheElementTheGrammarRequires() {
        assertTrue(evaluator.readsAsPolicyDocument(ALLOW_ALL));
        assertTrue(evaluator.readsAsPolicyDocument("{\"Statement\":{\"Effect\":\"Allow\","
                + "\"Action\":\"*\",\"Resource\":\"*\"}}"));
        assertTrue(evaluator.readsAsPolicyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[]}"));

        assertFalse(evaluator.readsAsPolicyDocument(MALFORMED));
        assertFalse(evaluator.readsAsPolicyDocument("{not json"));
        assertFalse(evaluator.readsAsPolicyDocument("[]"));
        assertFalse(evaluator.readsAsPolicyDocument("7"));
        assertFalse(evaluator.readsAsPolicyDocument("{}"));
        assertFalse(evaluator.readsAsPolicyDocument("{\"Version\":\"2012-10-17\"}"));
        assertFalse(evaluator.readsAsPolicyDocument(" "));
        assertFalse(evaluator.readsAsPolicyDocument(null));
    }

    /**
     * The reading above answers an input and nothing else. A document already stored stays as it
     * was read: it contributes no statements and the decision is made on the rest, because a
     * policy the account accepted once must not make every later call fail.
     */
    @Test
    void aStoredDocumentThatIsNoPolicyStillLeavesTheDecisionToTheRest() {
        assertEquals(Decision.ALLOW,
                evaluator.evaluate(List.of(MALFORMED, ALLOW_S3_ONLY), "s3:GetObject", "*"));
        assertEquals(SimulationDecision.IMPLICIT_DENY, evaluator.simulatePrincipalPolicy(
                CallerContext.of(List.of(MALFORMED)), "s3:GetObject", "*", Map.of()));
        assertEquals(SimulationDecision.ALLOWED, evaluator.simulatePrincipalPolicy(
                CallerContext.of(List.of(MALFORMED, ALLOW_S3_ONLY)), "s3:GetObject", "*", Map.of()));
    }

    private static String allowOnlyAction(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"" + action + "\",\"Resource\":\"*\"}]}";
    }

    private static String allowOnly(String namespace) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"" + namespace + ":*\",\"Resource\":\"*\"}]}";
    }

    // Catches: a statement reaching a namespace through a glob, a bare *, or a NotAction that leaves part of it taken
    // to reach none of it, a Deny's actions read differently from an Allow's, or an action's case read as IAM does
    // not read it.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"Effect\": \"Allow\", \"Action\": [\"kafka:Describe*\", \"kafka-cluster:Connect\"]} | true",
            "{\"Effect\": \"Allow\", \"Action\": \"kafka-*:Describe*\"} | true",
            "{\"Effect\": \"Allow\", \"Action\": \"*\"} | true",
            "{\"Effect\": \"Allow\", \"Action\": \"Kafka-Cluster:Connect\"} | true",
            "{\"Effect\": \"Deny\", \"Action\": \"kafka-cluster:Connect\"} | true",
            "{\"Effect\": \"Allow\", \"Action\": \"kafka:*\"} | false",
            "{\"Effect\": \"Allow\", \"NotAction\": \"kafka:*\"} | true",
            "{\"Effect\": \"Allow\", \"NotAction\": [\"kafka-cluster:Connect\", 7]} | true",
            "{\"Effect\": \"Allow\", \"NotAction\": \"kafka-cluster:*\"} | false",
            "{\"Effect\": \"Allow\"} | false"})
    void aStatementReachesANamespaceByItsActionsOrWhatItsNotActionsLeave(String statement, boolean reaches) {
        assertEquals(reaches, IamPolicyEvaluator.statementReachesNamespace(
                JacksonConfig.jsonMapper().readTree(statement), "kafka-cluster"));
    }
}
