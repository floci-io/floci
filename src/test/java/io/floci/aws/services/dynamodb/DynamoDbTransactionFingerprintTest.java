package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class DynamoDbTransactionFingerprintTest {

    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/T";
    private static final String KEY = "\"Key\":{\"pk\":{\"S\":\"x\"}}";
    private static final String ONE = "{\":v\":{\"N\":\"1\"},\":w\":{\"N\":\"2\"}}";
    private static final String SAME_VALUE_OTHER_NAME = "{\":v\":{\"N\":\"1\"},\":x\":{\"N\":\"1\"}}";
    private static final List<List<String>> NUMBER_SPELLINGS = List.of(
            List.of("1", "1.0", "1.00", "10e-1", "01", "+1", "1E0", "1."),
            List.of("0", "-0", "0.0"),
            List.of("100", "1e2"),
            List.of("0.5", ".5"));

    private static String fingerprint(String requestJson) {
        JsonNode request = JacksonConfig.jsonMapper().readTree(requestJson);
        List<JsonNode> items = new ArrayList<>();
        request.get("TransactItems").forEach(items::add);
        return DynamoDbTransactionFingerprint.of(items, request,
                name -> TABLE_ARN.equals(name) ? "T" : name);
    }

    private static String op(String operation, String members) {
        return "{\"" + operation + "\":{\"TableName\":\"T\"," + members + "}}";
    }

    private static String update(String expression, String names, String values) {
        return op("Update", KEY + ",\"UpdateExpression\":\"" + expression + "\""
                + (names == null ? "" : ",\"ExpressionAttributeNames\":" + names)
                + (values == null ? "" : ",\"ExpressionAttributeValues\":" + values));
    }

    private static String updateWithCondition(String condition, String names, String values) {
        return op("Update", KEY + ",\"UpdateExpression\":\"ADD n :v\",\"ConditionExpression\":\"" + condition + "\""
                + (names == null ? "" : ",\"ExpressionAttributeNames\":" + names)
                + ",\"ExpressionAttributeValues\":" + values);
    }

    private static String check(String condition, String names, String values) {
        return op("ConditionCheck", KEY + ",\"ConditionExpression\":\"" + condition + "\""
                + (names == null ? "" : ",\"ExpressionAttributeNames\":" + names)
                + ",\"ExpressionAttributeValues\":" + values);
    }

    private static String put(String item) {
        return op("Put", "\"Item\":{" + item + "}");
    }

    private static String request(String... items) {
        return "{\"TransactItems\":[" + String.join(",", items) + "]}";
    }

    private static String requestWith(String members, String... items) {
        return "{" + members + ",\"TransactItems\":[" + String.join(",", items) + "]}";
    }

    private static Arguments pair(String first, String second) {
        return Arguments.of(first, second);
    }

    private static Stream<Arguments> updatePair(String firstExpression, String secondExpression) {
        return Stream.of(pair(request(update(firstExpression, null, ONE)),
                request(update(secondExpression, null, ONE))));
    }

    private static Stream<Arguments> numberSpellings() {
        List<Arguments> pairs = new ArrayList<>();
        for (List<String> spellings : NUMBER_SPELLINGS) {
            for (String other : spellings.subList(1, spellings.size())) {
                pairs.add(pair(numberRequests(spellings.getFirst()), numberRequests(other)));
            }
        }
        return pairs.stream();
    }

    private static String numberRequests(String number) {
        String n = "{\"N\":\"" + number + "\"}";
        return request(
                update("ADD n :v", null, "{\":v\":" + n + "}"),
                op("Delete", "\"Key\":{\"pk\":" + n + "}"),
                put("\"pk\":{\"S\":\"x\"},\"a\":" + n + ",\"m\":{\"M\":{\"k\":" + n + "}},\"l\":{\"L\":[" + n
                        + "]},\"ns\":{\"NS\":[\"" + number + "\",\"7\"]}"));
    }

    private static Arguments valuePair(String expression, String first, String second) {
        return pair(request(update(expression, null, "{\":v\":" + first + "}")),
                request(update(expression, null, "{\":v\":" + second + "}")));
    }

    private static Stream<Arguments> unknownMembers() {
        String ignored = "{\"N\":\"1\",\"ignored\":\"x\"}";
        return Stream.of(
                valuePair("ADD n :v", ignored, "{\"N\":\"1.0\",\"ignored\":\"x\"}"),
                valuePair("ADD n :v", ignored, "{\"N\":\"1\"}"),
                valuePair("ADD n :v", ignored, "{\"N\":\"1\",\"ignored\":\"y\"}"),
                valuePair("ADD n :v", "{\"ignored\":\"x\",\"N\":\"1\"}", "{\"N\":\"1.0\"}"),
                valuePair("ADD n :v", "{\"N\":\"1\",\"ignored\":{\"a\":[1]}}", "{\"N\":\"1.0\"}"),
                valuePair("SET v = :v", "{\"L\":[{\"N\":\"1\",\"ignored\":\"x\"}]}", "{\"L\":[{\"N\":\"1.0\"}]}"),
                valuePair("SET v = :v", "{\"S\":\"a\",\"ignored\":\"x\"}", "{\"S\":\"a\"}"),
                valuePair("SET v = :v", "{\"BOOL\":true,\"ignored\":\"x\"}", "{\"BOOL\":true}"),
                valuePair("SET v = :v", "{\"NULL\":true,\"ignored\":\"x\"}", "{\"NULL\":true}"),
                valuePair("SET v = :v", "{\"SS\":[\"b\",\"a\"],\"ignored\":\"x\"}", "{\"SS\":[\"a\",\"b\"]}"),
                valuePair("SET v = :v", "{\"M\":{\"k\":{\"N\":\"1\",\"ignored\":\"x\"}},\"ignored\":\"y\"}",
                        "{\"M\":{\"k\":{\"N\":\"1.0\"}}}"),
                pair(request(put("\"pk\":{\"S\":\"x\"},\"v\":{\"N\":\"1\",\"ignored\":\"x\"}")),
                        request(put("\"pk\":{\"S\":\"x\"},\"v\":{\"N\":\"1.0\"}"))));
    }

    private static Stream<Arguments> sameRequests() {
        String sameNames = "{\"#n\":\"n\"}";
        return Stream.of(
                numberSpellings(),
                unknownMembers(),
                Stream.of(
                        pair(request(put("\"pk\":{\"S\":\"x\"},\"s\":{\"SS\":[\"a\",\"b\",\"c\"]}")),
                                request(put("\"pk\":{\"S\":\"x\"},\"s\":{\"SS\":[\"c\",\"a\",\"b\"]}"))),
                        pair(request(put("\"pk\":{\"S\":\"x\"},\"s\":{\"NS\":[\"1\",\"2\",\"3\"]}")),
                                request(put("\"pk\":{\"S\":\"x\"},\"s\":{\"NS\":[\"3\",\"1.0\",\"2\"]}"))),
                        pair(request(put("\"pk\":{\"S\":\"x\"},\"s\":{\"BS\":[\"YQ==\",\"Yg==\"]}")),
                                request(put("\"pk\":{\"S\":\"x\"},\"s\":{\"BS\":[\"Yg==\",\"YQ==\"]}"))),
                        pair(request(put("\"pk\":{\"S\":\"x\"},\"m\":{\"M\":{\"a\":{\"S\":\"1\"},\"b\":{\"S\":\"2\"}}}")),
                                request(put("\"pk\":{\"S\":\"x\"},\"m\":{\"M\":{\"b\":{\"S\":\"2\"},\"a\":{\"S\":\"1\"}}}"))),
                        pair(request(put("\"pk\":{\"S\":\"x\"},\"a\":{\"S\":\"1\"},\"b\":{\"S\":\"2\"}")),
                                request(put("\"b\":{\"S\":\"2\"},\"a\":{\"S\":\"1\"},\"pk\":{\"S\":\"x\"}"))),
                        pair(request(update("ADD n :v, m :w", null, ONE)),
                                request(update("ADD n :v, m :w", null,
                                        "{\":w\":{\"N\":\"2\"},\":v\":{\"N\":\"1\"}}")))),
                updatePair("ADD n :v", "add   n   :v"),
                updatePair("ADD n :v", "add n :v"),
                updatePair("SET a = :v", "SET a=:v"),
                updatePair("SET a = :v, b = :v", "SET b = :v, a = :v"),
                updatePair("ADD a :v, b :w", "ADD b :w, a :v"),
                updatePair("SET a = :v REMOVE b ADD c :w", "ADD c :w REMOVE b SET a = :v"),
                updatePair("SET n = n + :v", "SET n = (n + :v)"),
                updatePair("SET n = n + :v", "SET n = (n) + (:v)"),
                Stream.of(
                        pair(request(update("ADD n :amount", null, "{\":amount\":{\"N\":\"1\"}}")),
                                request(update("ADD n :a", null, "{\":a\":{\"N\":\"1\"}}"))),
                        pair(request(update("ADD n :v", null, ONE)),
                                request(update("ADD #n :v", sameNames, ONE))),
                        pair(request(update("ADD #n :v", "{\"#n\":\"n\"}", ONE)),
                                request(update("ADD #m :v", "{\"#m\":\"n\"}", ONE))),
                        pair(request(update("SET a = :v, b = :v", null, SAME_VALUE_OTHER_NAME)),
                                request(update("SET a = :v, b = :x", null, SAME_VALUE_OTHER_NAME))),
                        pair(request(update("SET m.x = :v", null, ONE)),
                                request(update("SET #m.#x = :v", "{\"#m\":\"m\",\"#x\":\"x\"}", ONE))),
                        pair(request(update("SET l[0] = :v", null, ONE)),
                                request(update("SET #l[0] = :v", "{\"#l\":\"l\"}", ONE)))),
                conditionPairs(),
                Stream.of(
                        pair(request(update("ADD n :v", null, ONE)),
                                request(withMember(update("ADD n :v", null, ONE), "Update",
                                        "\"ReturnValuesOnConditionCheckFailure\":\"NONE\""))),
                        pair(request(update("ADD n :v", null, ONE)),
                                requestWith("\"ReturnConsumedCapacity\":\"NONE\"", update("ADD n :v", null, ONE))),
                        pair(request(update("ADD n :v", null, ONE)),
                                requestWith("\"ReturnItemCollectionMetrics\":\"NONE\"",
                                        update("ADD n :v", null, ONE))),
                        pair(request(update("ADD n :v", null, ONE)),
                                request(update("ADD n :v", null, ONE).replace("\"T\"", "\"" + TABLE_ARN + "\"")))))
                .flatMap(stream -> stream);
    }

    private static String withMember(String item, String operation, String member) {
        return item.replace("{\"" + operation + "\":{", "{\"" + operation + "\":{" + member + ",");
    }

    private static Stream<Arguments> conditionPairs() {
        String values = "{\":w\":{\"N\":\"1\"},\":v\":{\"N\":\"2\"}}";
        return Stream.of(
                pair(request(check("a = :w and b = :w", null, values)),
                        request(check("a=:w AND b=:w", null, values))),
                pair(request(check("zz BETWEEN :w AND :v", null, values)),
                        request(check("zz between :w and :v", null, values))),
                pair(request(check("not zz = :w", null, values)),
                        request(check("NOT (zz = :w)", null, values))),
                pair(request(check("attribute_not_exists(zz)", null, values)),
                        request(check("attribute_not_exists( zz )", null, values))),
                pair(request(check("(a = :w AND b = :w)", null, values)),
                        request(check("a = :w AND b = :w", null, values))),
                pair(request(check("NOT NOT c = :w", null, values)),
                        request(check("NOT (NOT (c = :w))", null, values))),
                pair(request(check("a = :w AND b = :w OR c = :w", null, values)),
                        request(check("(a = :w AND b = :w) OR c = :w", null, values))),
                pair(request(check("a = :w AND b = :w AND c = :w", null, values)),
                        request(check("a = :w AND (b = :w AND c = :w)", null, values))),
                pair(request(check("a = :w AND b = :w AND c = :w AND d = :w", null, values)),
                        request(check("a = :w AND (b = :w AND (c = :w AND d = :w))", null, values))),
                pair(request(check("a = :w OR b = :w OR c = :w", null, values)),
                        request(check("a = :w OR (b = :w OR c = :w)", null, values))),
                pair(request(check("#a = :w", "{\"#a\":\"a\"}", values)),
                        request(check("#b = :w", "{\"#b\":\"a\"}", values))),
                pair(request(updateWithCondition("zz = :w", null, values)),
                        request(updateWithCondition("zz = :x", null, "{\":x\":{\"N\":\"1\"},\":v\":{\"N\":\"2\"}}"))));
    }

    @ParameterizedTest
    @MethodSource("sameRequests")
    void sameRequest(String first, String second) {
        assertEquals(fingerprint(first), fingerprint(second));
    }

    private static Stream<Arguments> anotherRequests() {
        String values = "{\":w\":{\"N\":\"1\"},\":v\":{\"N\":\"2\"}}";
        String item = update("ADD n :v", null, ONE);
        return Stream.of(
                valuePair("ADD n :v", "{\"N\":\"1\",\"ignored\":\"x\"}", "{\"N\":\"2\"}"),
                pair(request(update("ADD n :v", null, "{\":v\":{\"N\":\"1\"}}")),
                        request(update("ADD n :v", null, "{\":v\":{\"N\":\"2\"}}"))),
                pair(request(update("ADD n :v", null, "{\":v\":{\"S\":\"1\"}}")),
                        request(update("ADD n :v", null, "{\":v\":{\"N\":\"1\"}}"))),
                pair(request(put("\"pk\":{\"S\":\"x\"},\"a\":{\"S\":\"1\"}")),
                        request(put("\"pk\":{\"S\":\"x\"},\"a\":{\"S\":\"2\"}"))),
                pair(request(update("SET n = n + :v", null, ONE)),
                        request(update("SET n = :v + n", null, ONE))),
                pair(request(update("SET n = n - :v", null, "{\":v\":{\"N\":\"1\"}}")),
                        request(update("SET n = n + :v", null, "{\":v\":{\"N\":\"-1\"}}"))),
                pair(request(check("zz <> :w", null, values)),
                        request(check(":w <> zz", null, values))),
                pair(request(check("a = :w AND b = :w", null, values)),
                        request(check("b = :w AND a = :w", null, values))),
                pair(request(check("a = :w OR b = :w", null, values)),
                        request(check("b = :w OR a = :w", null, values))),
                pair(request(check("a = :w AND b = :w AND c = :w", null, values)),
                        request(check("(a = :w AND b = :w) AND c = :w", null, values))),
                pair(request(check("a = :w AND b = :w AND c = :w AND d = :w", null, values)),
                        request(check("a = :w AND (b = :w AND c = :w) AND d = :w", null, values))),
                pair(request(check("a = :w OR b = :w OR c = :w", null, values)),
                        request(check("(a = :w OR b = :w) OR c = :w", null, values))),
                pair(request(check("a IN (:w, :v)", null, values)),
                        request(check("a IN (:v, :w)", null, values))),
                pair(request(put("\"pk\":{\"S\":\"x\"},\"l\":{\"L\":[{\"S\":\"a\"},{\"S\":\"b\"}]}")),
                        request(put("\"pk\":{\"S\":\"x\"},\"l\":{\"L\":[{\"S\":\"b\"},{\"S\":\"a\"}]}"))),
                pair(request(item, put("\"pk\":{\"S\":\"x\"}")),
                        request(put("\"pk\":{\"S\":\"x\"}"), item)),
                pair(request(item), request(item, put("\"pk\":{\"S\":\"x\"}"))),
                pair(request(update("ADD n :v", null, values)),
                        request(updateWithCondition("zz = :w", null, values))),
                pair(request(update("ADD n :v", null, ONE)),
                        request(withMember(update("ADD n :v", null, ONE), "Update",
                                "\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\""))),
                pair(requestWith("\"ReturnConsumedCapacity\":\"INDEXES\"", item),
                        requestWith("\"ReturnConsumedCapacity\":\"TOTAL\"", item)),
                pair(requestWith("\"ReturnConsumedCapacity\":\"TOTAL\"", item), request(item)),
                pair(requestWith("\"ReturnConsumedCapacity\":\"INDEXES\"", item),
                        requestWith("\"ReturnConsumedCapacity\":\"NONE\"", item)),
                pair(requestWith("\"ReturnItemCollectionMetrics\":\"SIZE\"", item), request(item)),
                pair(request(update("SET a = :v", null, ONE)),
                        request(put("\"pk\":{\"S\":\"x\"},\"a\":{\"N\":\"1\"}"))));
    }

    @ParameterizedTest
    @MethodSource("anotherRequests")
    void anotherRequest(String first, String second) {
        assertNotEquals(fingerprint(first), fingerprint(second));
    }

    @Test
    void anUpdateExpressionThatCannotBeParsedIsComparedAsWritten() {
        String broken = request(update("SET = :v", null, ONE));
        assertDoesNotThrow(() -> fingerprint(broken));
        assertEquals(fingerprint(broken), fingerprint(request(update("SET = :v", null, ONE))));
        assertNotEquals(fingerprint(broken), fingerprint(request(update("SET  = :v", null, ONE))));
    }
}
