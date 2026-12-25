package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DynamoDbKeyConditionParserTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private JsonNode json(String raw) {
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void resolvesSimplePartitionKeyEquality() {
        assertEquals(json("{\"S\":\"USER_alice\"}"), DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v", null, json("{\":v\":{\"S\":\"USER_alice\"}}"), "pk"));
    }

    @Test
    void resolvesPartitionKeyEqualityAlongsideASortKeyCondition() {
        assertEquals(json("{\"S\":\"USER_alice\"}"), DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v AND sk > :s", null,
                json("{\":v\":{\"S\":\"USER_alice\"},\":s\":{\"S\":\"2020\"}}"), "pk"));
    }

    @Test
    void resolvesPartitionKeyEqualityInsideAGroupedCondition() {
        assertEquals(json("{\"S\":\"USER_alice\"}"), DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "(h1 = :a AND h2 = :b) AND r1 = :c", null,
                json("{\":a\":{\"S\":\"USER_alice\"},\":b\":{\"S\":\"x\"},\":c\":{\"S\":\"y\"}}"), "h1"));
    }

    @Test
    void resolvesAnAliasedPartitionKeyThroughExpressionAttributeNames() {
        assertEquals(json("{\"S\":\"USER_alice\"}"), DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "#p = :v", json("{\"#p\":\"pk\"}"),
                json("{\":v\":{\"S\":\"USER_alice\"}}"), "pk"));
    }

    @Test
    void resolvesNumericAndBinaryPartitionKeys() {
        assertEquals(json("{\"N\":\"42\"}"), DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v", null, json("{\":v\":{\"N\":\"42\"}}"), "pk"));
        assertEquals(json("{\"B\":\"YWJj\"}"), DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v", null, json("{\":v\":{\"B\":\"YWJj\"}}"), "pk"));
    }

    @Test
    void returnsNullWhenThePartitionKeyIsNotPinnedByEquality() {
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "sk > :s", null, json("{\":s\":{\"S\":\"2020\"}}"), "pk"));
    }

    @Test
    void returnsNullForABeginsWithConditionOnThePartitionKey() {
        // begins_with is a valid sort-key condition but never an equality; treating it as
        // one would pin the leading key to a prefix and wrongly allow a whole partition range.
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "begins_with(pk, :v)", null, json("{\":v\":{\"S\":\"USER_\"}}"), "pk"));
    }

    @Test
    void returnsNullWhenThePartitionKeyEqualityIsUnderAnOr() {
        // A top-level OR means the request is not constrained to a single partition value.
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :a OR pk = :b", null,
                json("{\":a\":{\"S\":\"USER_alice\"},\":b\":{\"S\":\"USER_bob\"}}"), "pk"));
    }

    @Test
    void returnsNullOnUnparseableOrMissingInput() {
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = = :v", null, json("{\":v\":{\"S\":\"x\"}}"), "pk"));
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                null, null, json("{}"), "pk"));
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v", null, null, "pk"));
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v", null, json("{\":other\":{\"S\":\"x\"}}"), "pk"));
        assertNull(DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                "pk = :v", null, json("{\":v\":{\"S\":\"x\"}}"), null));
    }
}
