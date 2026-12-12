package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventExpressionsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Instant NOW = Instant.parse("2026-12-07T12:27:41.916Z");
    private static final String INVALID = " is not a valid JSONata expression. It must be wrapped in {% %} delimiters "
            + "with no surrounding whitespace and parse as JSONata.";

    private final EventExpressions expressions = new EventExpressions(new JsonataEvaluator(MAPPER));
    private final JsonNode event = json("{\"Data\":{\"detail-type\":\"Order Placed\",\"n\":7,\"f\":1.0,"
            + "\"big\":12345678901234567890,\"tags\":[\"a\",\"b\"],\"o\":{\"k\":1}},\"Metadata\":{},"
            + "\"SystemMetadata\":{\"EventGroupId\":\"g1\"}}");

    @ParameterizedTest
    @ValueSource(strings = {"{% x %}", "{%x%}", "{%%}", "{% %}"})
    void isExpression_startsWithAndEndsWithTheDelimiters(String value) {
        assertTrue(EventExpressions.isExpression(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a{% x %}", "{% 1", "1 %}", "{%}", " {% x %}", "{% x %} ", "", "literal"})
    void isExpression_anythingElseIsALiteral(String value) {
        assertFalse(EventExpressions.isExpression(value));
    }

    @Test
    void isExpression_nullIsALiteral() {
        assertFalse(EventExpressions.isExpression(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"literal", "a{% x %}", "{% 1", "1 %}", "{%}", "{% $foo() %}", "{% $events.Data.n %}"})
    void requireValid_literalsAndParsingExpressionsPass(String value) {
        EventExpressions.requireValid(value, "SqsParameters.MessageGroupId");
    }

    @Test
    void requireValid_nullPasses() {
        EventExpressions.requireValid(null, "SqsParameters.MessageGroupId");
    }

    @ParameterizedTest
    @ValueSource(strings = {" {% x %}", "{% x %} ", "\n{% x %}", "{% %}", "{%   %}", "{% 1 + %}", "{% 1 %} {% 2 %}"})
    void requireValid_whitespaceBlankOrSyntaxError_isRefusedWithAwsWording(String value) {
        AwsException e = assertThrows(AwsException.class,
                () -> EventExpressions.requireValid(value, "SqsParameters.MessageGroupId"));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("SqsParameters.MessageGroupId" + INVALID, e.getMessage());
    }

    @Test
    void parameter_literalIsAsGiven() {
        assertEquals("literal", expressions.parameter("literal", event, NOW));
    }

    @Test
    void parameter_stringResultIsTheText() {
        assertEquals("g1", expressions.parameter("{% $events.SystemMetadata.EventGroupId %}", event, NOW));
        assertEquals("Order Placed", expressions.parameter("{% $events.Data.`detail-type` %}", event, NOW));
        assertEquals("k_7", expressions.parameter("{% 'k_' & $events.Data.n %}", event, NOW));
    }

    @Test
    void parameter_undefinedAndNullHaveNoValue() {
        assertNull(expressions.parameter("{% $events.Data.missing %}", event, NOW));
        assertNull(expressions.parameter("{% null %}", event, NOW));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{% $events.Data.n %}|Long",
            "{% $events.Data.f %}|Long",
            "{% 1.5 %}|Double",
            "{% 1/0 %}|Double",
            "{% $events.Data.big %}|BigInteger",
            "{% true %}|Boolean",
            "{% {'a': 1} %}|LinkedHashMap",
            "{% [1, 2] %}|JArray",
            "{% $events.Data.tags %}|JArray",
    })
    void parameter_resultThatIsNotAString_failsTheDeliveryNamingItsType(String expression, String type) {
        EventBridgeV2Delivery.DeliveryFailureException e = assertThrows(
                EventBridgeV2Delivery.DeliveryFailureException.class,
                () -> expressions.parameter(expression, event, NOW));

        assertEquals(new EventBridgeV2Delivery.Failure("CUSTOMER_VALIDATION", "JSONata target parameter expression "
                + "evaluation failed: expression must evaluate to a string, got: " + type, null), e.failure());
    }

    @Test
    void parameter_thrownEvaluation_failsTheDeliveryWithTheCode() {
        EventBridgeV2Delivery.DeliveryFailureException e = assertThrows(
                EventBridgeV2Delivery.DeliveryFailureException.class,
                () -> expressions.parameter("{% $error('boom') %}", event, NOW));

        assertEquals("JSONata target parameter expression evaluation failed: JSONata expression evaluation failed. "
                + "D3137: boom", e.failure().errorMessage());
    }

    @Test
    void parameter_syntaxError_failsTheDeliveryNamingTheError() {
        EventBridgeV2Delivery.DeliveryFailureException e = assertThrows(
                EventBridgeV2Delivery.DeliveryFailureException.class,
                () -> expressions.parameter("{% ( %}", event, NOW));

        assertEquals(new EventBridgeV2Delivery.Failure("CUSTOMER_VALIDATION", "JSONata target parameter expression "
                + "evaluation failed: Invalid JSONata syntax: Expected \")\" before end of expression", null),
                e.failure());
    }

    @Test
    void transform_stringIsDeliveredAsIsAndAnythingElseAsJson() {
        assertEquals("hi 7", expressions.transform("{% 'hi ' & $events.Data.n %}", event, NOW));
        assertEquals("{\"a\":7}", expressions.transform("{% {'a': $events.Data.n} %}", event, NOW));
        assertEquals("7", expressions.transform("{% $events.Data.n %}", event, NOW));
        assertEquals("[1,2]", expressions.transform("{% [1, 2] %}", event, NOW));
        assertEquals("true", expressions.transform("{% true %}", event, NOW));
        assertEquals("\"Infinity\"", expressions.transform("{% 1/0 %}", event, NOW));
    }

    @Test
    void transform_undefinedAndNull_failTheTransformation() {
        for (String expression : new String[] {"{% $events.Data.missing %}", "{% null %}"}) {
            EventBridgeV2Delivery.DeliveryFailureException e = assertThrows(
                    EventBridgeV2Delivery.DeliveryFailureException.class,
                    () -> expressions.transform(expression, event, NOW));

            assertEquals(new EventBridgeV2Delivery.Failure("INPUT_TRANSFORMATION_FAILURE",
                    "The JSONata expression evaluated successfully but produced no result. Check that it addresses "
                            + "fields this event carries.", null), e.failure());
        }
    }

    @Test
    void transform_thrownEvaluation_failsTheTransformationWithTheCode() {
        EventBridgeV2Delivery.DeliveryFailureException e = assertThrows(
                EventBridgeV2Delivery.DeliveryFailureException.class,
                () -> expressions.transform("{% $error('boom') %}", event, NOW));

        assertEquals(new EventBridgeV2Delivery.Failure("INPUT_TRANSFORMATION_FAILURE",
                "JSONata expression evaluation failed. D3137: boom", null), e.failure());
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }
}
