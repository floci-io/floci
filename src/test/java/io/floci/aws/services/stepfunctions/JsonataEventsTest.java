package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.stepfunctions.JsonataEvaluator.JsonataEvaluationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonataEventsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Instant NOW = Instant.parse("2026-12-07T12:27:41.916Z");
    private static final String DEPTH = "U1001: Stack overflow error: Check for non-terminating recursive function. "
            + "Consider rewriting as tail-recursive";
    private static final String MEMORY = "U1003: Expression evaluation memory limit exceeded: Check for excessive "
            + "memory usage";

    private final JsonataEvaluator evaluator = new JsonataEvaluator(MAPPER);
    private final JsonNode events = MAPPER.readTree("{\"Data\":{\"f\":1.0,\"e\":1e2,\"d\":0.10,"
            + "\"big\":12345678901234567890,\"arr\":[1.0,2],\"s\":\"text\",\"nil\":null},\"Metadata\":{},"
            + "\"SystemMetadata\":{}}");

    private String eval(String expression) {
        return evaluator.evaluateEvents(expression, events, NOW).toString();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{% $events.Data.f %}|1",
            "{% [$events.Data.f] %}|[1]",
            "{% $events.Data.e %}|100",
            "{% $events.Data.big %}|12345678901234567890",
            "{% 1.0 %}|1",
            "{% 1e15 %}|1000000000000000",
            "{% 1e20 %}|1.0E20",
            "{% 1e-7 %}|1.0E-7",
            "{% -0 %}|0",
            "{% 1/0 %}|\"Infinity\"",
            "{% $string($events.Data) %}|\"{\\\"f\\\":1,\\\"e\\\":100,\\\"d\\\":0.1,\\\"big\\\":12345678901234567890,"
                    + "\\\"arr\\\":[1,2],\\\"s\\\":\\\"text\\\",\\\"nil\\\":null}\"",
    })
    void evaluateEvents_numbersAreWrittenAsAwsWritesThem(String expression, String expected) {
        assertEquals(expected, eval(expression));
    }

    @Test
    void evaluateEvents_anObjectTheExpressionLeavesAloneKeepsItsNumberForms() {
        assertEquals("{\"f\":1.0,\"e\":100.0,\"d\":0.1,\"big\":12345678901234567890,\"arr\":[1.0,2],"
                + "\"s\":\"text\",\"nil\":null}", eval("{% $events.Data %}"));
        assertEquals("[1.0,2]", eval("{% $events.Data.arr %}"));
        assertEquals("{\"x\":{\"f\":1.0,\"e\":100.0,\"d\":0.1,\"big\":12345678901234567890,\"arr\":[1.0,2],"
                + "\"s\":\"text\",\"nil\":null}}", eval("{% {'x': $events.Data} %}"));
    }

    @Test
    void evaluateEvents_anIntegerBeyondALongIsABigInteger() {
        assertEquals("[12345678901234567890]", eval("{% [$events.Data.big] %}"));
        assertEquals("\"number\"", eval("{% $type($events.Data.big) %}"));
    }

    @Test
    void evaluateEvents_undefinedIsMissingAndNullIsNull() {
        assertTrue(evaluator.evaluateEvents("{% $events.Data.nope %}", events, NOW).isMissingNode());
        assertTrue(evaluator.evaluateEvents("{% $events.Data.nil %}", events, NOW).isNull());
        assertTrue(evaluator.evaluateEvents("{% null %}", events, NOW).isNull());
        assertTrue(evaluator.evaluateEvents("{% $ %}", events, NOW).isMissingNode());
        assertTrue(evaluator.evaluateEvents("{% $$ %}", events, NOW).isMissingNode());
    }

    @Test
    void evaluateEvents_nowAndMillisAreTheInstantGiven() {
        assertEquals("\"2026-12-07T12:27:41.916Z\"", eval("{% $now() %}"));
        assertEquals(String.valueOf(NOW.toEpochMilli()), eval("{% $millis() %}"));
        assertEquals("\"2026\"", eval("{% $now('[Y0001]') %}"));
    }

    @Test
    void evaluateEvents_nowHasTheFormatOfTheLibrary() {
        String library = evaluator.evaluate("{% $now() %}", MAPPER.createObjectNode()).stringValue(null);

        assertEquals(library.length(), eval("{% $now() %}").length() - 2);
        assertTrue(library.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
    }

    @Test
    void evaluateEvents_evalIsRefused() {
        JsonataEvaluationException e = assertThrows(JsonataEvaluationException.class, () -> eval("{% $eval('1') %}"));

        assertTrue(e.getMessage().startsWith("T1006"), e.getMessage());
    }

    @Test
    void evaluateEvents_thrownErrorCarriesItsCodeAndMessage() {
        JsonataEvaluationException e = assertThrows(JsonataEvaluationException.class,
                () -> eval("{% $error('boom') %}"));

        assertEquals("D3137: boom", e.getMessage());
    }

    @Test
    void evaluateEvents_theStepFunctionsFunctionsAreBound() {
        assertEquals("0.7275636800328681", eval("{% $random(42) %}"));
        assertEquals("[1,2,3]", eval("{% $range(1, 3, 1) %}"));
    }

    @Test
    void evaluateEvents_nonTerminatingRecursionThatIsNotATailCall_failsOnTheDepthBound() {
        JsonataEvaluationException e = assertThrows(JsonataEvaluationException.class,
                () -> eval("{% ($f := function($n) { 1 + $f($n + 1) }; $f(1)) %}"));

        assertEquals(DEPTH, e.getMessage());
    }

    @Test
    void evaluateEvents_aHugeRange_failsOnTheMemoryBound() {
        JsonataEvaluationException e = assertThrows(JsonataEvaluationException.class,
                () -> eval("{% $range(1, 20000000, 1) %}"));

        assertEquals(MEMORY, e.getMessage());
    }

    @Test
    @Timeout(30)
    void evaluateEvents_endlessTailRecursion_failsOnTheTimeBoundWithTheMemoryMessage() {
        JsonataEvaluator shortlyBounded = new JsonataEvaluator(MAPPER, JsonataEvaluator.EVALUATION_TIMEOUT_MILLIS,
                250, JsonataEvaluator.MAX_EVALUATION_DEPTH);

        JsonataEvaluationException e = assertThrows(JsonataEvaluationException.class, () -> shortlyBounded
                .evaluateEvents("{% ($f := function($n) { $f($n + 1) }; $f(1)) %}", events, NOW));

        assertEquals(MEMORY, e.getMessage());
    }

    @Test
    void syntaxError_isEmptyForAnExpressionThatParses() {
        assertTrue(JsonataEvaluator.syntaxError("{% $events.Data.f %}").isEmpty());
        assertTrue(JsonataEvaluator.syntaxError("{% $foo() %}").isEmpty());
    }

    @Test
    void syntaxError_isTheMessageOfTheLibrary() {
        assertEquals("Unexpected end of expression", JsonataEvaluator.syntaxError("{% 1 + %}").orElseThrow());
        assertFalse(JsonataEvaluator.syntaxError("{% 1 %} {% 2 %}").isEmpty());
        assertFalse(JsonataEvaluator.syntaxError("{% %}").orElseThrow().isEmpty());
    }

    @Test
    void syntaxError_aParserThatOverflowsTheStackIsASyntaxError() {
        String nested = "{% " + "(".repeat(200_000) + "1" + ")".repeat(200_000) + " %}";

        assertFalse(JsonataEvaluator.syntaxError(nested).orElseThrow().isEmpty());
    }
}
