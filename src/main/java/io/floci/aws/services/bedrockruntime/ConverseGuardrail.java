package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Applies a guardrail to the input before the model runs and to the answer after: a Converse request's
 * {@code guardrailConfig}, and InvokeModel's headers through {@link InvokeModelGuard}. The rules are documented in
 * {@code docs/services/bedrock-runtime.md}.
 */
final class ConverseGuardrail {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String MISSING = "The guardrail identifier or version provided in the request does not exist.";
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
    /** The stop reason of an answer the guardrail changed; null keeps a masked one's, a blocked one ends the turn. */
    private final String interventionStopReason;
    private final ObjectNode guardrailTrace = JSON.objectNode();
    private final ArrayNode grounding = JSON.arrayNode();
    private final List<String> actionReasons = new ArrayList<>();
    private boolean intervened;
    private boolean answerBlocked;
    private boolean inputBlocked;

    /** The request the model reads, and the guardrail's answer when it blocked the input. */
    private record ModelInput(ObjectNode request, JsonNode blocked) {
    }

    /** One checked exchange: the blocked input, or the model's unchanged answer and the guardrail's verdict on it. */
    record Exchange(JsonNode blockedInput, ObjectNode response, JsonNode intervention) {
    }

    ConverseGuardrail(ApplyGuardrailService guardrails, String region, ObjectMapper mapper, JsonNode request) {
        this(guardrails, region, mapper, request.path("guardrailConfig").path("guardrailIdentifier").stringValue(null),
                request.path("guardrailConfig").path("guardrailVersion").stringValue(null),
                request.path("guardrailConfig").path("trace").stringValue("disabled"));
    }

    private ConverseGuardrail(ApplyGuardrailService guardrails, String region, ObjectMapper mapper, String identifier,
            String version, String trace) {
        this(guardrails, region, mapper, identifier, version, "enabled_full".equals(trace),
                "enabled".equals(trace) || "enabled_full".equals(trace), STOP_REASON);
    }

    /** For InvokeModel: no trace of its own, and the model's stop reason kept when the guardrail intervenes. */
    ConverseGuardrail(ApplyGuardrailService guardrails, String region, ObjectMapper mapper, String identifier,
            String version, boolean fullOutputScope) {
        this(guardrails, region, mapper, identifier, version, fullOutputScope, false, null);
    }

    private ConverseGuardrail(ApplyGuardrailService guardrails, String region, ObjectMapper mapper, String identifier,
            String version, boolean fullOutputScope, boolean traced, String interventionStopReason) {
        this.guardrails = guardrails;
        this.region = region;
        this.mapper = mapper;
        this.identifier = identifier;
        this.version = version;
        this.outputScope = fullOutputScope ? "FULL" : "INTERVENTIONS";
        this.traced = traced;
        this.interventionStopReason = interventionStopReason;
    }

    /** Whether {@code request} carries a {@code guardrailConfig} to apply. */
    static boolean requested(JsonNode request) {
        return request.path("guardrailConfig") instanceof ObjectNode;
    }

    /** Answers {@code request} through {@code model}, the guardrail applied on both sides. */
    ObjectNode converse(ObjectNode request, UnaryOperator<ObjectNode> model) {
        Exchange exchange = exchange(request, guardedOnly(request), model);
        if (exchange.blockedInput() != null) {
            return withTrace(blockedResponse(exchange.blockedInput()));
        }
        if (exchange.intervention() != null) {
            applyToAnswer(exchange.response(), exchange.intervention());
            exchange.response().put("stopReason", STOP_REASON);
        }
        return withTrace(exchange.response());
    }

    /**
     * Checks the input, runs {@code model} on what the guardrail lets through, and checks its answer, which it leaves
     * unchanged; with {@code guardedOnly}, messages are checked only through guardContent.
     */
    Exchange exchange(ObjectNode request, boolean guardedOnly, UnaryOperator<ObjectNode> model) {
        ModelInput input = assessInput(request, guardedOnly);
        if (input.blocked() != null) {
            return new Exchange(input.blocked(), null, null);
        }
        ObjectNode response = model.apply(input.request());
        JsonNode assessed = response.path("output").path("message") instanceof ObjectNode message
                ? assessOutput(textContent(message.path("content"))) : null;
        return new Exchange(null, response, assessed);
    }

    /** An answer of only the guardrail's message in {@code assessed}, with no usage. */
    ObjectNode blockedResponse(JsonNode assessed) {
        ObjectNode response = JSON.objectNode();
        response.putObject("output").putObject("message").put("role", "assistant").set("content", outputs(assessed));
        response.put("stopReason", blockedStopReason());
        return withNoUsage(response);
    }

