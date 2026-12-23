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
    private static final List<String> JSON_TARGETS = List.of(LAMBDA,
            "arn:aws:states:us-east-1:000000000000:stateMachine:m",
            "arn:aws:events:us-east-1:000000000000:event-bus/default",
            "arn:aws:ecs:us-east-1:000000000000:cluster/c");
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
        assertDoesNotThrow(() -> TemplatedTargetInput.requireValid(LAMBDA, input));
    }

    @Test
    void onlyTheTargetsThatTakeJsonAreChecked() {
        for (String arn : JSON_TARGETS) {
            assertThrows(AwsException.class, () -> TemplatedTargetInput.requireValid(arn, "x"), arn);
            assertDoesNotThrow(() -> TemplatedTargetInput.requireValid(arn, null), arn);
        }
        for (String arn : TEXT_TARGETS) {
            assertDoesNotThrow(() -> TemplatedTargetInput.requireValid(arn, "x"), arn);
        }
    }

    private static void assertRefused(String message, String arn, String input) {
        AwsException refused = assertThrows(AwsException.class, () -> TemplatedTargetInput.requireValid(arn, input));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }
}
