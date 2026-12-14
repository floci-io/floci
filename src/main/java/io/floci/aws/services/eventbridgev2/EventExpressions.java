package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Delivery.DeliveryFailureException;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Delivery.Failure;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import io.floci.aws.services.stepfunctions.JsonataEvaluator.JsonataEvaluationException;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Optional;

/**
 * The JSONata a target parameter or a transformer may hold: one expression in {@code {% %}} evaluated with
 * {@code $events} bound, or a literal.
 */
final class EventExpressions {

    static final String NO_RESULT = "The JSONata expression evaluated successfully but produced no result. "
            + "Check that it addresses fields this event carries.";

    private static final String EVALUATION_FAILED = "JSONata expression evaluation failed. ";
    private static final String PARAMETER_FAILED = "JSONata target parameter expression evaluation failed: ";

    private final JsonataEvaluator evaluator;

    EventExpressions(JsonataEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    static boolean isExpression(String value) {
        return value != null && value.length() >= 4 && value.startsWith("{%") && value.endsWith("%}");
    }

    /** Refuses a value that is meant as an expression but is not one AWS accepts. A literal and null pass. */
    static void requireValid(String value, String name) {
        if (value == null) {
            return;
        }
        String stripped = value.strip();
        if (!isExpression(stripped)) {
            return;
        }
        if (!stripped.equals(value) || JsonataEvaluator.syntaxError(stripped).isPresent()) {
            throw EventBridgeV2Service.invalidInput(name + " is not a valid JSONata expression. It must be wrapped in "
                    + "{% %} delimiters with no surrounding whitespace and parse as JSONata.");
        }
    }

    /** The parameter's text, null when an expression has no value. */
    String parameter(String value, JsonNode events, Instant now) {
        if (!isExpression(value)) {
            return value;
        }
        JsonNode result;
        try {
            result = evaluator.evaluateEvents(value, events, now);
        } catch (JsonataEvaluationException e) {
            Optional<String> syntaxError = JsonataEvaluator.syntaxError(value);
            throw parameterFailure(syntaxError.isPresent() ? "Invalid JSONata syntax: " + syntaxError.get()
                    : EVALUATION_FAILED + e.getMessage());
        }
        if (result.isMissingNode() || result.isNull()) {
            return null;
        }
        if (!result.isString()) {
            throw parameterFailure("expression must evaluate to a string, got: " + typeName(result));
        }
        return result.stringValue(null);
    }

    /** What the expression gives for the events, which fails the batch with {@code failurePrefix} before its reason. */
    JsonNode evaluate(String expression, JsonNode events, Instant now, String failurePrefix) {
        try {
            return evaluator.evaluateEvents(expression, events, now);
        } catch (JsonataEvaluationException e) {
            throw new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION",
                    failurePrefix + EVALUATION_FAILED + e.getMessage(), null));
        }
    }

    /** The text to deliver in place of an event. */
    String transform(String expression, JsonNode event, Instant now) {
        JsonNode result;
        try {
            result = evaluator.evaluateEvents(expression, event, now);
        } catch (JsonataEvaluationException e) {
            throw transformationFailure(EVALUATION_FAILED + e.getMessage());
        }
        if (result.isMissingNode() || result.isNull()) {
            throw transformationFailure(NO_RESULT);
        }
        return result.isString() ? result.stringValue(null) : result.toString();
    }

    private static String typeName(JsonNode result) {
        if (result.isIntegralNumber()) {
            return JsonNodes.canConvertToLong(result) ? "Long" : "BigInteger";
        }
        if (result.isNumber()) {
            return "Double";
        }
        if (result.isBoolean()) {
            return "Boolean";
        }
        return result.isObject() ? "LinkedHashMap" : "JArray";
    }

    private static DeliveryFailureException parameterFailure(String message) {
        return new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION", PARAMETER_FAILED + message, null));
    }

    private static DeliveryFailureException transformationFailure(String message) {
        return new DeliveryFailureException(new Failure("INPUT_TRANSFORMATION_FAILURE", message, null));
    }
}