    /** Replaces {@code response}'s answer in place: whole where {@code assessed} blocked it, its text where masked. */
    void applyToAnswer(ObjectNode response, JsonNode assessed) {
        if (!(response.path("output").path("message") instanceof ObjectNode message)) {
            return;
        }
        if (assessed.has("blockedResponse")) {
            message.set("content", outputs(assessed));
        } else {
            Iterator<JsonNode> masked = assessed.path("outputs").iterator();
            for (JsonNode block : message.path("content")) {
                if (block instanceof ObjectNode text && text.path(TEXT).isString() && masked.hasNext()) {
                    text.put(TEXT, masked.next().path(TEXT).stringValue(""));
                }
            }
        }
    }

    /** Like {@link #converse}, as an event stream; the guardrail and the input are checked before this returns. */
    Consumer<OutputStream> converseStream(ObjectNode request, Function<ObjectNode, Consumer<OutputStream>> model) {
        return converseStream(request, guardedOnly(request), model);
    }

    /** {@link #converseStream}; with {@code guardedOnly}, messages are checked only through guardContent. */
    Consumer<OutputStream> converseStream(ObjectNode request, boolean guardedOnly,
            Function<ObjectNode, Consumer<OutputStream>> model) {
        ModelInput input = assessInput(request, guardedOnly);
        inputBlocked = input.blocked() != null;
        if (input.blocked() != null) {
            return out -> {
                AwsEventStreamWriter.writeEvent(mapper, out, "messageStart",
                        JSON.objectNode().put("role", "assistant"));
                writeText(out, 0, joined(input.blocked()));
                AwsEventStreamWriter.writeEvent(mapper, out, "messageStop",
                        JSON.objectNode().put("stopReason", blockedStopReason()));
                AwsEventStreamWriter.writeEvent(mapper, out, "metadata", withTrace(withNoUsage(JSON.objectNode())));
            };
        }
        Consumer<OutputStream> stream = model.apply(input.request());
        return out -> {
            ByteArrayOutputStream held = new ByteArrayOutputStream();
            try {
                stream.accept(held);
                answerStream(AwsEventStreamDecoder.decode(held.toByteArray()), out);
            } catch (AwsException e) {
                AwsEventStreamWriter.writeException(mapper, out, CliBackend.streamExceptionType(e.getErrorCode()),
                        JSON.objectNode().put("message", e.getMessage()));
            }
        };
    }

    private void answerStream(List<AwsEventStreamDecoder.Message> messages, OutputStream out) {
        List<AwsEventStreamDecoder.Message> failures = messages.stream()
                .filter(AwsEventStreamDecoder.Message::isException).toList();
        if (!failures.isEmpty()) {
            failures.forEach(failure -> write(out, failure.encode()));
            return;
        }
        Map<Integer, StringBuilder> texts = new TreeMap<>();
        for (AwsEventStreamDecoder.Message message : messages) {
            if ("contentBlockDelta".equals(message.type())) {
                JsonNode event = mapper.readTree(message.payload());
                JsonNode text = event.path("delta").path(TEXT);
                if (text.isString()) {
                    texts.computeIfAbsent(event.path(CONTENT_BLOCK_INDEX).asInt(), index -> new StringBuilder())
                            .append(text.stringValue());
                }
            }
        }
        ArrayNode content = JSON.arrayNode();
        texts.values().forEach(text -> content.addObject().putObject(TEXT).put(TEXT, text.toString()));
        JsonNode assessed = assessOutput(content);
        boolean blocked = assessed != null && assessed.has("blockedResponse");
        boolean masking = assessed != null && !blocked;
        Map<Integer, String> masked = new TreeMap<>();
        if (masking) {
            Iterator<JsonNode> outputs = assessed.path("outputs").iterator();
            texts.keySet().forEach(index -> masked.put(index, outputs.hasNext()
                    ? outputs.next().path(TEXT).stringValue("") : texts.get(index).toString()));
        }
        for (AwsEventStreamDecoder.Message message : messages) {
            String type = message.type();
            if ("metadata".equals(type) && mapper.readTree(message.payload()) instanceof ObjectNode metadata) {
                AwsEventStreamWriter.writeEvent(mapper, out, type, withTrace(metadata));
            } else if (blocked) {
                answerBlocked(out, message, assessed);
            } else if (masking && "contentBlockDelta".equals(type)) {
                answerMasked(out, message, masked);
            } else if (masking && "messageStop".equals(type)) {
                writeIntervenedStop(out, message, interventionStopReason);
            } else {
                write(out, message.encode());
            }
        }
    }

