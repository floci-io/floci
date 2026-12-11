package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Version 1 of the contract between the {@code cli} backend and the command it runs.
 *
 * <p>Floci writes one JSON object to the command's stdin: the operation, the model id and the
 * caller's Converse body, unchanged. The command answers on stdout with JSON Lines: each line is
 * an object whose only key is a ConverseStream event name ({@code messageStart},
 * {@code contentBlockStart}, {@code contentBlockDelta}, {@code contentBlockStop},
 * {@code messageStop}, {@code metadata}) or {@code error}, and whose value is that event's body as
 * the Bedrock API defines it. This class builds the request and parses and validates each line;
 * {@link CliConverseAssembler} and {@link CliStreamWriter} turn the events into responses.
 */
final class CliProtocol {

    static final int VERSION = 1;

    static final String MESSAGE_START = "messageStart";
    static final String CONTENT_BLOCK_START = "contentBlockStart";
    static final String CONTENT_BLOCK_DELTA = "contentBlockDelta";
    static final String CONTENT_BLOCK_STOP = "contentBlockStop";
    static final String MESSAGE_STOP = "messageStop";
    static final String METADATA = "metadata";
    static final String ERROR = "error";

    private static final Set<String> EVENT_NAMES = Set.of(MESSAGE_START, CONTENT_BLOCK_START,
            CONTENT_BLOCK_DELTA, CONTENT_BLOCK_STOP, MESSAGE_STOP, METADATA, ERROR);

    static final Set<String> STOP_REASONS = Set.of("end_turn", "tool_use", "max_tokens", "stop_sequence",
            "content_filtered", "guardrail_intervened", "malformed_model_output", "malformed_tool_use",
            "model_context_window_exceeded");

    /** HTTP error before the stream starts, and stream exception after it, for each error kind. */
    private static final Map<String, ErrorMapping> ERRORS = Map.of(
            "validation", new ErrorMapping("ValidationException", 400, "validationException"),
            "accessDenied", new ErrorMapping("AccessDeniedException", 403, "modelStreamErrorException"),
            "throttling", new ErrorMapping("ThrottlingException", 429, "throttlingException"),
            "timeout", new ErrorMapping("ModelTimeoutException", 408, "modelStreamErrorException"),
            "unavailable", new ErrorMapping("ServiceUnavailableException", 503, "serviceUnavailableException"),
            "modelError", new ErrorMapping("ModelErrorException", 424, "modelStreamErrorException"),
            "internal", new ErrorMapping("InternalServerException", 500, "internalServerException"));

    private static final ErrorMapping MODEL_ERROR = ERRORS.get("modelError");

    private CliProtocol() {
    }

    record ErrorMapping(String errorCode, int httpStatus, String streamExceptionType) {
    }

    /** One parsed stdout line. {@code body} is the value under the event name. */
    record Event(String name, ObjectNode body) {

        boolean isContent() {
            return CONTENT_BLOCK_START.equals(name) || CONTENT_BLOCK_DELTA.equals(name);
        }
    }

    /** The command broke the protocol; reported as ModelErrorException. */
    static final class ProtocolException extends RuntimeException {

        ProtocolException(String message) {
            super(message);
        }
    }

    static byte[] buildRequest(ObjectMapper mapper, boolean stream, String requestId, String modelId,
            ObjectNode bedrockRequest) {
        ObjectNode root = mapper.createObjectNode();
        root.put("protocolVersion", VERSION);
        root.put("operation", stream ? "ConverseStream" : "Converse");
        root.put("requestId", requestId);
        root.put("modelId", modelId);
        root.set("request", bedrockRequest);
        try {
            return mapper.writeValueAsBytes(root);
        } catch (JacksonException e) {
            throw new AwsException("InternalServerException", "Failed to serialize the cli request.", 500);
        }
    }

