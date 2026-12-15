package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AslExecutorIntrinsicEscapesTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AslExecutor executor;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        executor = AslExecutorFixture.builder()
                .objectMapper(mapper)
                .customResourceLiveness(null)
                .build();
    }

    @Test
    void escapedApostropheDoesNotEndTheFormatLiteral() throws Exception {
        JsonNode input = mapper.readTree("{\"firstName\":\"Ann\",\"lastName\":\"Lee\"}");

        JsonNode result = executor.resolvePath(
                "States.Format('Welcome to {} {}\\'s playlist.', $.firstName, $.lastName)", input);

        assertEquals("Welcome to Ann Lee's playlist.", result.asString());
    }

    @Test
    void escapedBracesAreLiteralTextNotPlaceholders() throws Exception {
        JsonNode input = mapper.readTree("{\"name\":\"Ann\"}");

        assertEquals("{ Ann }", executor.resolvePath(
                "States.Format('\\{ {} \\}', $.name)", input).asString());
        assertEquals("{} Ann", executor.resolvePath(
                "States.Format('\\{\\} {}', $.name)", input).asString());
    }

    @Test
    void escapedApostropheAndBackslashWorkInOtherIntrinsics() {
        JsonNode result = executor.resolvePath("States.Array('it\\'s', 'C:\\\\', 'x')",
                mapper.createObjectNode());

        assertEquals(3, result.size());
        assertEquals("it's", result.get(0).asString());
        assertEquals("C:\\", result.get(1).asString());
        assertEquals("x", result.get(2).asString());
    }

    @Test
    void escapedDoubleQuoteStaysInsideDoubleQuotedArgument() {
        JsonNode result = executor.resolvePath("States.Array(\"a\\\"b,c\", \"C:\\\\\", \"a\\q\", 'x')",
                mapper.createObjectNode());

        assertEquals(4, result.size());
        assertEquals("a\"b,c", result.get(0).asString());
        assertEquals("C:\\", result.get(1).asString());
        assertEquals("a\\q", result.get(2).asString());
        assertEquals("x", result.get(3).asString());
    }

    @Test
    void pathValuesAreNotDecodedAsIntrinsicLiterals() throws Exception {
        JsonNode input = mapper.readTree("{\"value\":\"\\\\{\\\\}\\\\'\"}");

        assertEquals("\\{\\}\\'", executor.resolvePath("States.Array($.value)", input).get(0).asString());
    }

    @Test
    void unreservedBackslashSequenceKeepsItsExistingMeaning() throws Exception {
        JsonNode input = mapper.readTree("{\"name\":\"Ann\"}");

        assertEquals("a\\q", executor.resolvePath("States.Array('a\\q')", input).get(0).asString());
        assertEquals("\\q Ann", executor.resolvePath("States.Format('\\q {}', $.name)", input).asString());
    }
}