    /** Replays a delta of a masked answer: a text block's first delta carries its whole masked text, later ones none. */
    private void answerMasked(OutputStream out, AwsEventStreamDecoder.Message message, Map<Integer, String> masked) {
        JsonNode event = mapper.readTree(message.payload());
        if (!event.path("delta").path(TEXT).isString()) {
            write(out, message.encode());
            return;
        }
        int index = event.path(CONTENT_BLOCK_INDEX).asInt();
        String text = masked.remove(index);
        if (text != null) {
            writeDelta(out, index, text);
        }
    }

    /** Replays {@code message} of a blocked answer: the guardrail's message replaces every content block. */
    private void answerBlocked(OutputStream out, AwsEventStreamDecoder.Message message, JsonNode assessed) {
        if ("messageStart".equals(message.type())) {
            write(out, message.encode());
            writeText(out, 0, joined(assessed));
        } else if ("messageStop".equals(message.type())) {
            writeIntervenedStop(out, message, blockedStopReason());
        }
    }

    /** Writes {@code stop} with {@code stopReason}, or as the model sent it when that is null. */
    private void writeIntervenedStop(OutputStream out, AwsEventStreamDecoder.Message stop, String stopReason) {
        if (stopReason == null) {
            write(out, stop.encode());
        } else if (mapper.readTree(stop.payload()) instanceof ObjectNode event) {
            AwsEventStreamWriter.writeEvent(mapper, out, stop.type(), event.put("stopReason", stopReason));
        }
    }

    /**
     * Refuses a missing guardrail, then evaluates the input: the model's request carries no {@code guardrailConfig},
     * {@code guardContent} as plain text, and the masked text where the guardrail masked it.
     */
    private ModelInput assessInput(ObjectNode request, boolean guardedOnly) {
        if (identifier == null || version == null) {
            throw new AwsException("ValidationException", MISSING, 400);
        }
        ObjectNode modelRequest = request.deepCopy();
        modelRequest.remove("guardrailConfig");
        List<ObjectNode> blocks = new ArrayList<>();
        List<JsonNode> qualifiers = new ArrayList<>();
        collect(modelRequest.path("system"), true, blocks, qualifiers);
        for (JsonNode message : modelRequest.path("messages")) {
            collect(message.path("content"), guardedOnly, blocks, qualifiers);
        }
        guardrails.requireGuardrail(region, identifier, version, qualified(qualifiers, "grounding_source"),
                qualified(qualifiers, "query"));
        if (blocks.isEmpty()) {
            return new ModelInput(modelRequest, null);
        }
        ObjectNode assessed = guardrails.apply(region, identifier, version,
                applyRequest("INPUT", inputContent(blocks, qualifiers)));
        guardrailTrace.putObject("inputAssessment").set(guardrailId(assessed), assessed.path("assessments").path(0));
        actionReasons.add(assessed.path("actionReason").stringValue(""));
        if (intervention(assessed) == null) {
            return new ModelInput(modelRequest, null);
        }
        if (assessed.has("blockedResponse")) {
            return new ModelInput(modelRequest, assessed);
        }
        Iterator<JsonNode> masked = assessed.path("outputs").iterator();
        for (int i = 0; i < blocks.size(); i++) {
            if (ApplyGuardrailService.guardedBlock(qualifiers.get(i)) && masked.hasNext()) {
                blocks.get(i).put(TEXT, masked.next().path(TEXT).stringValue(""));
            }
        }
        return new ModelInput(modelRequest, null);
    }

    private static boolean qualified(List<JsonNode> qualifiers, String name) {
        return qualifiers.stream().anyMatch(each -> ApplyGuardrailService.hasQualifier(each, name));
    }

    /** The input's ApplyGuardrail content; its grounding sources and queries are kept for the output check. */
    private ArrayNode inputContent(List<ObjectNode> blocks, List<JsonNode> qualifiers) {
        ArrayNode content = JSON.arrayNode();
        for (int i = 0; i < blocks.size(); i++) {
            String text = blocks.get(i).path(TEXT).stringValue();
            ObjectNode block = content.addObject().putObject(TEXT).put(TEXT, text);
            if (!qualifiers.get(i).isMissingNode()) {
                block.set("qualifiers", qualifiers.get(i).deepCopy());
            }
            ArrayNode groundingQualifiers = ApplyGuardrailService.groundingQualifiers(qualifiers.get(i));
            if (!groundingQualifiers.isEmpty()) {
                grounding.addObject().putObject(TEXT).put(TEXT, text).set("qualifiers", groundingQualifiers);
            }
        }
        return content;
    }

