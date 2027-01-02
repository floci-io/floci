package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code sts:RoleSessionName} key of an {@code AssumeRoleWithSAML} trust policy, which holds
 * the value of the assertion's {@code https://aws.amazon.com/SAML/Attributes/RoleSessionName}
 * attribute, and is absent when the assertion carries none.
 */
class SAMLTrustPolicyEvaluatorTest {

    /** The action the request is, as STS's dispatch checks it as. */
    private static final String ASSUME = IamAuthorizedActions.actionFor("sts", "AssumeRoleWithSAML");
    private static final String PROVIDER = "arn:aws:iam::000000000000:saml-provider/corp-idp";
    private static final Map<String, List<String>> CLAIMS = Map.of(
            "aud", List.of("https://signin.aws.amazon.com/saml"),
            "iss", List.of("https://idp.example.test/saml"),
            "sub", List.of("saml-subject"));

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final SAMLTrustPolicyEvaluator evaluator =
            new SAMLTrustPolicyEvaluator(MAPPER, new IamPolicyEvaluator(MAPPER));

    private static String policy(String condition) {
        return """
                {"Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                "Action":"sts:AssumeRoleWithSAML"%s}]}""".formatted(PROVIDER,
                condition == null ? "" : ",\"Condition\":" + condition);
    }

    private boolean allows(String policy, String roleSessionName) {
        return evaluator.allows(ASSUME, policy, PROVIDER, CLAIMS, roleSessionName, Map.of());
    }

    /**
     * The tags of the role being assumed, which a trust policy reads under the keys its type carries: a tag key matched
     * whatever its case, its value exactly, and a role without the tag not matching.
     */
    @Test
    void readsTheTagsOfTheRoleBeingAssumed() {
        Map<String, List<String>> roleTags = Map.of("aws:ResourceTag/team", List.of("data"),
                "iam:ResourceTag/team", List.of("data"));
        assertTrue(evaluator.allows(ASSUME, policy("{\"StringEquals\":{\"aws:ResourceTag/Team\":\"data\"}}"),
                PROVIDER, CLAIMS, "alice", roleTags));
        assertTrue(evaluator.allows(ASSUME, policy("{\"StringEquals\":{\"iam:ResourceTag/team\":\"data\"}}"),
                PROVIDER, CLAIMS, "alice", roleTags));
        assertFalse(evaluator.allows(ASSUME, policy("{\"StringEquals\":{\"aws:ResourceTag/team\":\"Data\"}}"),
                PROVIDER, CLAIMS, "alice", roleTags));
        assertFalse(evaluator.allows(ASSUME, policy("{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}"),
                PROVIDER, CLAIMS, "alice", Map.of()));
    }

    /**
     * The trust policy is read by the condition engine every other policy is, so the set operators, {@code IfExists}
     * and {@code Null} read as they do anywhere: {@code ForAllValues} on {@code aws:TagKeys} holds while every tag the
     * assertion passes is one it names, and a negated operator matches a key the request does not carry.
     */
    @Test
    void readsEveryOperatorTheConditionEngineDoes() {
        Map<String, List<String>> oneTag = Map.of("aws:RequestTag/access-team", List.of("eng"),
                "aws:TagKeys", List.of("access-team"));
        Map<String, List<String>> twoTags = Map.of("aws:RequestTag/access-team", List.of("eng"),
                "aws:RequestTag/cost-center", List.of("1"), "aws:TagKeys", List.of("access-team", "cost-center"));
        String onlyTeam = policy("{\"ForAllValues:StringEquals\":{\"aws:TagKeys\":[\"access-team\"]}}");
        assertTrue(evaluator.allows(ASSUME, onlyTeam, PROVIDER, CLAIMS, null, oneTag));
        assertFalse(evaluator.allows(ASSUME, onlyTeam, PROVIDER, CLAIMS, null, twoTags));
        assertTrue(allows(policy("{\"StringNotEquals\":{\"aws:RequestTag/access-team\":\"ops\"}}"), null));
        assertTrue(allows(policy("{\"Null\":{\"aws:RequestTag/access-team\":\"true\"}}"), null));
        assertFalse(evaluator.allows(ASSUME, policy("{\"Null\":{\"aws:RequestTag/access-team\":\"true\"}}"), PROVIDER,
                CLAIMS, null, oneTag));
        assertTrue(allows(policy("{\"StringEqualsIfExists\":{\"sts:RoleSessionName\":\"alice\"}}"), null));
    }

    /**
     * An assertion's claims are read under the {@code saml:} keys the Service Authorization Reference gives them,
     * whatever case the policy spells them in, and under no other prefix.
     */
    @Test
    void readsTheAssertionsClaimsUnderTheirSamlKeys() {
        assertTrue(allows(policy("{\"StringEquals\":{\"SAML:aud\":\"https://signin.aws.amazon.com/saml\"}}"),
                null));
        assertTrue(allows(policy("{\"StringEquals\":{\"saml:sub\":\"saml-subject\"}}"), null));
        assertFalse(allows(policy("{\"StringEquals\":{\"other:sub\":\"saml-subject\"}}"), null));
    }

    @Test
    void allowsTheRoleSessionNameThePolicyRequires() {
        assertTrue(allows(policy("{\"StringEquals\":{\"sts:RoleSessionName\":\"alice\"}}"), "alice"));
        assertTrue(allows(policy("{\"StringLike\":{\"sts:RoleSessionName\":\"al*\"}}"), "alice"));
    }

    @Test
    void deniesAnotherRoleSessionName() {
        assertFalse(allows(policy("{\"StringEquals\":{\"sts:RoleSessionName\":\"alice\"}}"), "mallory"));
        assertFalse(allows(policy("{\"StringNotEquals\":{\"sts:RoleSessionName\":\"alice\"}}"), "alice"));
    }

    @Test
    void deniesWhenTheAssertionCarriesNoRoleSessionName() {
        assertFalse(allows(policy("{\"StringEquals\":{\"sts:RoleSessionName\":\"alice\"}}"), null));
    }

    @Test
    void roleSessionNameKeyIsCaseInsensitiveButItsValueIsNot() {
        assertTrue(allows(policy("{\"StringEquals\":{\"STS:rolesessionname\":\"alice\"}}"), "alice"));
        assertFalse(allows(policy("{\"StringEquals\":{\"sts:RoleSessionName\":\"Alice\"}}"), "alice"));
    }

    @Test
    void roleSessionNameAndSubjectConditionsMustBothHold() {
        String policy = policy("{\"StringEquals\":{\"saml:sub\":\"saml-subject\",\"sts:RoleSessionName\":\"alice\"}}");
        assertTrue(allows(policy, "alice"));
        assertFalse(allows(policy, "mallory"));
    }

    @Test
    void aPolicyWithoutConditionIgnoresTheRoleSessionName() {
        assertTrue(allows(policy(null), "alice"));
        assertTrue(allows(policy(null), null));
    }
}
