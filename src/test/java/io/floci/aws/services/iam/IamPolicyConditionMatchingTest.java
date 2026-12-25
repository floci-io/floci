package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulatedResourcePolicy;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationReport;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamPolicyConditionMatchingTest {

    private static final String STAGE_KEY = "kms:EncryptionContext:Stage";

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @ParameterizedTest
    @CsvSource({"StringEquals,true,true,false", "ForAllValues:StringLikeIfExists,true,true,false",
            "BinaryEquals,true,true,false", "ForAnyValue:BinaryEqualsIfExists,true,true,false",
            "Null,true,true,false", "NullIfExists,true,false,true",
            "ForAllValues:NullIfExists,true,false,true", "ForAllValues:Null,true,false,false",
            "forallvalues:StringEquals,false,false,false", "ForAllValues:ForAnyValue:StringEquals,false,false,false",
            "StringEqualsIfExistsIfExists,false,false,false", "Unknown,false,false,false"})
    void knownOperatorNamesAndEvaluatedOperatorsUseTheSameModifierParser(String operator, boolean known,
                                                                        boolean evaluated, boolean nullIfExists) {
        assertEquals(known, IamPolicyEvaluator.isKnownConditionOperator(operator));
        assertEquals(evaluated, IamPolicyEvaluator.isSupportedConditionOperator(operator));
        assertEquals(nullIfExists, IamPolicyEvaluator.isNullConditionOperatorWithIfExists(operator));
    }

    /**
     * The binary operator compares the bytes each side encodes: the same base64 matches, around spaces included, and a
     * side that is no standard base64 encoding (unpadded, non-zero trailing bits, a policy variable, which this
     * operator does not resolve) or encodes other bytes does not.
     */
    @ParameterizedTest
    @CsvSource({
            "QmluYXJ5VmFsdWVJbkJhc2U2NA==, QmluYXJ5VmFsdWVJbkJhc2U2NA==, ALLOW",
            "QmluYXJ5VmFsdWVJbkJhc2U2NA==, ASIAIOSFODNN7EXAMPLE, DENY",
            "'YQ==', ' YQ== ', ALLOW",
            "'YQ==', YQ, DENY",
            "YQ, YQ, DENY",
            "'YQ==', 'YR==', DENY",
            "'YWI=', 'YQ==', DENY",
            "'${aws:username}', '${aws:username}', DENY"
    })
    void theBinaryOperatorComparesTheBytesEachSideEncodes(String stated, String reached, Decision expected) {
        assertEquals(expected, decision("BinaryEquals", List.of(stated), List.of(reached)));
    }

    /** A Deny guarded by the binary operator applies to the bytes it names, and to no others. */
    @ParameterizedTest
    @CsvSource({"'YQ==', DENY", "'Yg==', ALLOW"})
    void aDenyGuardedByTheBinaryOperatorAppliesToTheBytesItNames(String reached, Decision expected) {
        Map<String, Object> allowAll = Map.of("Effect", "Allow", "Action", "kms:Encrypt", "Resource", "*");
        assertEquals(expected, decision(List.of(allowAll, statement("Deny", "BinaryEquals", "YQ==")),
                Map.of(STAGE_KEY, List.of(reached))));
    }

    @ParameterizedTest
    @CsvSource({
            "StringLike, home/Alice/*, home/Alice/notes, ALLOW",
            "StringLike, home/Alice/*, home/alice/notes, DENY",
            "StringNotLike, home/Alice/*, home/Alice/notes, DENY",
            "StringNotLike, home/Alice/*, home/alice/notes, ALLOW",
            "StringLike, home/Alice/?.txt, home/Alice/a.txt, ALLOW",
            "StringLike, home/Alice/?.txt, home/Alice/ab.txt, DENY",
            "StringLike, home/Alice/*, home/Alice/a:b/notes, ALLOW",
            "StringEqualsIgnoreCase, Alice, alice, ALLOW",
            "StringNotEqualsIgnoreCase, Alice, alice, DENY",
            "ArnEquals, arn:aws:sns:us-east-1:111122223333:Alerts, arn:aws:sns:us-east-1:111122223333:Alerts, ALLOW",
            "ArnEquals, arn:aws:sns:us-east-1:111122223333:Alerts, arn:aws:sns:us-east-1:111122223333:alerts, DENY",
            "ArnLike, arn:aws:sns:us-east-1:111122223333:Alerts, arn:aws:sns:us-east-1:111122223333:alerts, DENY",
            "ArnNotEquals, arn:aws:sns:us-east-1:111122223333:Alerts, arn:aws:sns:us-east-1:111122223333:alerts, ALLOW",
            "ArnNotLike, arn:aws:sns:us-east-1:111122223333:Alerts, arn:aws:sns:us-east-1:111122223333:alerts, ALLOW",
            "ArnNotLike, arn:aws:sns:us-east-1:111122223333:Alerts, arn:aws:sns:us-east-1:111122223333:Alerts, DENY",
            "ArnEquals, arn:aws:sns:*:111122223333:Alert?, arn:aws:sns:us-east-1:111122223333:Alerts, ALLOW",
            "ArnLike, arn:aws:lambda:us-east-1:*:worker, arn:aws:lambda:us-east-1:111122223333:function:worker, DENY",
            "ArnNotLike, arn:aws:lambda:us-east-1:*:worker, arn:aws:lambda:us-east-1:111122223333:function:worker, ALLOW",
            "ArnLike, arn:aws:lambda:us-east-1:*:function:worker:*, arn:aws:lambda:us-east-1:111122223333:function:worker:live, ALLOW",
            "ArnLike, arn:aws-*:sns:*:*:Alert?, arn:aws-us-gov:sns:us-gov-west-1:111122223333:Alerts, ALLOW",
            "ArnLike, arn:aws:sns:*:*:Alert?, arn:aws:sns:us-east-1:111122223333:Alert, DENY"
    })
    void conditionMatchingPreservesCaseAndArnComponents(String operator, String pattern,
                                                       String value, Decision expected) {
        assertEquals(expected, decision(operator, List.of(pattern), List.of(value)));
    }

    @ParameterizedTest
    @CsvSource({
            "203.0.113.0/24, 203.0.113.42, ALLOW",
            "203.0.113.0/24, 203.0.114.42, DENY",
            "203.0.113.129/25, 203.0.113.255, ALLOW",
            "203.0.113.129/25, 203.0.113.127, DENY",
            "0.0.0.0/0, 203.0.113.42, ALLOW",
            "203.0.113.42/32, 203.0.113.42, ALLOW",
            "203.0.113.42/32, 203.0.113.43, DENY",
            "2001:db8::/32, 2001:db8::42, ALLOW",
            "2001:db8::/32, 2001:db9::42, DENY",
            "2001:db8::1234/33, 2001:db8:7fff::42, ALLOW",
            "2001:db8::1234/33, 2001:db8:8000::42, DENY",
            "::/0, 2001:db8::42, ALLOW",
            "2001:db8::42/128, 2001:0db8:0:0:0:0:0:0042, ALLOW",
            "2001:db8::42/128, 2001:db8::43, DENY",
            "2001:db8::42/127, 2001:db8::43, ALLOW",
            "2001:db8::42/127, 2001:db8::44, DENY",
            "::/0, 203.0.113.42, DENY",
            "0.0.0.0/0, 2001:db8::42, DENY",
            "2001:db8::/129, 2001:db8::42, DENY",
            "2001:db8::/-1, 2001:db8::42, DENY",
            "203.0.113.0/33, 203.0.113.42, DENY",
            "203.0.113.0/-1, 203.0.113.42, DENY",
            "999.0.0.0/0, 203.0.113.42, DENY",
            "example.com/0, 203.0.113.42, DENY",
            "2001:db8::/32/extra, 2001:db8::42, DENY",
            "2001:db8::/32, invalid, DENY",
            "203.0.113.42, 203.0.113.42, ALLOW",
            "203.0.113.42, 203.0.113.43, DENY",
            "2001:db8::42, 2001:0db8:0:0:0:0:0:0042, ALLOW",
            "2001:0DB8::0042, 2001:db8::42, ALLOW",
            "0:0:0:0:0:0:0:1, ::1, ALLOW",
            "2001:db8::42, 2001:db8::43, DENY",
            "203.0.113.42, 2001:db8::42, DENY",
            "::ffff:203.0.113.42, 203.0.113.42, DENY",
            "fe80::1%1, fe80::1, DENY",
            "example.com, example.com, DENY",
            "2001:db8::42, invalid, DENY"
    })
    void ipConditionsMatchAddressFamilyAndPrefix(String range, String sourceIp, Decision expected) {
        assertEquals(expected, decision("IpAddress", List.of(range), List.of(sourceIp)));
        Decision negated = expected == Decision.ALLOW ? Decision.DENY : Decision.ALLOW;
        assertEquals(negated, decision("NotIpAddress", List.of(range), List.of(sourceIp)));
    }

    @ParameterizedTest
    @CsvSource({
            "NumericEquals, 10, invalid, DENY",
            "NumericNotEquals, 10, invalid, DENY",
            "NumericLessThanEquals, 10, invalid, DENY",
            "NumericEquals, 10, 10.0, ALLOW",
            "NumericLessThanEquals, 9007199254740992, 9007199254740993, DENY",
            "NumericGreaterThan, 9007199254740992, 9007199254740993, ALLOW",
            "DateEquals, 2026-01-01T00:00:00Z, invalid, DENY",
            "DateNotEquals, 2026-01-01T00:00:00Z, invalid, DENY",
            "DateLessThan, 2026-01-01T00:00:00Z, 2025-12-31T23:59:59Z, ALLOW",
            "DateEquals, 1893456000, 2030-01-01T00:00:00Z, ALLOW",
            "DateEquals, 2030-01-01, 2030-01-01T00:00:00Z, ALLOW",
            "DateEquals, 2030-01, 2030-01-01T00:00:00Z, ALLOW",
            "DateEquals, 2030-01-01T00:00Z, 2030-01-01T00:00:00Z, ALLOW",
            "DateEquals, 2030-01-01T05:30+05:30, 2030-01-01T00:00:00Z, ALLOW",
            "DateEquals, 2030-01-01T00:00:00.000Z, 2030-01-01T00:00:00Z, ALLOW",
            "DateGreaterThanEquals, 2020-01-01, 2026-10-05T04:58:46Z, ALLOW",
            "DateLessThan, 2020-01-01, 1577836800, DENY",
            "DateLessThan, 2020-01-01, 1577836799, ALLOW",
            "DateEquals, 2030-01-01t00:00:00z, 2030-01-01T00:00:00Z, ALLOW",
            "DateEquals, 2030-01-01T00:00, 2030-01-01T00:00:00Z, DENY",
            "DateEquals, 2030-13-01, 2030-01-01T00:00:00Z, DENY",
            "DateEquals, 99999999999999999999, 2030-01-01T00:00:00Z, DENY"
    })
    void numericAndDateConditionsCompareExactlyAndRejectUnparsableValues(String operator, String policyValue,
                                                                          String requestValue, Decision expected) {
        assertEquals(expected, decision(operator, List.of(policyValue), List.of(requestValue)));
    }

    @ParameterizedTest
    @CsvSource({"NumericEquals, 10", "NumericNotEquals, 10", "DateEquals, 2026-01-01T00:00:00Z",
            "DateNotEquals, 2026-01-01T00:00:00Z"})
    void numericAndDateConditionsNeverMatchANullRequestValue(String operator, String policyValue) {
        assertEquals(Decision.DENY, decision(operator, List.of(policyValue), Collections.singletonList(null)));
    }

    @Test
    void setOperatorsRemainCaseSensitive() {
        assertEquals(Decision.DENY, decision("ForAllValues:StringLike",
                List.of("home/Alice/*"), List.of("home/Alice/notes", "home/alice/notes")));
        assertEquals(Decision.ALLOW, decision("ForAnyValue:StringLike",
                List.of("home/Alice/*"), List.of("home/Alice/notes", "home/alice/notes")));
        assertEquals(Decision.DENY, decision("ForAnyValue:ArnLike",
                List.of("arn:aws:sns:*:*:Alerts"), List.of("arn:aws:sns:us-east-1:111122223333:alerts")));
    }

    @Test
    void negatedOperatorsRequireMismatchAgainstEveryPolicyValue() {
        assertEquals(Decision.DENY, decision("ArnNotLike",
                List.of("arn:aws:sns:*:*:Alerts", "arn:aws:sns:*:*:alerts"),
                List.of("arn:aws:sns:us-east-1:111122223333:alerts")));
        assertEquals(Decision.ALLOW, decision("ArnNotLike",
                List.of("arn:aws:sns:*:*:Alerts", "arn:aws:sns:*:*:Warnings"),
                List.of("arn:aws:sns:us-east-1:111122223333:alerts")));
    }

    @Test
    void publicPrincipalGlobRemainsCaseInsensitive() {
        assertTrue(IamPolicyEvaluator.globMatches("arn:aws:iam::*:user/Alice", "arn:aws:iam::111122223333:user/alice"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAllowHoldsOnAKeySpelledTwoWaysOnlyWhereEverySpellingMatches(boolean matchingSpellingFirst) {
        Map<String, Object> allow = statement("Allow", "StringEquals", "Production");

        assertEquals(Decision.DENY, decision(List.of(allow),
                spelledTwoWays("Production", "Test", matchingSpellingFirst)));
        assertEquals(Decision.ALLOW, decision(List.of(allow), spelledTwoWays("Production", "Production", true)));
        assertEquals(Decision.ALLOW, decision(List.of(allow),
                Map.of("KMS:ENCRYPTIONCONTEXT:STAGE", List.of("Production"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDenyAppliesOnAKeySpelledTwoWaysWhereAnySpellingMatches(boolean matchingSpellingFirst) {
        Map<String, Object> allowAll = Map.of("Effect", "Allow", "Action", "kms:Encrypt", "Resource", "*");
        Map<String, Object> deny = statement("Deny", "StringEquals", "Restricted");
        Map<String, Object> denyUnlessProduction = statement("Deny", "StringNotEquals", "Production");

        assertEquals(Decision.DENY, decision(List.of(allowAll, deny),
                spelledTwoWays("Restricted", "Open", matchingSpellingFirst)));
        assertEquals(Decision.ALLOW, decision(List.of(allowAll, deny), spelledTwoWays("Open", "Shared", true)));
        assertEquals(Decision.DENY, decision(List.of(allowAll, denyUnlessProduction),
                spelledTwoWays("Test", "Production", matchingSpellingFirst)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDenyReadsOneSpellingForEveryComparisonOfItsKey(boolean lowSpellingFirst) {
        Map<String, Object> allowAll = Map.of("Effect", "Allow", "Action", "kms:Encrypt", "Resource", "*");
        Map<String, Object> denyBetween = Map.of("Effect", "Deny", "Action", "kms:Encrypt", "Resource", "*",
                "Condition", Map.of("NumericGreaterThan", Map.of(STAGE_KEY, "10"),
                        "NumericLessThan", Map.of("kms:encryptioncontext:stage", "20")));

        assertEquals(Decision.ALLOW, decision(List.of(allowAll, denyBetween),
                spelledTwoWays("5", "25", lowSpellingFirst)));
        assertEquals(Decision.DENY, decision(List.of(allowAll, denyBetween),
                spelledTwoWays("15", "25", lowSpellingFirst)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSimulatedResourcePolicyReadsEverySpelling(boolean matchingSpellingFirst) {
        String keyArn = "arn:aws:kms:us-east-1:111122223333:key/case-spellings";
        String resourcePolicy = JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(Map.of("Effect", "Deny", "Principal", "*", "Action", "kms:Encrypt",
                        "Resource", "*", "Condition", Map.of("StringEquals", Map.of(STAGE_KEY, "Restricted"))))));
        String allowAll = JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(Map.of("Effect", "Allow", "Action", "kms:Encrypt", "Resource", "*"))));

        SimulationReport report = evaluator.simulate(CallerContext.of(List.of(allowAll)),
                new SimulatedResourcePolicy(resourcePolicy, "arn:aws:iam::111122223333:user/alice", "111122223333",
                        "111122223333"),
                "kms:Encrypt", keyArn, spelledTwoWays("Restricted", "Open", matchingSpellingFirst));

        assertEquals(SimulationDecision.EXPLICIT_DENY, report.decision());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTrustStatementReadsAKeySpelledTwoWaysByItsEffect(boolean matchingSpellingFirst) {
        Map<String, List<String>> context = spelledTwoWays("Production", "Test", matchingSpellingFirst);

        assertFalse(evaluator.conditionMatches(json(statement("Allow", "StringEquals", "Production")), context,
                "2012-10-17"));
        assertTrue(evaluator.conditionMatches(json(statement("Deny", "StringEquals", "Production")), context,
                "2012-10-17"));
    }

    /** The context with the key {@link #STAGE_KEY} spelled two ways, {@code Stage} first or {@code stage} first. */
    private static Map<String, List<String>> spelledTwoWays(String capitalized, String lowercase,
                                                            boolean capitalizedFirst) {
        Map<String, List<String>> context = new LinkedHashMap<>();
        if (capitalizedFirst) {
            context.put(STAGE_KEY, List.of(capitalized));
        }
        context.put("kms:EncryptionContext:stage", List.of(lowercase));
        context.putIfAbsent(STAGE_KEY, List.of(capitalized));
        return context;
    }

    private static Map<String, Object> statement(String effect, String operator, String value) {
        return Map.of("Effect", effect, "Action", "kms:Encrypt", "Resource", "*",
                "Condition", Map.of(operator, Map.of(STAGE_KEY, value)));
    }

    private Decision decision(List<Map<String, Object>> statements, Map<String, List<String>> context) {
        String policy = JacksonConfig.jsonMapper().writeValueAsString(
                Map.of("Version", "2012-10-17", "Statement", statements));
        return evaluator.simulateCustomPolicy(List.of(policy), "kms:Encrypt", "*", context);
    }

    private static JsonNode json(Map<String, Object> statement) {
        return JacksonConfig.jsonMapper().valueToTree(statement);
    }

    private Decision decision(String operator, List<String> patterns, List<String> values) {
        String conditionKey = operator.endsWith("IpAddress") ? "aws:SourceIp" : "aws:SourceArn";
        String policy;
        try {
            policy = JacksonConfig.jsonMapper().writeValueAsString(Map.of(
                    "Version", "2012-10-17",
                    "Statement", List.of(Map.of("Effect", "Allow", "Action", "s3:GetObject", "Resource", "*",
                            "Condition", Map.of(operator, Map.of(conditionKey, patterns))))));
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
        return evaluator.simulateCustomPolicy(List.of(policy), "s3:GetObject", "*",
                Map.of(conditionKey, values));
    }
}
