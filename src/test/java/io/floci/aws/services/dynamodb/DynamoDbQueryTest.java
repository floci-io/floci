package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbQueryTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final JsonNode VALUES = json("{':p':{'S':'a'},':x':{'S':'c'},':y':{'S':'f'}}");

    private final TableDefinition table = new TableDefinition("Orders",
            List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
            List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S")));

    @Test
    void startsAtTheNearestPossibleMatch() {
        for (Condition condition : List.of(
                new Condition("", null, "{'pk':{'S':'a'}}", true, "{'pk':{'S':'a'}}", false),
                new Condition(" AND sk = :x", legacy("EQ", "c"), key("c"), true, key("c"), false),
                new Condition(" AND sk > :x", legacy("GT", "c"), key("c"), false, "{'pk':{'S':'a'}}", false),
                new Condition(" AND sk >= :x", legacy("GE", "c"), key("c"), true, "{'pk':{'S':'a'}}", false),
                new Condition(" AND sk < :x", legacy("LT", "c"), "{'pk':{'S':'a'}}", true, key("c"), true),
                new Condition(" AND sk <= :x", legacy("LE", "c"), "{'pk':{'S':'a'}}", true, key("c"), false),
                new Condition(" AND sk BETWEEN :x AND :y", legacy("BETWEEN", "c", "f"),
                        key("c"), true, key("f"), false))) {
            for (boolean legacy : List.of(true, false)) {
                assertEquals(new DynamoDbRange.KeyEdge(json(condition.forwardKey), condition.forwardBefore),
                        condition.query(legacy, true).start(), condition + " forward, legacy " + legacy);
                assertEquals(new DynamoDbRange.KeyEdge(json(condition.backwardKey), condition.backwardBefore),
                        condition.query(legacy, false).start(), condition + " backward, legacy " + legacy);
            }
        }
    }

    @Test
    void endsOnlyAtAnInclusiveBound() {
        for (boolean legacy : List.of(true, false)) {
            assertEnds(new Condition(" AND sk = :x", legacy("EQ", "c")).query(legacy, true), "c", true, true);
            assertEnds(new Condition(" AND sk <= :x", legacy("LE", "c")).query(legacy, true), "c", true, false);
            assertEnds(new Condition(" AND sk >= :x", legacy("GE", "c")).query(legacy, true), "c", false, true);
            assertEnds(new Condition(" AND sk < :x", legacy("LT", "c")).query(legacy, true), "c", false, false);
            DynamoDbQuery between = new Condition(" AND sk BETWEEN :x AND :y", legacy("BETWEEN", "c", "f"))
                    .query(legacy, true);
            assertEnds(between, "c", false, true);
            assertEnds(between, "d", false, false);
            assertEnds(between, "f", true, false);
        }
    }

    @Test
    void refusesAStartKeyItCanNotHaveReturned() {
        for (boolean legacy : List.of(true, false)) {
            DynamoDbQuery whole = new Condition("", null).query(legacy, true);
            assertDoesNotThrow(() -> whole.validateStartKey(null, table));
            assertDoesNotThrow(() -> whole.validateStartKey(json(key("z")), table));
            assertRefused("The provided starting key is outside query boundaries based on provided conditions",
                    whole, "{'pk':{'S':'b'},'sk':{'S':'z'}}");

            DynamoDbQuery between = new Condition(" AND sk BETWEEN :x AND :y", legacy("BETWEEN", "c", "f"))
                    .query(legacy, true);
            assertDoesNotThrow(() -> between.validateStartKey(json(key("d")), table));
            assertRefused("The provided starting key does not match the range key predicate", between, key("g"));
            assertRefused("The provided starting key does not match the range key predicate", between, key("f"));

            assertRefused("The provided exclusive start key is invalid",
                    new Condition(" AND sk = :x", legacy("EQ", "c")).query(legacy, true), key("c"));
        }
    }

    private void assertRefused(String message, DynamoDbQuery query, String startKey) {
        AwsException refused = assertThrows(AwsException.class, () -> query.validateStartKey(json(startKey), table));
        assertEquals(message, refused.getMessage());
    }

    private static void assertEnds(DynamoDbQuery query, String sortKey, boolean forward, boolean backward) {
        assertEquals(forward, query.endsAt(json(key(sortKey)), true), query + " forward at " + sortKey);
        assertEquals(backward, query.endsAt(json(key(sortKey)), false), query + " backward at " + sortKey);
        assertTrue(query.partitionKey().has("pk"));
        assertFalse(query.partitionKey().has("sk"));
    }

    /** The same condition as an expression and as KeyConditions, and where its reads start. */
    private record Condition(String expression, String legacy, String forwardKey, boolean forwardBefore,
                             String backwardKey, boolean backwardBefore) {

        Condition(String expression, String legacy) {
            this(expression, legacy, null, false, null, false);
        }

        DynamoDbQuery query(boolean asLegacy, boolean forward) {
            TableDefinition table = new DynamoDbQueryTest().table;
            DynamoDbAccessPath accessPath = DynamoDbAccessPath.resolve(table, null);
            String partition = "'pk':{'ComparisonOperator':'EQ','AttributeValueList':[{'S':'a'}]}";
            return asLegacy
                    ? new DynamoDbQuery(accessPath, json("{" + partition + (legacy == null ? "" : "," + legacy) + "}"),
                            null, null, null, forward)
                    : new DynamoDbQuery(accessPath, null, "pk = :p" + expression, VALUES, null, forward);
        }
    }

    private static String legacy(String operator, String... values) {
        return "'sk':{'ComparisonOperator':'" + operator + "','AttributeValueList':[{'S':'"
                + String.join("'},{'S':'", values) + "'}]}";
    }

    private static String key(String sortKey) {
        return "{'pk':{'S':'a'},'sk':{'S':'" + sortKey + "'}}";
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text.replace('\'', '"'));
    }
}
