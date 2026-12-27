package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TemplatedTargetInputTest {

    private static final String LAMBDA = "arn:aws:lambda:us-east-1:000000000000:function:f";
    private static final String ECS = "arn:aws:ecs:us-east-1:000000000000:cluster/c";
    private static final List<String> JSON_TARGETS = List.of(LAMBDA,
            "arn:aws:states:us-east-1:000000000000:stateMachine:m",
            "arn:aws:events:us-east-1:000000000000:event-bus/default",
            ECS);
    private static final List<String> TEXT_TARGETS = List.of("arn:aws:sqs:us-east-1:000000000000:q",
            "arn:aws:sns:us-east-1:000000000000:t", "arn:aws:kinesis:us-east-1:000000000000:stream/s");

    static Stream<Arguments> syntaxErrors() {
        return Stream.of(
                Arguments.of("x", 1, 1), Arguments.of("{a", 1, 2), Arguments.of("{\"a\":1,}", 1, 8),
                Arguments.of("{", 1, 2), Arguments.of("\"abc", 1, 5), Arguments.of("{} x", 1, 4),
                Arguments.of("{} {", 1, 5), Arguments.of("{}  \n x", 2, 2), Arguments.of("\n\n  x", 3, 3),
                Arguments.of("NaN", 1, 4), Arguments.of("01", 1, 2), Arguments.of("tru", 1, 1),
                Arguments.of("[\"\ud83d\ude00\",x]", 1, 7), Arguments.of("\"\\x\"", 1, 3),
                Arguments.of("\"a\" \"\\x\"", 1, 7), Arguments.of("null x", 1, 6),
                Arguments.of("{\"a\":<aws.scheduler.attempt-number>}", 1, 6));
    }

    @ParameterizedTest
    @MethodSource("syntaxErrors")
    void aSyntaxErrorNamesItsPlace(String input, int line, int column) {
        assertRefused("JSON syntax error in input for the target: [Source: REDACTED "
                + "(`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: " + line + ", column: " + column
                + "]", LAMBDA, input);
    }

    static Stream<String> pastALimit() {
        return Stream.of("null", "[".repeat(1001) + "]".repeat(1001), "1".repeat(1001), "{} " + "1".repeat(1001),
                "{\"" + "k".repeat(50_001) + "\":1}");
    }

    @ParameterizedTest
    @MethodSource("pastALimit")
    void nullAndAnInputPastALimitAreNotJsonText(String input) {
        assertRefused("Input for the target is not a valid JSON text.", LAMBDA, input);
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "\n", "{}", "[1]", "1", "\"s\"", "1e999", "{} {}", "{} 1", "1 2", " null ", "null {}",
            "{\"a\":1,\"a\":2}", "{\"a\":null}"})
    void anyNumberOfJsonValuesIsAccepted(String input) {
        assertDoesNotThrow(() -> TemplatedTargetInput.requireJson(LAMBDA, input));
    }

    static Stream<Arguments> notATaskOverride() {
        return Stream.of(
                Arguments.of("1", ", column: 1"), Arguments.of("\"s\"", ", column: 1"), Arguments.of("[]", ", column: 1"),
                Arguments.of(" \n ", ""),
                Arguments.of("{\"a\":1}", ", column: 7"), Arguments.of("{\"a\":\"long\"}", ", column: 7"),
                Arguments.of("{\"a\":true}", ", column: 10"), Arguments.of("{\"a\":[]}", ", column: 7"),
                Arguments.of("{\"Cpu\":\"1\"}", ", column: 9"),
                Arguments.of("{\"cpu\":[],\"a\":1}", ", column: 8"), Arguments.of("{\"cpu\":{}}", ", column: 8"),
                Arguments.of("{\"containerOverrides\":{}}", ", column: 23"),
                Arguments.of("{\"containerOverrides\":\"\"}", ", column: 23"),
                Arguments.of("{\"containerOverrides\":[1]}", ", column: 24"),
                Arguments.of("{\"containerOverrides\":[{\"name\":\"a\",\"x\":1}]}", ", column: 41"),
                Arguments.of("{\"containerOverrides\":[{\"command\":[\"a\",[]]}]}", ", column: 40"),
                Arguments.of("{\"ephemeralStorage\":{\"x\":1}}", ", column: 27"),
                Arguments.of("{\"containerOverrides\":[{\"cpu\":true}]}", ", column: 31"),
                Arguments.of("{\"containerOverrides\":[{\"cpu\":\"1.5\"}]}", ", column: 31"),
                Arguments.of("{\"containerOverrides\":[{\"cpu\":\"2147483648\"}]}", ", column: 31"),
                Arguments.of("{\"containerOverrides\":[{\"cpu\":2147483648}]}", ", column: 41"),
                Arguments.of("{\"containerOverrides\":[{\"cpu\":1e20}]}", ", column: 35"));
    }

    @ParameterizedTest
    @MethodSource("notATaskOverride")
    void anEcsInputThatIsNoTaskOverrideNamesThePlace(String input, String column) {
        assertRefused("Unable to convert target input to TaskOverride, JSON syntax error in input: [Source: REDACTED "
                + "(`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1" + column + "]", ECS, input);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"cpu\":1}", "{\"cpu\":true}", "{\"cpu\":null}", "{} {\"a\":1}", "{\"cpu\":\"1\"} []",
            "{\"containerOverrides\":[null]}", "{\"containerOverrides\":[{\"cpu\":1.5}]}",
            "{\"containerOverrides\":[{\"cpu\":\"\"},{\"cpu\":\" 1 \"},{\"cpu\":\"null\"},{\"cpu\":\"+1\"}]}",
            "{\"containerOverrides\":[{\"command\":[\"a\",1,null]}]}",
            "{\"containerOverrides\":[{\"environment\":[{\"name\":\"a\",\"value\":1}]}]}",
            "{\"containerOverrides\":[{\"resourceRequirements\":[{\"type\":\"other\"}]}]}"})
    void anEcsInputTakesWhatConvertsToATaskOverride(String input) {
        assertDoesNotThrow(() -> requireValid(ECS, input));
    }

    @Test
    void anEcsInputIsReadAsJsonBeforeItIsConverted() {
        assertRefused("JSON syntax error in input for the target: [Source: REDACTED "
                + "(`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 12]", ECS,
                "{\"a\":1,\"b\":x}");
        assertRefused("Input for the target is not a valid JSON text.", ECS, "null");
    }

    @ParameterizedTest
    @ValueSource(strings = {" null", "null ", "null {}"})
    void anEcsInputWhoseFirstValueIsNullIsAnInternalError(String input) {
        AwsException refused = assertThrows(AwsException.class, () -> requireValid(ECS, input));
        assertEquals("InternalServerException", refused.getErrorCode());
        assertEquals(500, refused.getHttpStatus());
        assertEquals("Unexpected error occurred while processing the request. Please try again.", refused.getMessage());
    }

    @Test
    void onlyTheTargetsThatTakeJsonAreChecked() {
        for (String arn : JSON_TARGETS) {
            assertThrows(AwsException.class, () -> TemplatedTargetInput.requireJson(arn, "x"), arn);
            assertDoesNotThrow(() -> TemplatedTargetInput.requireJson(arn, null), arn);
        }
        for (String arn : TEXT_TARGETS) {
            assertDoesNotThrow(() -> TemplatedTargetInput.requireJson(arn, "x"), arn);
        }
    }

    private static void requireValid(String arn, String input) {
        TemplatedTargetInput.requireJson(arn, input);
        TemplatedTargetInput.requireTaskOverride(arn, input);
    }

    private static void assertRefused(String message, String arn, String input) {
        AwsException refused = assertThrows(AwsException.class, () -> requireValid(arn, input));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }
}
