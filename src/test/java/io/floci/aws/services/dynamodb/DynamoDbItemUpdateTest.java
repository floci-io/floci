package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbItemUpdateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String INVALID_PATH =
            "The document path provided in the update expression is invalid for update";
    private static final String VALUES = """
            {":x":{"S":"X"},":y":{"S":"Y"},":z":{"S":"Z"},":n":{"N":"1"},":s":{"SS":["a"]}}""";

    // Items are written as plain JSON. {"$ss":[...]} is a string set.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            REMOVE l[0] SET z = l[0]                      | {"l":["a","b"]}             | {"l":["b"],"z":"a"}
            ADD num :n SET z = num                        | {"num":5}                   | {"num":6,"z":5}
            REMOVE l[0] SET l[1] = :x                     | {"l":["a","b","c"]}         | {"l":["X","c"]}
            SET l[7]=:x, l[5]=:y REMOVE l[1], l[3]        | {"l":["a","b","c","d","e"]} | {"l":["a","c","e","Y","X"]}
            SET l[9] = :x ADD l[8] :n                     | {"l":["a"]}                 | {"l":["a",1,"X"]}
            SET ll[0][9]=:x, ll[0][8]=:y, ll[9]=:z        | {"ll":[["a"]]}              | {"ll":[["a","Y","X"],"Z"]}
            ADD nl[9] :n SET nl[8]=:x                     | {"nl":["a"]}                | {"nl":["a","X",1]}
            DELETE ss :s                                  | {"ss":{"$ss":["a"]}}        | {}
            DELETE sl[0] :s SET sl[1]=:x                  | {"sl":[{"$ss":["a"]},"b"]}  | {"sl":["X"]}
            SET z = m, m.k = :x                           | {"m":{"k":"old"}}           | {"m":{"k":"X"},"z":{"k":"old"}}
            REMOVE lm[1] SET lm[0].x = :x                 | {"lm":[{"x":"a"},{"x":"b"}]} | {"lm":[{"x":"X"}]}
            REMOVE m.nope, l[9] DELETE m.none :s          | {"m":{},"l":["a"]}          | {"m":{},"l":["a"]}
            SET l[9] = :x, m.k = :y                       | {"m":{},"l":["a"]}          | {"m":{"k":"Y"},"l":["a","X"]}
            REMOVE l [ 0 ]                                | {"l":["a","b"]}             | {"l":["b"]}
            ADD mp . c :n                                 | {"mp":{}}                   | {"mp":{"c":1}}
            """)
    void appliesEveryActionToTheItemAsItWas(String expression, String before, String expected) {
        ObjectNode item = item(before);

        apply(item, expression, true);

        assertEquals(item(expected), item);
    }

    @ParameterizedTest
    @ValueSource(strings = {"word.child", "nope.a", "nope[0]", "tags[9].a", "mp[0]", "tags.k"})
    void anInvalidParentIsRefusedForEveryAction(String path) {
        for (String expression : List.of("SET " + path + " = :x", "REMOVE " + path, "ADD " + path + " :n",
                "DELETE " + path + " :s")) {
            refused(expression, true, INVALID_PATH);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET nope.a = missing, z = mp + :n   | An operand in the update expression has an incorrect data type
            SET z = missing REMOVE nope.a       | The provided expression refers to an attribute that does not exist in the item
            REMOVE nope.a SET z = missing       | The provided expression refers to an attribute that does not exist in the item
            SET z = if_not_exists(word, missing) | The provided expression refers to an attribute that does not exist in the item
            SET nope.a = missing                | The document path provided in the update expression is invalid for update
            ADD word :n REMOVE nope.a           | The document path provided in the update expression is invalid for update
            ADD word :n                         | An operand in the update expression has an incorrect data type
            """)
    void namesTheSetOperandThenThePathThenTheAddOrDeleteFault(String expression, String message) {
        refused(expression, true, message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REMOVE nope.a", "DELETE nope[0] :s", "REMOVE nope.a DELETE mp[0] :s"})
    void anInvalidPathDoesNothingWhenAKeyWithNoItemOnlyGetsRemoveAndDelete(String expression) {
        ObjectNode item = item("{}");

        apply(item, expression, false);

        assertEquals(item("{}"), item);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REMOVE nope.a SET z = :x", "REMOVE nope.a ADD z :n", "SET nope.a = :x"})
    void anInvalidPathIsRefusedForAKeyWithNoItemBesideSetOrAdd(String expression) {
        refused(expression, false, INVALID_PATH);
    }

    private static void refused(String expression, boolean itemExisted, String message) {
        String stored = """
                {"word":"w","tags":["a"],"mp":{}}""";
        ObjectNode item = item(stored);

        AwsException refusal = assertThrows(AwsException.class, () -> apply(item, expression, itemExisted));

        assertEquals(message, refusal.getMessage(), expression);
        assertEquals(item(stored), item, expression);
    }

    private static void apply(ObjectNode item, String expression, boolean itemExisted) {
        DynamoDbItemUpdate.apply(item, expression, null, MAPPER.readTree(VALUES), itemExisted);
    }

    private static ObjectNode item(String plain) {
        ObjectNode item = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : MAPPER.readTree(plain).properties()) {
            item.set(entry.getKey(), attributeValue(entry.getValue()));
        }
        return item;
    }

    private static ObjectNode attributeValue(JsonNode plain) {
        ObjectNode value = MAPPER.createObjectNode();
        if (plain.isNumber()) {
            value.put("N", plain.asString());
        } else if (plain.isString()) {
            value.put("S", plain.asString());
        } else if (plain.isArray()) {
            ArrayNode list = value.putArray("L");
            plain.forEach(element -> list.add(attributeValue(element)));
        } else if (plain.has("$ss")) {
            value.set("SS", plain.get("$ss"));
        } else {
            value.set("M", item(plain.toString()));
        }
        return value;
    }
}
