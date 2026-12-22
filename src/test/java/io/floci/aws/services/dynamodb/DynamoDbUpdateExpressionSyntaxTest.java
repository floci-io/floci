package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbUpdateExpressionSyntaxTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OUT_OF_RANGE =
            "Invalid UpdateExpression: List index is not within the allowable range; index: ";

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SET l[2147483648] = :x                              | [2147483648]
            SET l[2147483648] = :undef                          | [2147483648]
            REMOVE a.b[2147483648]                              | [2147483648]
            SET z = l[2147483648]                               | [2147483648]
            SET z = foo(l[2147483648], :x)                      | [2147483648]
            ADD l[123456789012345678901234567890] :x            | [123456789012345678901234567890]
            """)
    void refusesAListIndexAboveTheRange(String expression, String index) {
        assertEquals(OUT_OF_RANGE + index, refusal(expression));
    }

    @Test
    void namesAnEarlierUndefinedNameBeforeTheIndex() {
        assertEquals("Invalid UpdateExpression: An expression attribute name used in the document path is not"
                + " defined; attribute name: #u", refusal("SET #u = :x, l[2147483648] = :x"));
    }

    @Test
    void acceptsTheLargestListIndex() {
        assertDoesNotThrow(() -> check("SET l[2147483647] = :x"));
    }

    private static String refusal(String expression) {
        return assertThrows(AwsException.class, () -> check(expression)).getMessage();
    }

    private static void check(String expression) {
        DynamoDbUpdateExpressionSyntax.check(expression, null, MAPPER.readTree("""
                {":x":{"S":"X"}}"""));
    }
}
