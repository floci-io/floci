package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LambdaPayloadsTest {

    private static final String PREFIX = "Could not parse request body into json: Could not parse payload into json: ";
    private static final String UNRECOGNIZED =
            "': was expecting (JSON String, Number, Array, Object or token 'null', 'true' or 'false')";

    private static String location(int line, int column) {
        return "[Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: " + line
                + ", column: " + column + "]";
    }

    private static String at(int line, int column) {
        return "\n at " + location(line, column);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static Stream<Arguments> refusedPayloads() {
        return Stream.of(
                Arguments.of(utf8("x"), "Unrecognized token 'x" + UNRECOGNIZED + at(1, 1)),
                Arguments.of(utf8("   "), "No payload content found"),
                Arguments.of(utf8("\n"), "No payload content found"),
                Arguments.of(utf8("{\"a\":1,}"),
                        "Unexpected character ('}' (code 125)): was expecting double-quote to start field name"
                                + at(1, 8)),
                Arguments.of(utf8("{\"a\" 1}"),
                        "Unexpected character ('1' (code 49)): was expecting a colon to separate field name and value"
                                + at(1, 6)),
                Arguments.of(utf8("{"), "Unexpected end-of-input: expected close marker for Object (start marker at "
                        + location(1, 1) + ")" + at(1, 2)),
                Arguments.of(utf8("[1, {\"a\": ["), "Unexpected end-of-input: expected close marker for Array "
                        + "(start marker at " + location(1, 11) + ")" + at(1, 12)),
                Arguments.of(utf8("\n\n  x"), "Unrecognized token 'x" + UNRECOGNIZED + at(3, 3)),
                Arguments.of(new byte[]{(byte) 0xff}, "Invalid UTF-8 start byte 0xff" + at(1, 2)),
                Arguments.of(new byte[]{'"', (byte) 0xc3, 0x28, '"'}, "Invalid UTF-8 middle byte 0x28" + at(1, 4)),
                Arguments.of(utf8("\"\\x\""), "Unrecognized character escape 'x' (code 120)" + at(1, 3)),
                Arguments.of(utf8("{\"a\":\"b"), "Unexpected end-of-input in VALUE_STRING" + at(1, 8)),
                Arguments.of(utf8("{\"\\udc00\":1}"), "Unexpected low surrogate in field name: 0xdc00" + at(1, 9)),
                Arguments.of(utf8("x".repeat(300)), "Unrecognized token '" + "x".repeat(256) + "..." + UNRECOGNIZED
                        + at(1, 1)),
                Arguments.of(utf8("[".repeat(1001) + "]".repeat(1001)), "Document nesting depth (1001) exceeds the "
                        + "maximum allowed (1000, from `StreamReadConstraints.getMaxNestingDepth()`)"),
                Arguments.of(utf8("1".repeat(1001)), "Number value length (1001) exceeds the maximum allowed (1000, "
                        + "from `StreamReadConstraints.getMaxNumberLength()`)"),
                Arguments.of(utf8("{\"" + "k".repeat(131_073) + "\":1}"), "Name length (131073) exceeds the maximum "
                        + "allowed (131072, from `StreamReadConstraints.getMaxNameLength()`)"),
                Arguments.of(utf8("{\"" + "\u00e9".repeat(70_000) + "\":1}"), "Name length (140000) exceeds the "
                        + "maximum allowed (131072, from `StreamReadConstraints.getMaxNameLength()`)"));
    }

    @ParameterizedTest
    @MethodSource("refusedPayloads")
    void aPayloadThatIsNotJsonGetsTheParserMessage(byte[] payload, String message) {
        AwsException error = assertThrows(AwsException.class, () -> LambdaPayloads.requireJson(payload));

        assertEquals("InvalidRequestContentException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(PREFIX + message, error.getMessage());
    }

    static Stream<byte[]> acceptedPayloads() {
        return Stream.of(new byte[0], utf8("{} x"), utf8("{\"a\":1}{\"b\":2}"), utf8("\ufeff{}"),
                utf8("{\"a\":1,\"a\":2}"), utf8("\"str\""), utf8("1e999"), utf8("1".repeat(1000)),
                utf8("[".repeat(1000) + "]".repeat(1000)), utf8("{\"" + "k".repeat(131_072) + "\":1}"),
                utf8("\"\\ud800\""), utf8("[" + "{},".repeat(2_000_000) + "{}]"));
    }

    @ParameterizedTest
    @MethodSource("acceptedPayloads")
    void aPayloadThatStartsWithJsonIsAccepted(byte[] payload) {
        assertDoesNotThrow(() -> LambdaPayloads.requireJson(payload));
    }
}
