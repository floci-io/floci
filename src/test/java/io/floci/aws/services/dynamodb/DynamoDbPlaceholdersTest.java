package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbPlaceholdersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void acceptsLettersDigitsAndUnderscores() {
        JsonNode names = MAPPER.readTree("{\"#a\":\"x\",\"#1\":\"y\",\"#_B2\":\"z\"}");
        JsonNode values = MAPPER.readTree("{\":a\":{\"S\":\"\"},\":1\":{\"S\":\"y\"}}");

        assertDoesNotThrow(() -> requireValid(names, values));
        assertDoesNotThrow(() -> requireValid(null, null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {}                  | {}               | ExpressionAttributeNames must not be empty
            {"#a":"x"}          | {}               | ExpressionAttributeValues must not be empty
            {"n":"x"}           | {}               | ExpressionAttributeNames contains invalid key: Syntax error; key: "n"
            {"#":"x"}           | {"v":{"S":"x"}}  | ExpressionAttributeNames contains invalid key: Syntax error; key: "#"
            {"##a":"x"}         | {":v":{"S":"x"}} | ExpressionAttributeNames contains invalid key: Syntax error; key: "##a"
            {"#a-b":"x"}        | {":v":{"S":"x"}} | ExpressionAttributeNames contains invalid key: Syntax error; key: "#a-b"
            {"#a":"x","c":"y","b":"z"} | {":v":{"S":"x"}} | ExpressionAttributeNames contains invalid key: Syntax error; key: "c"
            {"":"x"}            | {":v":{"S":"x"}} | ExpressionAttributeNames contains invalid key: The expression attribute map contains an empty key;
            {"#a":""}           | {"v":{"S":"x"}}  | ExpressionAttributeNames contains invalid value: Empty attribute name for key #a
            {"#a":"x"}          | {"#v":{"S":"x"}} | ExpressionAttributeValues contains invalid key: Syntax error; key: "#v"
            {"#a":"x"}          | {"":{"S":"x"}}   | ExpressionAttributeValues contains invalid key: The expression attribute map contains an empty key;
            """)
    void namesTheFirstFaultOfTheNamesThenOfTheValues(String names, String values, String message) {
        AwsException e = assertThrows(AwsException.class,
                () -> requireValid(MAPPER.readTree(names), MAPPER.readTree(values)));

        assertEquals(message, e.getMessage());
    }

    private static void requireValid(JsonNode names, JsonNode values) {
        DynamoDbPlaceholders.requireValidNames(names);
        DynamoDbPlaceholders.requireValidValueKeys(values);
    }
}
