package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Applies a Converse or ConverseStream request's {@code guardrailConfig}: the input before the model runs, the answer
 * after. The rules are documented in {@code docs/services/bedrock-runtime.md}.
 */
final class ConverseGuardrail {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String INTERVENED = "GUARDRAIL_INTERVENED";
    private static final String STOP_REASON = "guardrail_intervened";
    private static final String GUARD_CONTENT = "guardContent";
    private static final String TEXT = "text";
    private static final String CONTENT_BLOCK_INDEX = "contentBlockIndex";

    private final ApplyGuardrailService guardrails;
    private final String region;
    private final ObjectMapper mapper;
    private final String identifier;
    private final String version;
    private final String outputScope;
    private final boolean traced;
    private final ObjectNode guardrailTrace = JSON.objectNode();

    ConverseGuardrail(ApplyGuardrailService guardrails, String region, ObjectMapper mapper, JsonNode request) {
        this.guardrails = guardrails;
        this.region = region;
        this.mapper = mapper;
        JsonNode config = request.path("guardrailConfig");
        this.identifier = config.path("guardrailIdentifier").stringValue(null);
        this.version = config.path("guardrailVersion").stringValue(null);
        String trace = config.path("trace").stringValue("disabled");
        this.outputScope = "enabled_full".equals(trace) ? "FULL" : "INTERVENTIONS";
        this.traced = "enabled".equals(trace) || "enabled_full".equals(trace);
    }

    /** Whether {@code request} names a guardrail to apply. */
    static boolean requested(JsonNode request) {
        return request.path("guardrailConfig").path("guardrailIdentifier").stringValue(null) != null;
    }

    /** Answers {@code request} through {@code model}, the guardrail applied on both sides. */
    ObjectNode converse(ObjectNode request, UnaryOperator<ObjectNode> model) {
        JsonNode blocked = assessInput(request);
        if (blocked != null) {
            ObjectNode response = JSON.objectNode();
            response.putObject("output").putObject("message").put("role", "assistant")
                    .set("content", outputs(blocked));
            response.put("stopReason", STOP_REASON);
            response.set("usage", noUsage());
            response.putObject("metrics").put("latencyMs", 0);
            return withTrace(response);
        }
        ObjectNode response = model.apply(withoutGuardContent(request));
        ObjectNode message = (ObjectNode) response.path("output").path("message");
        JsonNode replaced = assessOutput(textContent(message.path("content")));
        if (replaced != null) {
            message.set("content", outputs(replaced));
            response.put("stopReason", STOP_REASON);
        }
        return withTrace(response);
    }

    /** Like {@link #converse}, as an event stream; the input is checked before this returns. */
    Consumer<OutputStream> converseStream(ObjectNode request, Function<ObjectNode, Consumer<OutputStream>> model) {
        JsonNode blocked = assessInput(request);
        if (blocked != null) {
            return out -> {
                AwsEventStreamWriter.writeEvent(mapper, out, "messageStart", JSON.objectNode().put("role", "assistant"));
                writeText(out, 0, joined(blocked));
                AwsEventStreamWriter.writeEvent(mapper, out, "messageStop",
                        JSON.objectNode().put("stopReason", STOP_REASON));
                ObjectNode metadata = JSON.objectNode();
                metadata.set("usage", noUsage());
                metadata.putObject("metrics").put("latencyMs", 0);
                AwsEventStreamWriter.writeEvent(mapper, out, "metadata", withTrace(metadata));
            };
        }
        Consumer<OutputStream> stream = model.apply(withoutGuardContent(request));
        return out -> {
            ByteArrayOutputStream held = new ByteArrayOutputStream();
            stream.accept(held);
            answerStream(EventStreamFrames.decode(held.toByteArray()), out);
        };
    }

    private void answerStream(List<EventStreamFrames.Frame> frames, OutputStream out) {
        Map<Integer, StringBuilder> texts = new TreeMap<>();
        for (EventStreamFrames.Frame frame : frames) {
            if (frame.isException()) {
                frames.forEach(each -> write(out, each.raw()));
                return;
            }
            if ("contentBlockDelta".equals(frame.eventType())) {
                JsonNode event = frame.json(mapper);
                JsonNode text = event.path("delta").path(TEXT);
                if (text.isString()) {
                    texts.computeIfAbsent(event.path(CONTENT_BLOCK_INDEX).asInt(), index -> new StringBuilder())
                            .append(text.stringValue());
                }
            }
        }
        ArrayNode content = JSON.arrayNode();
        texts.values().forEach(text -> content.addObject().putObject(TEXT).put(TEXT, text.toString()));
        JsonNode replaced = assessOutput(content);
        for (EventStreamFrames.Frame frame : frames) {
            String type = frame.eventType();
            if ("metadata".equals(type)) {
                AwsEventStreamWriter.writeEvent(mapper, out, type, withTrace((ObjectNode) frame.json(mapper)));
            } else if (replaced == null) {
                write(out, frame.raw());
            } else if ("messageStart".equals(type)) {
                write(out, frame.raw());
                writeText(out, 0, joined(replaced));
            } else if ("messageStop".equals(type)) {
                ObjectNode stop = (ObjectNode) frame.json(mapper);
                AwsEventStreamWriter.writeEvent(mapper, out, type, stop.put("stopReason", STOP_REASON));
            }
        }
    }

