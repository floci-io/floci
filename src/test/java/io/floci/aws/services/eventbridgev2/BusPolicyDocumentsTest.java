package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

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
        String input = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                + "\"Action\":\"events:PutEvents\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:PrincipalTag/x\":\"café ü\",\"aws:PrincipalTag/y\":\"a\\/b\"},\"NumericLessThan\":"
                + "{\"aws:MultiFactorAuthAge\":1.50}}}]}";

        String kept = keep(input);

        assertEquals(true, kept.contains("\"aws:PrincipalTag/x\":\"café ü\""));
        assertEquals(true, kept.contains("\"aws:PrincipalTag/y\":\"a/b\""));
        assertEquals(true, kept.contains("\"aws:MultiFactorAuthAge\":\"1.50\""));
    }

    @Test
    void actionsAndResourcesKeepOrderAndDuplicatesAndCase() {
        JsonNode statement = statement(keep(statementOf("\"Action\":[\"events:PutEvents\",\"events:PutEvents\"],"
                + "\"Resource\":[\"" + BUS + "\",\"*\"]")));
        JsonNode negated = statement(keep(statementWithout(List.of("Action", "Resource"),
                "\"NotResource\":[\"x\"],\"NotAction\":\"Events:putevents\"")));

        assertEquals("[\"events:PutEvents\",\"events:PutEvents\"]", statement.get("Action").toString());
        assertEquals("[\"" + BUS + "\",\"*\"]", statement.get("Resource").toString());
        assertEquals("x", negated.get("NotResource").stringValue());
        assertEquals("Events:putevents", negated.get("NotAction").stringValue());
    }

    @Test
    void effectIsNormalizedAndMissingVersionBecomesTheOldOne() {
        String kept = keep("{\"Statement\":{\"Effect\":\"allow\",\"Principal\":\"*\",\"Action\":\"events:*\","
                + "\"Resource\":\"*\",\"Condition\":{\"Bool\":{\"a\":\"b\"}}}}");

        assertEquals("{\"Version\":\"2008-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                + "\"Action\":\"events:*\",\"Resource\":\"*\",\"Condition\":{\"Bool\":{\"a\":\"b\"}}}]}", kept);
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
                statementOf("\"Condition\":{\"Bool\":{\"a\":[]}}"),
                statementOf("\"NotPrincipal\":{\"AWS\":\"*\"}"),
                statementOf("\"NotAction\":\"events:DescribeEventBus\""),
                statementOf("\"NotResource\":\"*\""),
                statementWithout(List.of("Effect"), ""),
                statementWithout(List.of("Principal"), ""),
                statementWithout(List.of("Action", "Effect"), ""),
                statementOf("\"Condition\":{\"StringEqualz\":{\"a\":\"b\"}}"),
                statementOf("\"Condition\":{\"stringequals\":{\"a\":\"b\"}}"),
                statementOf("\"Condition\":{\"ForAllValues:Foo\":{\"a\":\"b\"}}"),
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statementNode(List.of("Resource"), "") + ","
                        + statementNode(List.of(), "\"Condition\":{\"Foo\":{\"a\":\"b\"}}") + "]}");

        for (String document : documents) {
            assertEquals(INVALID, refusal(document), document);
        }
    }

    @Test
    void aStatementMissingActionOrResourceIsRefusedOnlyAfterEveryStatementIsRead() {
        assertEquals("Missing required field Action", refusal(statementWithout(List.of("Action", "Resource"), "")));
        assertEquals("Missing required field Resource", refusal(statementWithout(List.of("Resource"), "")));
        assertEquals("Missing required field Action", refusal("{\"Version\":\"2012-10-17\",\"Statement\":["
                + statementNode(List.of(), "") + "," + statementNode(List.of("Action"), "") + "]}"));
        assertEquals("Missing required field Action", refusal(statementWithout(List.of("Principal", "Action"),
                "\"NotPrincipal\":{\"AWS\":\"*\"}")));
    }

    @Test
    void allowWithNotPrincipalIsRefusedAndDenyIsKept() {
        assertEquals("Allow with NotPrincipal is not allowed.", refusal(statementWithout(List.of("Principal"),
                "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::" + ACCT + ":root\"}")));

        JsonNode kept = statement(keep(statementWithout(List.of("Principal"), "\"Effect\":\"Deny\","
                + "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::" + ACCT + ":root\"}")));

        assertEquals("Deny", kept.get("Effect").stringValue());
        assertEquals("arn:aws:iam::" + ACCT + ":root", kept.get("NotPrincipal").get("AWS").stringValue());
    }

    @Test
    void theOperatorsOfTheIamPolicyLanguageAreKept() {
        for (String operator : List.of("ForAnyValue:StringEquals", "StringEqualsIfExists", "Null")) {
            JsonNode condition = statement(keep(statementOf("\"Condition\":{\"" + operator + "\":{\"a\":\"b\"}}")))
                    .get("Condition");
            assertEquals(List.of(operator), List.copyOf(condition.propertyNames()));
        }
    }

    private static String refusal(String document) {
        AwsException exception = assertThrows(AwsException.class, () -> keep(document));
        assertEquals("InvalidInputException", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        return exception.getMessage();
    }

    private static String statementOf(String members) {
        return statementWithout(List.of(), members);
    }

    private static String statementWithout(List<String> removed, String members) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statementNode(removed, members) + "]}";
    }

    private static ObjectNode statementNode(List<String> removed, String members) {
        ObjectNode statement = (ObjectNode) MAPPER.readTree("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::" + ACCT + ":root\"},\"Action\":\"events:PutEvents\",\"Resource\":\"" + BUS + "\"}");
        removed.forEach(statement::remove);
        statement.setAll((ObjectNode) MAPPER.readTree("{" + members + "}"));
        return statement;
    }

    private static JsonNode statement(String kept) {
        return MAPPER.readTree(kept).get("Statement").get(0);
    }

    private static String keep(String document) {
        return BusPolicyDocuments.keep(MAPPER, document, "aws");
    }
}
