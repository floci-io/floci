package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Applies the guardrail an InvokeModel request names in its headers; see {@code docs/services/bedrock-runtime.md}. */
final class InvokeModelGuard {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String VALIDATION = "ValidationException";
    private static final String CONFIG = "amazon-bedrock-guardrailConfig";
    private static final String INVALID_IDENTIFIER = "The provided guardrail identifier is invalid.";
    private static final String TAG_SUFFIX_PATTERN = "^[a-zA-Z0-9][a-zA-Z0-9-_]{0,18}[a-zA-Z0-9]$";
    private static final Pattern TAG_SUFFIX = Pattern.compile(TAG_SUFFIX_PATTERN);

    private final ApplyGuardrailService guardrails;
    private final String region;
    private final ObjectMapper mapper;
    private final Headers headers;
    private final boolean traced;
    private String tagSuffix;
    private ConverseGuardrail guardrail;

    /** The guardrail headers of an InvokeModel or InvokeModelWithResponseStream request, each null when absent. */
    record Headers(String identifier, String version, String trace) {
    }

    /** The guarded answer: the InvokeModel body, and the Converse response its metrics are read from. */
    record Answer(ObjectNode body, ObjectNode converse) {
    }

    InvokeModelGuard(ApplyGuardrailService guardrails, String region, ObjectMapper mapper, Headers headers) {
        this.guardrails = guardrails;
        this.region = region;
        this.mapper = mapper;
        this.headers = headers;
        this.traced = "ENABLED".equals(headers.trace()) || "ENABLED_FULL".equals(headers.trace());
    }

    /** Refuses a misshapen identifier, then a missing version, then a bad {@code tagSuffix}; drops the body field. */
    ObjectNode prepare(ObjectNode body) {
        if (ApplyGuardrailRequestShapes.misshapen(region, headers.identifier())) {
            throw new AwsException(VALIDATION, INVALID_IDENTIFIER, 400);
        }
        if (headers.version() == null || headers.version().isEmpty()) {
            throw new AwsException(VALIDATION, ApplyGuardrailRequestShapes.INCORRECT_FORMAT, 400);
        }
        JsonNode suffix = body.path(CONFIG).path("tagSuffix");
        if (!suffix.isMissingNode() && !suffix.isNull()) {
            if (!suffix.isString() || !TAG_SUFFIX.matcher(suffix.stringValue()).matches()) {
                throw new AwsException(VALIDATION, "tagSuffix is invalid. It must match the pattern "
                        + TAG_SUFFIX_PATTERN, 400);
            }
            tagSuffix = suffix.stringValue();
        }
        ObjectNode prepared = body.deepCopy();
        prepared.remove(CONFIG);
        return prepared;
    }

    /**
     * Answers {@code request} through {@code model} by {@link ConverseGuardrail#exchange}; {@code toBody} turns a
     * Converse response into the body. An answer the guardrail wrote has its own id and no usage.
     */
    Answer invoke(ObjectNode request, UnaryOperator<ObjectNode> model, UnaryOperator<ObjectNode> toBody) {
        GuardrailInputTags.Tagged tagged = GuardrailInputTags.apply(request, tagSuffix);
        ConverseGuardrail checks = start();
        ConverseGuardrail.Exchange exchange = checks.exchange(tagged.request(), tagged.guardedOnly(), model);
        if (exchange.blockedInput() != null) {
            ObjectNode blocked = checks.blockedResponse(exchange.blockedInput());
            return answer(guardrailAnswer(toBody.apply(blocked)), blocked, null);
        }
        ObjectNode response = exchange.response();
        ObjectNode raw = toBody.apply(response);
        if (exchange.intervention() == null) {
            return answer(raw, response, null);
        }
        if (checks.answerBlocked()) {
            ObjectNode blocked = checks.blockedResponse(exchange.intervention());
            return answer(guardrailAnswer(toBody.apply(blocked)), blocked,
                    JSON.arrayNode().add(mapper.writeValueAsString(raw)));
        }
        checks.applyToAnswer(response, exchange.intervention());
        return answer(toBody.apply(response), response, null);
    }

    /** Like {@link #invoke}, as ConverseStream event frames; the input is checked before this returns. */
    Consumer<OutputStream> invokeStream(ObjectNode request, Function<ObjectNode, Consumer<OutputStream>> model) {
        GuardrailInputTags.Tagged tagged = GuardrailInputTags.apply(request, tagSuffix);
        return start().converseStream(tagged.request(), tagged.guardedOnly(), model);
    }

    /** Whether the guardrail blocked the input, so the stream {@link #invokeStream} returned is its own answer. */
    boolean inputBlocked() {
        return guardrail.inputBlocked();
    }

    /** The action and, when traced, the trace; a blocked answer's text is its {@code modelOutput}. */
    ObjectNode lastChunkFields() {
        JsonNode texts = guardrail.trace().path("modelOutput");
        return fields(JSON.objectNode(), guardrail.answerBlocked() && texts instanceof ArrayNode array ? array : null);
    }

    /** The id of an answer the guardrail wrote itself, as AWS was measured answering one. */
    static String responseId() {
        return "bedrock-guardrails-" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    }

    private ConverseGuardrail start() {
        guardrail = new ConverseGuardrail(guardrails, region, mapper, headers.identifier(), headers.version(),
                "ENABLED_FULL".equals(headers.trace()));
        return guardrail;
    }

    /** A body the guardrail wrote takes the guardrail's own response id. */
    private static ObjectNode guardrailAnswer(ObjectNode body) {
        if (body.has("id")) {
            body.put("id", responseId());
        }
        return body;
    }

    private Answer answer(ObjectNode body, ObjectNode converse, ArrayNode modelOutput) {
        return new Answer(fields(body, modelOutput), converse);
    }

    private ObjectNode fields(ObjectNode target, ArrayNode modelOutput) {
        target.put("amazon-bedrock-guardrailAction", guardrail.intervened() ? "INTERVENED" : "NONE");
        if (traced) {
            target.putObject("amazon-bedrock-trace").set("guardrail", trace(modelOutput));
        }
        return target;
    }

    /** InvokeModel's trace: {@code input} by guardrail id, {@code outputs} per assessment, the reasons joined. */
    private ObjectNode trace(ArrayNode modelOutput) {
        ObjectNode trace = JSON.objectNode();
        if (modelOutput != null) {
            trace.set("modelOutput", modelOutput);
        }
        ObjectNode checked = guardrail.trace();
        if (checked.has("inputAssessment")) {
            trace.set("input", checked.get("inputAssessment"));
        }
        if (checked.get("outputAssessments") instanceof ObjectNode outputAssessments) {
            ArrayNode outputs = trace.putArray("outputs");
            for (Map.Entry<String, JsonNode> byGuardrail : outputAssessments.properties()) {
                byGuardrail.getValue().forEach(assessment -> outputs.addObject().set(byGuardrail.getKey(), assessment));
            }
        }
        List<String> reasons = guardrail.actionReasons().stream().filter(reason -> !reason.isEmpty()).distinct()
                .toList();
        if (!reasons.isEmpty()) {
            trace.put("actionReason", String.join("\n", reasons));
        }
        return trace;
    }
}