    /** Evaluates the input, and answers the evaluation when the guardrail intervened on it. */
    private JsonNode assessInput(JsonNode request) {
        ArrayNode input = inputContent(request);
        if (input.isEmpty()) {
            return null;
        }
        ObjectNode assessed = check(applyRequest("INPUT", input));
        guardrailTrace.putObject("inputAssessment").set(guardrailId(assessed), assessed.path("assessments").path(0));
        return intervention(assessed);
    }

    /** Evaluates the model's text, and answers the evaluation when the guardrail intervened on it. */
    private JsonNode assessOutput(ArrayNode output) {
        if (output.isEmpty()) {
            return null;
        }
        ObjectNode assessed = check(applyRequest("OUTPUT", output));
        guardrailTrace.putObject("outputAssessments").set(guardrailId(assessed), assessed.path("assessments"));
        JsonNode intervention = intervention(assessed);
        if (intervention != null) {
            ArrayNode modelOutput = guardrailTrace.putArray("modelOutput");
            output.forEach(block -> modelOutput.add(block.path(TEXT).path(TEXT).stringValue(null)));
        }
        return intervention;
    }

    private ObjectNode check(ObjectNode applyRequest) {
        if (version == null) {
            throw new AwsException("ValidationException",
                    "The guardrail identifier or version provided in the request does not exist.", 400);
        }
        return guardrails.apply(region, identifier, version, applyRequest);
    }

    private JsonNode intervention(ObjectNode assessed) {
        if (!INTERVENED.equals(assessed.path("action").stringValue(null))) {
            return null;
        }
        String reason = assessed.path("actionReason").stringValue(null);
        if (reason != null) {
            guardrailTrace.put("actionReason", reason);
        }
        return assessed;
    }

    private ObjectNode applyRequest(String source, ArrayNode content) {
        ObjectNode request = JSON.objectNode().put("source", source);
        request.set("content", content);
        return request.put("outputScope", outputScope);
    }

    private String guardrailId(JsonNode assessed) {
        return assessed.path("assessments").path(0).path("appliedGuardrailDetails").path("guardrailId")
                .stringValue(identifier);
    }

    private ObjectNode withTrace(ObjectNode target) {
        if (traced) {
            target.putObject("trace").set("guardrail", guardrailTrace);
        }
        return target;
    }

    private void writeText(OutputStream out, int index, String text) {
        ObjectNode delta = JSON.objectNode().put(CONTENT_BLOCK_INDEX, index);
        delta.putObject("delta").put(TEXT, text);
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", delta);
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStop", JSON.objectNode().put(CONTENT_BLOCK_INDEX, index));
    }

    private static void write(OutputStream out, byte[] frame) {
        try {
            out.write(frame);
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ArrayNode inputContent(JsonNode request) {
        ArrayNode content = JSON.arrayNode();
        for (JsonNode block : request.path("system")) {
            addGuardContent(content, block);
        }
        boolean guarded = false;
        for (JsonNode message : request.path("messages")) {
            for (JsonNode block : message.path("content")) {
                guarded |= block.has(GUARD_CONTENT);
            }
        }
        for (JsonNode message : request.path("messages")) {
            if (guarded) {
                message.path("content").forEach(block -> addGuardContent(content, block));
            } else {
                content.addAll(textContent(message.path("content")));
            }
        }
        return content;
    }

    private static void addGuardContent(ArrayNode content, JsonNode block) {
        JsonNode text = block.path(GUARD_CONTENT).path(TEXT);
        if (text.path(TEXT).isString()) {
            content.addObject().set(TEXT, text.deepCopy());
        }
    }

    private static ArrayNode textContent(JsonNode blocks) {
        ArrayNode content = JSON.arrayNode();
        for (JsonNode block : blocks) {
            if (block.path(TEXT).isString()) {
                content.addObject().putObject(TEXT).put(TEXT, block.path(TEXT).stringValue());
            }
        }
        return content;
    }

    private static ArrayNode outputs(JsonNode assessed) {
        ArrayNode content = JSON.arrayNode();
        assessed.path("outputs").forEach(output -> content.addObject().put(TEXT, output.path(TEXT).stringValue("")));
        return content;
    }

    private static String joined(JsonNode assessed) {
        StringBuilder text = new StringBuilder();
        assessed.path("outputs").forEach(output -> text.append(output.path(TEXT).stringValue("")));
        return text.toString();
    }

    private static ObjectNode noUsage() {
        return JSON.objectNode().put("inputTokens", 0).put("outputTokens", 0).put("totalTokens", 0);
    }

    /** {@code request} with each {@code guardContent} text block turned into the plain text block the model reads. */
    private static ObjectNode withoutGuardContent(ObjectNode request) {
        ObjectNode copy = request.deepCopy();
        unwrap(copy.path("system"));
        for (JsonNode message : copy.path("messages")) {
            unwrap(message.path("content"));
        }
        return copy;
    }

    private static void unwrap(JsonNode blocks) {
        if (!(blocks instanceof ArrayNode array)) {
            return;
        }
        for (int i = 0; i < array.size(); i++) {
            JsonNode text = array.get(i).path(GUARD_CONTENT).path(TEXT).path(TEXT);
            if (text.isString()) {
                array.set(i, JSON.objectNode().put(TEXT, text.stringValue()));
            }
        }
    }
}