    /**
     * Parses and validates one stdout line.
     *
     * @throws ProtocolException when the line is not a known, well-formed event
     */
    static Event parse(ObjectMapper mapper, String line, int lineNumber) {
        JsonNode node;
        try {
            node = mapper.readTree(line);
        } catch (JacksonException e) {
            throw new ProtocolException("cli command output line " + lineNumber + " is not valid JSON.");
        }
        if (node == null || !node.isObject() || node.size() != 1) {
            throw new ProtocolException("cli command output line " + lineNumber
                    + " must be a JSON object with exactly one event key.");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
        Map.Entry<String, JsonNode> field = fields.next();
        String name = field.getKey();
        if (!EVENT_NAMES.contains(name)) {
            throw new ProtocolException("cli command output line " + lineNumber
                    + " has unknown event \"" + name + "\".");
        }
        if (!(field.getValue() instanceof ObjectNode body)) {
            throw new ProtocolException("cli command output line " + lineNumber
                    + ": the value of \"" + name + "\" must be an object.");
        }
        Event event = new Event(name, body);
        validate(event, lineNumber);
        return event;
    }

    static ProtocolException contentAfterStop(int lineNumber) {
        return new ProtocolException("cli command output line " + lineNumber + ": content event after messageStop.");
    }

    static ProtocolException metadataBeforeStop(int lineNumber) {
        return new ProtocolException("cli command output line " + lineNumber + ": metadata must follow messageStop.");
    }

    private static void validate(Event event, int lineNumber) {
        ObjectNode body = event.body();
        switch (event.name()) {
            case CONTENT_BLOCK_START -> {
                blockIndex(body, lineNumber);
                JsonNode toolUse = body.path("start").path("toolUse");
                if (!toolUse.path("toolUseId").isString() || !toolUse.path("name").isString()) {
                    throw new ProtocolException("cli command output line " + lineNumber
                            + ": contentBlockStart needs start.toolUse with toolUseId and name.");
                }
            }
            case CONTENT_BLOCK_DELTA -> {
                blockIndex(body, lineNumber);
                deltaKind(body, lineNumber);
            }
            case CONTENT_BLOCK_STOP -> blockIndex(body, lineNumber);
            case MESSAGE_STOP -> {
                JsonNode stopReason = body.path("stopReason");
                if (!stopReason.isString() || !STOP_REASONS.contains(stopReason.stringValue())) {
                    throw new ProtocolException("cli command output line " + lineNumber
                            + ": messageStop has an unsupported stopReason.");
                }
            }
            default -> {
                // messageStart, metadata and error carry no field the protocol requires.
            }
        }
    }

    /** The block index of a content event; a missing index means block 0. */
    static int blockIndex(ObjectNode body, int lineNumber) {
        JsonNode index = body.get("contentBlockIndex");
        if (index == null || index.isNull()) {
            return 0;
        }
        if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0) {
            throw new ProtocolException("cli command output line " + lineNumber
                    + ": contentBlockIndex must be a non-negative integer.");
        }
        return index.intValue();
    }

    /** Which kind of delta a contentBlockDelta carries: "text", "toolUse" or "reasoningContent". */
    static String deltaKind(ObjectNode body, int lineNumber) {
        JsonNode delta = body.path("delta");
        if (delta.isObject() && delta.size() == 1) {
            if (delta.path("text").isString()) {
                return "text";
            }
            if (delta.path("toolUse").path("input").isString()) {
                return "toolUse";
            }
            JsonNode reasoning = delta.path("reasoningContent");
            if (reasoning.isObject() && (reasoning.path("text").isString()
                    || reasoning.path("signature").isString() || reasoning.path("redactedContent").isString())) {
                return "reasoningContent";
            }
        }
        throw new ProtocolException("cli command output line " + lineNumber
                + ": contentBlockDelta needs delta.text, delta.toolUse.input or delta.reasoningContent.");
    }

    static ErrorMapping errorMapping(String kind) {
        return kind == null ? MODEL_ERROR : ERRORS.getOrDefault(kind, MODEL_ERROR);
    }

    static String errorMessage(ObjectNode errorBody) {
        JsonNode message = errorBody.path("message");
        return message.isString() && !message.stringValue().isBlank()
                ? message.stringValue()
                : "The cli command reported an error.";
    }

    /** The HTTP error for an {@code error} event read before the stream started. */
    static AwsException toAwsException(ObjectNode errorBody) {
        JsonNode kind = errorBody.path("kind");
        ErrorMapping mapping = errorMapping(kind.isString() ? kind.stringValue() : null);
        return new AwsException(mapping.errorCode(), errorMessage(errorBody), mapping.httpStatus());
    }
}
