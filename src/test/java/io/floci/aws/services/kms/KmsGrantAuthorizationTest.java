package io.floci.aws.services.kms;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.kms.model.KmsGrant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KmsGrantAuthorizationTest {

    private static final String GRANTEE = "arn:aws:iam::111122223333:role/App";
    private static final String RETIRING = "arn:aws:iam::111122223333:role/Ops";

    @Test
    void aGrantAllowsTheOperationsItNamesOnly() {
        KmsGrant grant = grant(List.of("Encrypt"), null);

        assertTrue(KmsGrantAuthorization.allows(grant, "kms:Encrypt", Map.of(), null));
        assertFalse(KmsGrantAuthorization.allows(grant, "kms:Decrypt", Map.of(), null));
    }

    @Test
    void anEncryptionContextConstraintIsMetExactlyForEqualsAndAsASubsetForSubset() {
        // "The pairs can appear in any order, but the keys and values in each pair cannot vary."
        KmsGrant equals = grant(List.of("Decrypt"), Map.of("EncryptionContextEquals", Map.of("Dept", "IT")));
        KmsGrant subset = grant(List.of("Decrypt"), Map.of("EncryptionContextSubset", Map.of("Dept", "IT")));
        Map<String, List<String>> exact = context(Map.of("Dept", "IT"));
        Map<String, List<String>> more = context(Map.of("Purpose", "Test", "Dept", "IT"));

        assertTrue(KmsGrantAuthorization.allows(equals, "kms:Decrypt", exact, null));
        assertFalse(KmsGrantAuthorization.allows(equals, "kms:Decrypt", more, null));
        assertTrue(KmsGrantAuthorization.allows(subset, "kms:Decrypt", more, null));
        for (Map<String, List<String>> unmet : List.of(Map.<String, List<String>>of(), context(Map.of("Dept", "it")),
                context(Map.of("dept", "IT")))) {
            assertFalse(KmsGrantAuthorization.allows(equals, "kms:Decrypt", unmet, null), unmet.toString());
            assertFalse(KmsGrantAuthorization.allows(subset, "kms:Decrypt", unmet, null), unmet.toString());
        }
    }

    @Test
    void aPairTheConditionKeysGiveNoValueStaysInTheRequestsEncryptionContext() {
        // A blank name is among the pairs' keys and fills no kms:EncryptionContext: key.
        KmsGrant equals = grant(List.of("Decrypt"), Map.of("EncryptionContextEquals", Map.of("Dept", "IT")));
        KmsGrant subset = grant(List.of("Decrypt"), Map.of("EncryptionContextSubset", Map.of("Dept", "IT")));
        Map<String, List<String>> blank = new LinkedHashMap<>(context(Map.of("Dept", "IT")));
        blank.put("kms:EncryptionContextKeys", List.of("Dept", ""));

        assertFalse(KmsGrantAuthorization.allows(equals, "kms:Decrypt", blank, null));
        assertTrue(KmsGrantAuthorization.allows(subset, "kms:Decrypt", blank, null));
    }

    @Test
    void anEncryptionContextConstraintIsIgnoredForARequestCarryingNoEncryptionContext() {
        // "The encryption context constraint is ignored for DescribeKey and RetireGrant operations."
        KmsGrant grant = grant(List.of("DescribeKey"), Map.of("EncryptionContextEquals", Map.of("Dept", "IT")));

        assertTrue(KmsGrantAuthorization.allows(grant, "kms:DescribeKey", Map.of(), null));
    }

    @Test
    void aGrantedCreateGrantDelegatesTheGrantsOperationsUnderConstraintsAsStrictOnly() {
        KmsGrant open = grant(List.of("CreateGrant", "Decrypt"), null);
        assertTrue(KmsGrantAuthorization.allows(open, "kms:CreateGrant", Map.of(), child("[\"Decrypt\"]", null)));
        assertFalse(KmsGrantAuthorization.allows(open, "kms:CreateGrant", Map.of(), child("[\"Encrypt\"]", null)));
        assertFalse(KmsGrantAuthorization.allows(open, "kms:CreateGrant", Map.of(), null));

        // "the child grant can add pairs to an EncryptionContextSubset constraint in the parent grant, but it cannot
        // remove them. The child grant can change an EncryptionContextSubset constraint to an EncryptionContextEquals
        // constraint, but not the reverse."
        KmsGrant subset = grant(List.of("CreateGrant", "Decrypt"),
                Map.of("EncryptionContextSubset", Map.of("a", "1")));
        assertTrue(KmsGrantAuthorization.allows(subset, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"EncryptionContextSubset\":{\"a\":\"1\",\"b\":\"2\"}}")));
        assertTrue(KmsGrantAuthorization.allows(subset, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"EncryptionContextEquals\":{\"a\":\"1\"}}")));
        assertFalse(KmsGrantAuthorization.allows(subset, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"EncryptionContextSubset\":{\"b\":\"2\"}}")));
        assertFalse(KmsGrantAuthorization.allows(subset, "kms:CreateGrant", Map.of(), child("[\"Decrypt\"]", null)));

        KmsGrant equals = grant(List.of("CreateGrant", "Decrypt"),
                Map.of("EncryptionContextEquals", Map.of("a", "1")));
        assertTrue(KmsGrantAuthorization.allows(equals, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"EncryptionContextEquals\":{\"a\":\"1\"}}")));
        assertFalse(KmsGrantAuthorization.allows(equals, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"EncryptionContextSubset\":{\"a\":\"1\"}}")));

        String table = "arn:aws:dynamodb:us-east-1:111122223333:table/Services";
        KmsGrant sourced = grant(List.of("CreateGrant", "Decrypt"), Map.of("SourceArn", table));
        assertTrue(KmsGrantAuthorization.allows(sourced, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"SourceArn\":\"" + table + "\"}")));
        assertFalse(KmsGrantAuthorization.allows(sourced, "kms:CreateGrant", Map.of(), child("[\"Decrypt\"]", null)));
        assertFalse(KmsGrantAuthorization.allows(sourced, "kms:CreateGrant", Map.of(),
                child("[\"Decrypt\"]", "{\"SourceArn\":\"" + table + "-other\"}")));
    }

    @Test
    void aSourceArnConstraintIsEvaluatedOnlyOnARequestAServiceMakes() {
        String table = "arn:aws:dynamodb:us-east-1:111122223333:table/Services";
        KmsGrant grant = grant(List.of("Encrypt"), Map.of("SourceArn", table));
        Map<String, List<String>> forwarded = new HashMap<>();
        IamConditionContextResolver.putForwardedCallValues(forwarded);

        assertTrue(KmsGrantAuthorization.allows(grant, "kms:Encrypt", Map.of(), null));
        assertFalse(KmsGrantAuthorization.allows(grant, "kms:Encrypt", forwarded, null));
        forwarded.put("aws:SourceArn", List.of(table));
        assertTrue(KmsGrantAuthorization.allows(grant, "kms:Encrypt", forwarded, null));
    }

    @Test
    void aGrantIsRetiredByItsRetiringPrincipalAndByItsGranteeWhenItIncludesRetireGrant() {
        KmsGrant grant = grant(List.of("Decrypt"), null);
        grant.setRetiringPrincipal(RETIRING);
        assertEquals(List.of(RETIRING), KmsGrantAuthorization.retirers(grant, "kms:RetireGrant"));

        grant.setOperations(List.of("Decrypt", "RetireGrant"));
        assertEquals(List.of(RETIRING, GRANTEE), KmsGrantAuthorization.retirers(grant, "kms:RetireGrant"));
    }

    private static KmsGrant grant(List<String> operations, Map<String, Object> constraints) {
        KmsGrant grant = new KmsGrant();
        grant.setGranteePrincipal(GRANTEE);
        grant.setOperations(operations);
        grant.setConstraints(constraints);
        return grant;
    }

    /** The condition keys a request with the encryption context {@code pairs} carries. */
    private static Map<String, List<String>> context(Map<String, String> pairs) {
        Map<String, List<String>> context = new LinkedHashMap<>();
        context.put("kms:EncryptionContextKeys", List.copyOf(pairs.keySet()));
        pairs.forEach((key, value) -> context.put("kms:EncryptionContext:" + key, List.of(value)));
        return context;
    }

    private static JsonNode child(String operations, String constraints) {
        return JacksonConfig.jsonMapper().readTree("{\"Operations\":" + operations
                + (constraints == null ? "" : ",\"Constraints\":" + constraints) + "}");
    }
}
