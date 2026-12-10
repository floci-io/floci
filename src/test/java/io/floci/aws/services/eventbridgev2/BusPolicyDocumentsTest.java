package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BusPolicyDocumentsTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCT = "123456789012";
    private static final String BUS = "arn:aws:events:us-east-1:123456789012:event-busv2/orders/abc";
    private static final String INVALID = "The resource policy is invalid";
    private static final String EMPTY = "PolicyDocument must not be the empty policy \"{}\". "
            + "Use DeleteResourcePolicy to remove the resource policy.";

    @Test
    void topLevelIsWrittenInOrderAndCompact() {
        String input = "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCT
                + ":root\"},\"Action\":\"events:PutEvents\",\"Resource\":\"" + BUS + "\"}],\"Id\":\"pid\","
                + "\"Version\":\"2012-10-17\"}";

        assertEquals("{\"Version\":\"2012-10-17\",\"Id\":\"pid\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCT + ":root\"},\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"" + BUS + "\"}]}", keep(input));
    }

    @Test
    void statementKeysAreReorderedAndValuesNormalized() {
        String input = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Condition\":{\"Bool\":"
                + "{\"aws:SecureTransport\":true}},\"Resource\":\"" + BUS + "\",\"NotAction\":"
                + "[\"events:DescribeEventBus\"],\"Principal\":{\"AWS\":[\"" + ACCT + "\",\"arn:aws:iam::" + ACCT
                + ":root\"]},\"Effect\":\"Deny\",\"Sid\":\"a\"}]}";

        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"a\",\"Effect\":\"Deny\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCT + ":root\"},\"NotAction\":"
                + "\"events:DescribeEventBus\",\"Resource\":\"" + BUS + "\",\"Condition\":{\"Bool\":"
                + "{\"aws:SecureTransport\":\"true\"}}}]}", keep(input));
    }

    @Test
    void principalTypesAreSortedAndTheirValuesToo() {
        JsonNode principal = statement(keep(statementOf("\"Principal\":{\"Service\":[\"sns.amazonaws.com\","
                + "\"events.amazonaws.com\"],\"AWS\":[\"arn:aws:iam::" + ACCT + ":root\"]}"))).get("Principal");

        assertEquals("{\"AWS\":\"arn:aws:iam::" + ACCT + ":root\",\"Service\":[\"events.amazonaws.com\","
                + "\"sns.amazonaws.com\"]}", principal.toString());
    }

    @Test
    void anAccountIdTakesTheRootArnOfThePartitionOfTheBus() {
        String kept = BusPolicyDocuments.keep(MAPPER, statementOf("\"Principal\":{\"AWS\":\"" + ACCT + "\"}"),
                "aws-cn");

        assertEquals("arn:aws-cn:iam::" + ACCT + ":root", statement(kept).get("Principal").get("AWS").stringValue());
    }

    @Test
    void conditionOperatorsFollowHashMapOrderAndValuesBecomeText() {
        String input = statementOf("\"Condition\":{\"StringLike\":{\"aws:PrincipalTag/b\":\"x*\","
                + "\"aws:PrincipalTag/a\":[\"p\",\"q\"]},\"Bool\":{\"aws:SecureTransport\":true},"
                + "\"NumericLessThan\":{\"aws:MultiFactorAuthAge\":3600},\"ArnLike\":{\"aws:PrincipalArn\":"
                + "\"arn:aws:iam::" + ACCT + ":root\"},\"StringEquals\":{\"aws:PrincipalTag/z\":[\"one\"],"
                + "\"aws:PrincipalTag/c\":\"c\",\"aws:PrincipalTag/m\":\"m\"}}");

        JsonNode condition = statement(keep(input)).get("Condition");

        assertEquals(List.of("StringEquals", "StringLike", "Bool", "NumericLessThan", "ArnLike"),
                List.copyOf(condition.propertyNames()));
        assertEquals("one", condition.get("StringEquals").get("aws:PrincipalTag/z").stringValue());
        assertEquals("true", condition.get("Bool").get("aws:SecureTransport").stringValue());
        assertEquals("3600", condition.get("NumericLessThan").get("aws:MultiFactorAuthAge").stringValue());
        assertEquals("[\"p\",\"q\"]", condition.get("StringLike").get("aws:PrincipalTag/a").toString());
        assertEquals(List.of("aws:PrincipalTag/z", "aws:PrincipalTag/c", "aws:PrincipalTag/m"),
                List.copyOf(condition.get("StringEquals").propertyNames()));
    }

    @Test
    void textIsWrittenRawAndFloatsKeepTheirDigits() {
        String input = statementOf("\"Condition\":{\"StringEquals\":{\"aws:PrincipalTag/x\":\"café ü\","
                + "\"aws:PrincipalTag/y\":\"a\\/b\"},\"NumericLessThan\":{\"aws:MultiFactorAuthAge\":1.50}}");

        String kept = keep(input);

        assertEquals(true, kept.contains("\"aws:PrincipalTag/x\":\"café ü\""));
        assertEquals(true, kept.contains("\"aws:PrincipalTag/y\":\"a/b\""));
        assertEquals(true, kept.contains("\"aws:MultiFactorAuthAge\":\"1.50\""));
    }

    @Test
    void actionsAndResourcesKeepOrderAndDuplicatesAndCase() {
        JsonNode statement = statement(keep(statementOf("\"Action\":[\"events:PutEvents\",\"events:PutEvents\"],"
                + "\"Resource\":[\"" + BUS + "\",\"*\"],\"NotResource\":[\"x\"],\"NotAction\":\"Events:putevents\"")));

        assertEquals("[\"events:PutEvents\",\"events:PutEvents\"]", statement.get("Action").toString());
        assertEquals("[\"" + BUS + "\",\"*\"]", statement.get("Resource").toString());
        assertEquals("x", statement.get("NotResource").stringValue());
        assertEquals("Events:putevents", statement.get("NotAction").stringValue());
    }

    @Test
    void effectIsNormalizedAndMissingVersionBecomesTheOldOne() {
        String kept = keep("{\"Statement\":{\"Effect\":\"allow\",\"Principal\":\"*\",\"Action\":\"events:*\","
                + "\"Condition\":{\"Bool\":{\"a\":\"b\"}}}}");

        assertEquals("{\"Version\":\"2008-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                + "\"Action\":\"events:*\",\"Condition\":{\"Bool\":{\"a\":\"b\"}}}]}", kept);
        assertEquals("{\"AWS\":\"*\"}", statement(keep(statementOf("\"Principal\":{\"AWS\":\"*\"}")))
                .get("Principal").toString());
    }

    @Test
    void theEmptyObjectIsRefusedWithItsOwnMessage() {
        assertEquals(EMPTY, refusal("{}"));
    }

    @Test
    void invalidDocumentsAreRefused() {
        List<String> documents = List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Effect\":\"Allow\"}]}",
                "{\"Foo\":1,\"Statement\":{}}",
                statementOf("\"Foo\":1"),
                statementOf("\"Effect\":\"Allow\"") + " x",
                "[]",
                "\"x\"",
                "{not json",
                "{\"Version\":\"2020-01-01\",\"Statement\":{}}",
                "{\"Version\":2012,\"Statement\":{}}",
                "{\"Version\":\"2012-10-17\"}",
                "{\"Statement\":[]}",
                "{\"Statement\":\"x\"}",
                "{\"Statement\":[1]}",
                statementOf("\"Effect\":\"Maybe\""),
                statementOf("\"Effect\":1"),
                statementOf("\"Sid\":1"),
                statementOf("\"Principal\":\"x\""),
                statementOf("\"Principal\":{}"),
                statementOf("\"Principal\":{\"AWS\":1}"),
                statementOf("\"Principal\":{\"AWS\":[1]}"),
                statementOf("\"Principal\":{\"AWS\":[]}"),
                statementOf("\"Action\":1"),
                statementOf("\"Action\":[]"),
                statementOf("\"Resource\":[1]"),
                statementOf("\"Condition\":\"x\""),
                statementOf("\"Condition\":{\"Bool\":\"x\"}"),
                statementOf("\"Condition\":{\"Bool\":{\"a\":null}}"),
                statementOf("\"Condition\":{\"Bool\":{\"a\":{}}}"),
                statementOf("\"Condition\":{\"Bool\":{\"a\":[]}}"));

        for (String document : documents) {
            assertEquals(INVALID, refusal(document), document);
        }
    }

    private static String refusal(String document) {
        AwsException exception = assertThrows(AwsException.class, () -> keep(document));
        assertEquals("InvalidInputException", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        return exception.getMessage();
    }

    private static String statementOf(String members) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{" + members + "}]}";
    }

    private static JsonNode statement(String kept) {
        return MAPPER.readTree(kept).get("Statement").get(0);
    }

    private static String keep(String document) {
        return BusPolicyDocuments.keep(MAPPER, document, "aws");
    }
}