    /** Evaluates the model's text with the input's grounding source and query, and answers an intervention. */
    private JsonNode assessOutput(ArrayNode output) {
        if (output.isEmpty()) {
            return null;
        }
        ArrayNode checked = output.deepCopy();
        checked.addAll(grounding);
        ObjectNode assessed = guardrails.apply(region, identifier, version, applyRequest("OUTPUT", checked));
        guardrailTrace.putObject("outputAssessments").set(guardrailId(assessed), assessed.path("assessments"));
        actionReasons.add(assessed.path("actionReason").stringValue(""));
        JsonNode intervention = intervention(assessed);
        answerBlocked = intervention != null && intervention.has("blockedResponse");
        if (intervention != null) {
            ArrayNode modelOutput = guardrailTrace.putArray("modelOutput");
            output.forEach(block -> modelOutput.add(block.path(TEXT).path(TEXT).stringValue(null)));
        }
        return intervention;
    }

    private JsonNode intervention(ObjectNode assessed) {
        if (!INTERVENED.equals(assessed.path("action").stringValue(null))) {
            return null;
        }
        intervened = true;
        String reason = assessed.path("actionReason").stringValue(null);
        if (reason != null) {
            guardrailTrace.put("actionReason", reason);
        }
        return assessed;
    }

    /** The trace Converse reports: {@code inputAssessment}, {@code outputAssessments} and {@code modelOutput}. */
    ObjectNode trace() {
        return guardrailTrace;
    }

    /** The {@code actionReason} of each check made, in order. */
    List<String> actionReasons() {
        return List.copyOf(actionReasons);
    }

    /** Whether the guardrail blocked or masked the input or the answer. */
    boolean intervened() {
        return intervened;
    }

    /** Whether the guardrail blocked the input of the stream {@link #converseStream} returned. */
    boolean inputBlocked() {
        return inputBlocked;
    }

    /** Whether the guardrail blocked the answer. */
    boolean answerBlocked() {
        return answerBlocked;
    }

    private String blockedStopReason() {
        return interventionStopReason == null ? "end_turn" : interventionStopReason;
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
        writeDelta(out, index, text);
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockStop",
                JSON.objectNode().put(CONTENT_BLOCK_INDEX, index));
    }

    private void writeDelta(OutputStream out, int index, String text) {
        ObjectNode delta = JSON.objectNode().put(CONTENT_BLOCK_INDEX, index);
        delta.putObject("delta").put(TEXT, text);
        AwsEventStreamWriter.writeEvent(mapper, out, "contentBlockDelta", delta);
    }

    private static void write(OutputStream out, byte[] message) {
        try {
            out.write(message);
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Adds the text blocks of {@code blocks} the guardrail reads, a {@code guardContent} block turned into the plain
     * text block the model reads; with {@code guardedOnly}, only those.
     */
    private static void collect(JsonNode blocks, boolean guardedOnly, List<ObjectNode> found,
            List<JsonNode> qualifiers) {
        if (!(blocks instanceof ArrayNode array)) {
            return;
        }
        for (int i = 0; i < array.size(); i++) {
            JsonNode block = array.get(i);
            if (guardedText(block).isString()) {
                ObjectNode plain = JSON.objectNode().put(TEXT, guardedText(block).stringValue());
                array.set(i, plain);
                found.add(plain);
                qualifiers.add(block.path(GUARD_CONTENT).path(TEXT).path("qualifiers"));
            } else if (!guardedOnly && block instanceof ObjectNode text && block.path(TEXT).isString()) {
                found.add(text);
                qualifiers.add(MissingNode.getInstance());
            }
        }
    }

    /** Whether a message of {@code request} holds a {@code guardContent} text block, so only those are checked. */
    private static boolean guardedOnly(JsonNode request) {
        boolean guardedOnly = false;
        for (JsonNode message : request.path("messages")) {
            for (JsonNode block : message.path("content")) {
                guardedOnly |= guardedText(block).isString();
            }
        }
        return guardedOnly;
    }

    /** The text of {@code block}'s {@code guardContent}, missing unless the block guards text. */
    private static JsonNode guardedText(JsonNode block) {
        return block.path(GUARD_CONTENT).path(TEXT).path(TEXT);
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

    /** {@code target} with the zero usage and latency of an answer the model never gave. */
    private static ObjectNode withNoUsage(ObjectNode target) {
        target.putObject("usage").put("inputTokens", 0).put("outputTokens", 0).put("totalTokens", 0);
        target.putObject("metrics").put("latencyMs", 0);
        return target;
    }
}
