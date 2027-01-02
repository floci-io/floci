package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebIdentityTrustPolicyEvaluatorTest {

    /** The action the request is, as STS's dispatch checks it as. */
    private static final String ASSUME = IamAuthorizedActions.actionFor("sts", "AssumeRoleWithWebIdentity");
    private static final String PREFIX =
            "oidc.eks.us-east-1.amazonaws.com/id/ABCDEF0123456789ABCDEF0123456789";
    private static final String PROVIDER_ARN = "arn:aws:iam::000000000000:oidc-provider/" + PREFIX;
    private static final String NAMESPACE = "my-namespace";
    private static final String SERVICE_ACCOUNT = "my-service-account";
    private static final String SUBJECT = "system:serviceaccount:" + NAMESPACE + ":" + SERVICE_ACCOUNT;
    private static final String SESSION_NAME = "build-42";

    private final WebIdentityTrustPolicyEvaluator evaluator =
            new WebIdentityTrustPolicyEvaluator(JacksonConfig.jsonMapper(), new IamPolicyEvaluator(JacksonConfig.jsonMapper()));

    /** The canonical IRSA trust policy shape. */
    private String irsaTrustPolicy(String subject) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": [{
                    "Effect": "Allow",
                    "Principal": { "Federated": "%s" },
                    "Action": "sts:AssumeRoleWithWebIdentity",
                    "Condition": {
                      "StringEquals": {
                        "%s:sub": "%s",
                        "%s:aud": "sts.amazonaws.com"
                      }
                    }
                  }]
                }""".formatted(PROVIDER_ARN, PREFIX, subject, PREFIX);
    }

    private Map<String, List<String>> claims(String subject) {
        return Map.of("sub", List.of(subject), "aud", List.of("sts.amazonaws.com"));
    }

    private boolean allows(String policy, Map<String, List<String>> claims) {
        return evaluator.allows(ASSUME, policy, PROVIDER_ARN, PREFIX, claims, SESSION_NAME, Map.of());
    }

    /**
     * The trust policy is read by the condition engine every other policy is: an EKS IRSA policy matching its subject
     * with {@code StringLike} and its audience with {@code ForAnyValue:StringEquals}, a {@code ForAllValues} on
     * {@code aws:TagKeys}, and a negated operator on a claim the token does not carry, which matches.
     */
    @Test
    void readsEveryOperatorTheConditionEngineDoes() {
        String forAnyAudience = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                  "Action":"sts:AssumeRoleWithWebIdentity","Condition":{
                    "StringLike":{"%s:sub":"system:serviceaccount:%s:*"},
                    "ForAnyValue:StringEquals":{"%s:aud":["sts.amazonaws.com","other"]}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX, NAMESPACE, PREFIX);
        assertTrue(allows(forAnyAudience, claims(SUBJECT)));
        assertFalse(allows(forAnyAudience, claims("system:serviceaccount:other:app")));

        String onlyProject = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                  "Action":"sts:AssumeRoleWithWebIdentity","Condition":{
                    "ForAllValues:StringEquals":{"aws:TagKeys":["Project"]},
                    "StringNotEquals":{"%s:amr":"unauthenticated"}}}]}""".formatted(PROVIDER_ARN, PREFIX);
        assertTrue(evaluator.allows(ASSUME, onlyProject, PROVIDER_ARN, PREFIX, claims(SUBJECT), SESSION_NAME,
                Map.of("aws:TagKeys", List.of("Project"))));
        assertFalse(evaluator.allows(ASSUME, onlyProject, PROVIDER_ARN, PREFIX, claims(SUBJECT), SESSION_NAME,
                Map.of("aws:TagKeys", List.of("Project", "Team"))));
    }

    /**
     * A negated operator over an empty list of values holds, as it does in every other policy: "if a single negated
     * matching condition operator includes multiple values for a context key, those values are evaluated using a
     * logical NOR", the NOR of no values being true, and Access Analyzer's empty-array check says "when the condition
     * value is empty, the condition returns true". A positive operator over one matches nothing.
     */
    @Test
    void aNegatedOperatorOverNoValuesHolds() {
        String negated = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                  "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringNotEquals":{"%s:aud":[]}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX);
        assertTrue(allows(negated, claims(SUBJECT)));
        assertFalse(allows(negated.replace("StringNotEquals", "StringEquals"), claims(SUBJECT)));
    }

    /**
     * The tags of the role being assumed, which a trust policy reads under the keys its type carries beside the
     * token's claims: a tag key matched whatever its case, its value exactly, and a role without the tag not matching.
     */
    @Test
    void readsTheTagsOfTheRoleBeingAssumed() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Federated":"%s"},"Action":"sts:AssumeRoleWithWebIdentity",
                 "Condition":{"StringEquals":{"%s:sub":"%s","aws:ResourceTag/Team":"data"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX, SUBJECT);
        Map<String, List<String>> roleTags = Map.of("aws:ResourceTag/team", List.of("data"));
        assertTrue(evaluator.allows(ASSUME, policy, PROVIDER_ARN, PREFIX, claims(SUBJECT), SESSION_NAME, roleTags));
        assertFalse(evaluator.allows(ASSUME, policy, PROVIDER_ARN, PREFIX, claims(SUBJECT), SESSION_NAME,
                Map.of("aws:ResourceTag/team", List.of("Data"))));
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void allowsMatchingSubjectAndAudience() {
        assertTrue(allows(irsaTrustPolicy(SUBJECT), claims(SUBJECT)));
    }

    @Test
    void deniesDifferentServiceAccount() {
        assertFalse(allows(irsaTrustPolicy(SUBJECT),
                claims("system:serviceaccount:my-namespace:other-service-account")));
    }

    @Test
    void deniesDifferentNamespace() {
        assertFalse(allows(irsaTrustPolicy(SUBJECT),
                claims("system:serviceaccount:other-ns:" + SERVICE_ACCOUNT)));
    }

    @Test
    void subjectComparisonIsCaseSensitive() {
        // globMatches lowercases both operands; OIDC subjects must not case-fold or a policy for
        // "my-service-account" would admit the distinct service account "My-Service-Account".
        assertFalse(allows(irsaTrustPolicy("system:serviceaccount:my-namespace:My-Service-Account"),
                claims(SUBJECT)));
        assertFalse(allows(irsaTrustPolicy(SUBJECT),
                claims("system:serviceaccount:my-namespace:My-Service-Account")));
    }

    @Test
    void deniesWrongAudience() {
        Map<String, List<String>> claims = Map.of(
                "sub", List.of(SUBJECT), "aud", List.of("some.other.audience"));
        assertFalse(allows(irsaTrustPolicy(SUBJECT), claims));
    }

    @Test
    void deniesUnrelatedOidcProvider() {
        String policy = irsaTrustPolicy(SUBJECT);
        assertFalse(evaluator.allows(ASSUME, policy,
                "arn:aws:iam::000000000000:oidc-provider/oidc.eks.us-east-1.amazonaws.com/id/OTHER",
                PREFIX, claims(SUBJECT), SESSION_NAME, Map.of()));
    }

    @Test
    void deniesConditionKeyedToAnotherProvider() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{
                "oidc.eks.us-east-1.amazonaws.com/id/SOMEONEELSE:sub":"%s"}}}]}"""
                .formatted(PROVIDER_ARN, SUBJECT);
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void deniesAwsPrincipalOnlyPolicy() {
        String policy = """
                {"Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"arn:aws:iam::000000000000:root"},
                "Action":"sts:AssumeRoleWithWebIdentity"}]}""";
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void deniesWrongAction() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRole","Condition":{"StringEquals":{"%s:sub":"%s"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX, SUBJECT);
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void allowsWildcardAction() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:*","Condition":{"StringEquals":{"%s:sub":"%s"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX, SUBJECT);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    @Test
    void explicitDenyOverridesAllow() {
        String policy = """
                {"Statement":[
                  {"Effect":"Allow","Principal":{"Federated":"%s"},
                   "Action":"sts:AssumeRoleWithWebIdentity",
                   "Condition":{"StringEquals":{"%s:sub":"%s"}}},
                  {"Effect":"Deny","Principal":{"Federated":"%s"},
                   "Action":"sts:AssumeRoleWithWebIdentity"}
                ]}""".formatted(PROVIDER_ARN, PREFIX, SUBJECT, PROVIDER_ARN);
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void allowsSubjectListContainingClaim() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{
                "%s:sub":["system:serviceaccount:my-namespace:other","%s"]}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX, SUBJECT);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    @Test
    void allowsStringLikeWildcardSubject() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringLike":{
                "%s:sub":"system:serviceaccount:my-namespace:*"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    @Test
    void stringLikeComparisonIsCaseSensitive() {
        // StringLike must not fold case either, or a pattern scoped to one namespace would admit a
        // differently-cased one. The literal part of the pattern is what matters here.
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringLike":{
                "%s:sub":"system:serviceaccount:My-Namespace:*"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX);
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void stringNotLikeComparisonIsCaseSensitive() {
        // The claim differs from the pattern only by case, so it does NOT match, so StringNotLike
        // is satisfied and the statement allows.
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringNotLike":{
                "%s:sub":"system:serviceaccount:MY-NAMESPACE:*"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    @Test
    void caseSensitiveGlobHandlesWildcardsAndQuestionMarks() {
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("abc", "abc"));
        assertFalse(IamPolicyEvaluator.caseSensitiveGlobMatches("abc", "ABC"));
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("a*", "abcdef"));
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("*f", "abcdef"));
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("a*e?", "abcdef"));
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("**abc**", "xxabcyy"));
        assertTrue(IamPolicyEvaluator.caseSensitiveGlobMatches("*", ""));
        assertFalse(IamPolicyEvaluator.caseSensitiveGlobMatches("a?c", "ac"));
        assertFalse(IamPolicyEvaluator.caseSensitiveGlobMatches("abc", "abcd"));
        assertFalse(IamPolicyEvaluator.caseSensitiveGlobMatches(null, "abc"));
        assertFalse(IamPolicyEvaluator.caseSensitiveGlobMatches("abc", null));
    }

    @Test
    void allowsFederatedPrincipalWithoutConditions() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity"}]}""".formatted(PROVIDER_ARN);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    @Test
    void deniesUnsupportedConditionOperator() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"DateGreaterThan":{
                "aws:CurrentTime":"2020-01-01T00:00:00Z"}}}]}""".formatted(PROVIDER_ARN);
        assertFalse(allows(policy, claims(SUBJECT)));
    }

    @Test
    void deniesNullBlankOrMalformedPolicy() {
        assertFalse(allows(null, claims(SUBJECT)));
        assertFalse(allows("", claims(SUBJECT)));
        assertFalse(allows("{not json", claims(SUBJECT)));
    }

    @Test
    void handlesSingleStatementObject() {
        String policy = """
                {"Statement":{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{
                "%s:sub":"%s"}}}}""".formatted(PROVIDER_ARN, PREFIX, SUBJECT);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    @Test
    void conditionKeyPrefixIsCaseInsensitive() {
        // Condition *keys* are case-insensitive in AWS even though values are not.
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"STS:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{
                "%s:SUB":"%s"}}}]}""".formatted(PROVIDER_ARN, PREFIX.toUpperCase(), SUBJECT);
        assertTrue(allows(policy, claims(SUBJECT)));
    }

    /** A trust policy that pins the session name the caller passes in {@code RoleSessionName}. */
    private String sessionNamePolicy(String operator, String sessionName) {
        return """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"%s":{
                "sts:RoleSessionName":"%s"}}}]}""".formatted(PROVIDER_ARN, operator, sessionName);
    }

    @Test
    void allowsTheRoleSessionNameThePolicyRequires() {
        assertTrue(allows(sessionNamePolicy("StringEquals", SESSION_NAME), claims(SUBJECT)));
        assertTrue(allows(sessionNamePolicy("StringLike", "build-*"), claims(SUBJECT)));
    }

    @Test
    void deniesAnotherRoleSessionName() {
        assertFalse(allows(sessionNamePolicy("StringEquals", "deploy-1"), claims(SUBJECT)));
        assertFalse(allows(sessionNamePolicy("StringNotEquals", SESSION_NAME), claims(SUBJECT)));
    }

    @Test
    void roleSessionNameKeyIsCaseInsensitiveButItsValueIsNot() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{
                "STS:rolesessionname":"%s"}}}]}""".formatted(PROVIDER_ARN, SESSION_NAME);
        assertTrue(allows(policy, claims(SUBJECT)));
        assertFalse(allows(sessionNamePolicy("StringEquals", SESSION_NAME.toUpperCase()), claims(SUBJECT)));
    }

    @Test
    void roleSessionNameAndSubjectConditionsMustBothHold() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithWebIdentity","Condition":{"StringEquals":{
                "%s:sub":"%s","sts:RoleSessionName":"%s"}}}]}"""
                .formatted(PROVIDER_ARN, PREFIX, SUBJECT, SESSION_NAME);
        assertTrue(allows(policy, claims(SUBJECT)));
        assertFalse(evaluator.allows(ASSUME, policy, PROVIDER_ARN, PREFIX, claims(SUBJECT), "other-session", Map.of()));
        assertFalse(allows(policy, claims("system:serviceaccount:my-namespace:other")));
    }

    @Test
    void aStatementCountsOnlyWithAConditionOnARequiredKey() {
        List<String> required = List.of(PREFIX + ":AUD");
        assertTrue(allowsRequiring(irsaTrustPolicy(SUBJECT), required));
        assertFalse(allowsRequiring(irsaTrustPolicy(SUBJECT), List.of(PREFIX + ":email")));
        // The key has to be in the statement that allows the request, not in another.
        assertFalse(allowsRequiring("""
                {"Statement":[
                {"Effect":"Allow","Principal":{"Federated":"%1$s"},"Action":"sts:AssumeRoleWithWebIdentity"},
                {"Effect":"Allow","Principal":{"Federated":"%1$s"},"Action":"sts:AssumeRoleWithWebIdentity",
                "Condition":{"StringEquals":{"%2$s:aud":"other"}}}]}""".formatted(PROVIDER_ARN, PREFIX), required));
    }

    private boolean allowsRequiring(String policy, List<String> requiredKeys) {
        return evaluator.allows(ASSUME, policy, PROVIDER_ARN, PREFIX, claims(SUBJECT), SESSION_NAME, Map.of(),
                requiredKeys);
    }
}
