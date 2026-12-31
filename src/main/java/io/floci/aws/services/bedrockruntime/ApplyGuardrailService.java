package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.model.Guardrail;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Answers {@code ApplyGuardrail} against the guardrails the Bedrock control plane stores. Only custom words, regexes
 * and the PII entities whose format can be checked are evaluated, and with the semantic checks on denied topics,
 * content filters, contextual grounding and the PII that needs context; see {@code docs/services/bedrock-runtime.md}.
 */
@ApplicationScoped
public class ApplyGuardrailService {

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String VALIDATION = "ValidationException";
    private static final String MISSING = "The guardrail identifier or version provided in the request does not exist.";
    private static final String GROUNDING_REQUIRES = " Grounding source, query and content to guard are required for "
            + "Guardrails contextual grounding policy evaluation.";
    private static final String NO_GROUNDING_SOURCE =
            "The provided request does not contain the grounding source." + GROUNDING_REQUIRES;
    private static final String NO_QUERY = "The provided request does not contain the query." + GROUNDING_REQUIRES;
    private static final Set<String> NOT_GUARDED = Set.of("grounding_source", "query");
    private static final int CHARACTERS_PER_UNIT = 1000;
    private static final long REGEX_BUDGET_NANOS = 1_000_000_000L;

    private final BedrockService bedrockService;
    private final GuardrailSemanticChecks semanticChecks;
    private final long regexBudgetNanos;
    private final LongSupplier nanoTime;

    @Inject
    public ApplyGuardrailService(BedrockService bedrockService, GuardrailSemanticChecks semanticChecks) {
        this(bedrockService, semanticChecks, REGEX_BUDGET_NANOS, System::nanoTime);
    }

    /**
     * {@code regexBudgetNanos} is how long the regexes of one request may run, once the classifier has answered,
     * from the time {@code nanoTime} reads.
     */
    ApplyGuardrailService(BedrockService bedrockService, GuardrailSemanticChecks semanticChecks,
            long regexBudgetNanos, LongSupplier nanoTime) {
        this.bedrockService = bedrockService;
        this.semanticChecks = semanticChecks;
        this.regexBudgetNanos = regexBudgetNanos;
        this.nanoTime = nanoTime;
    }

    /**
     * Refuses what ApplyGuardrail would refuse by its path alone, a misshapen guardrail or a version that does not
     * exist, and, when the guardrail checks grounding, an evaluation that will carry no grounding source, or no query.
     */
    public void requireGuardrail(String region, String identifier, String version, boolean groundingSource,
            boolean query) {
        ApplyGuardrailRequestShapes.checkPath(region, identifier, version);
        Guardrail guardrail = guardrail(region, identifier, version);
        if (configured(guardrail.getContextualGroundingPolicy(), "filters")) {
            requireGrounding(groundingSource, query);
        }
    }

    /** Answers {@code request}, an {@code ApplyGuardrail} body, with the {@code ApplyGuardrail} response body. */
    public ObjectNode apply(String region, String identifier, String version, JsonNode request) {
        long started = nanoTime.getAsLong();
        ApplyGuardrailRequestShapes.check(region, identifier, version, request);
        Guardrail guardrail = guardrail(region, identifier, version);
        String source = request.path("source").stringValue();
        if ("OUTPUT".equals(source) && configured(guardrail.getContextualGroundingPolicy(), "filters")) {
            requireGrounding(anyQualified(request.path("content"), "grounding_source"),
                    anyQualified(request.path("content"), "query"));
        }
        boolean full = "FULL".equals(request.path("outputScope").stringValue(null));

        ObjectNode assessment = JSON.objectNode();
        Content content = collect(request.path("content"));
        List<String> guarded = content.guarded();
        List<String> masked = new ArrayList<>();
        Optional<GuardrailSemanticVerdict> verdict = semanticChecks.assess(guardrail, source, content);
        GuardrailTextMatcher matcher = new GuardrailTextMatcher(guardrail.getWordPolicy(),
                guardrail.getSensitiveInformationPolicy(), source, full, nanoTime.getAsLong() + regexBudgetNanos);
        matcher.matchWords(guarded);
        if (matcher.blocked() || verdict.map(GuardrailSemanticVerdict::topicBlocked).orElse(false)) {
            matcher.skipPii();
        } else {
            verdict.ifPresent(checked -> matcher.addContextPii(checked.piiMatches()));
        }
        for (String text : guarded) {
            masked.add(matcher.match(text));
        }
        matcher.report(assessment);
        if (verdict.isPresent()) {
            verdict.get().report(assessment, full);
        } else if (full) {
            reportTopics(guardrail.getTopicPolicy(), source, assessment);
        }
        boolean blocked = matcher.blocked() || verdict.map(GuardrailSemanticVerdict::blocked).orElse(false);
        boolean anonymized = matcher.anonymized();

        ObjectNode usage = usage(guardrail, source, guarded, matcher);
        ObjectNode coverage = JSON.objectNode();
        int guardedCharacters = guarded.stream().mapToInt(ApplyGuardrailService::characters).sum();
        coverage.putObject("textCharacters").put("guarded", guardedCharacters).put("total", content.characters());

        ObjectNode response = JSON.objectNode();
        response.set("usage", usage);
        response.put("action", blocked || anonymized ? "GUARDRAIL_INTERVENED" : "NONE");
        ArrayNode outputs = JSON.arrayNode();
        if (blocked) {
            String message = "INPUT".equals(source)
                    ? guardrail.getBlockedInputMessaging() : guardrail.getBlockedOutputsMessaging();
            response.put("actionReason", "Guardrail blocked.").put("blockedResponse", message);
            outputs.addObject().put("text", message);
        } else if (anonymized) {
            response.put("actionReason", "Guardrail masked.");
            masked.forEach(text -> outputs.addObject().put("text", text));
        } else {
            response.put("actionReason", "No action.");
        }
        response.set("outputs", outputs);
        response.set("output", outputs.deepCopy());
        ObjectNode metrics = assessment.putObject("invocationMetrics")
                .put("guardrailProcessingLatency", (nanoTime.getAsLong() - started) / 1_000_000);
        metrics.set("usage", usage.deepCopy());
        metrics.set("guardrailCoverage", coverage.deepCopy());
        ObjectNode details = assessment.putObject("appliedGuardrailDetails")
                .put("guardrailId", guardrail.getGuardrailId()).put("guardrailVersion", version)
                .put("guardrailArn", guardrail.getGuardrailArn());
        details.putArray("guardrailOrigin").add("REQUEST");
        details.put("guardrailOwnership", "SELF");
        response.putArray("assessments").add(assessment);
        response.set("guardrailCoverage", coverage);
        return response;
    }

    private Guardrail guardrail(String region, String identifier, String version) {
        if (AwsArnUtils.looksLikeArn(identifier)) {
            AwsArnUtils.parseOrThrow(identifier, () -> new AwsException(VALIDATION, MISSING, 400));
        }
        if ("ENFORCED".equals(version)) {
            throw new AwsException(VALIDATION, MISSING, 400);
        }
        Guardrail guardrail;
        try {
            guardrail = bedrockService.getGuardrail(identifier, version, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                throw new AwsException(VALIDATION, MISSING, 400);
            }
            throw e;
        }
        if (AwsArnUtils.looksLikeArn(identifier) && !identifier.equals(guardrail.getGuardrailArn())) {
            throw new AwsException(VALIDATION, MISSING, 400);
        }
        return guardrail;
    }

    /**
     * The text of an ApplyGuardrail request's blocks: what is guarded, what is qualified {@code grounding_source} or
     * {@code query}, and the characters of all of it.
     */
    record Content(List<String> guarded, List<String> groundingSources, List<String> queries, int characters) {
    }

    /** Sorts the text blocks of {@code content}; a block with several qualifiers goes to each list that fits. */
    static Content collect(JsonNode content) {
        List<String> guarded = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        List<String> queries = new ArrayList<>();
        int characters = 0;
        for (JsonNode block : content) {
            String text = block.path("text").path("text").stringValue(null);
            if (text == null) {
                continue;
            }
            characters += characters(text);
            JsonNode qualifiers = block.path("text").path("qualifiers");
            if (guardedBlock(qualifiers)) {
                guarded.add(text);
            }
            for (JsonNode qualifier : qualifiers) {
                switch (qualifier.stringValue("")) {
                    case "grounding_source" -> sources.add(text);
                    case "query" -> queries.add(text);
                    default -> { }
                }
            }
        }
        return new Content(guarded, sources, queries, characters);
    }

    /** A block with no qualifier, or qualified {@code guard_content}, is guarded; grounding sources and queries are not. */
    static boolean guardedBlock(JsonNode qualifiers) {
        if (!qualifiers.isArray() || qualifiers.isEmpty()) {
            return true;
        }
        for (JsonNode qualifier : qualifiers) {
            if (!NOT_GUARDED.contains(qualifier.stringValue(""))) {
                return true;
            }
        }
        return false;
    }

    /** The {@code grounding_source} and {@code query} qualifiers among {@code qualifiers}. */
    static ArrayNode groundingQualifiers(JsonNode qualifiers) {
        ArrayNode grounding = JSON.arrayNode();
        for (JsonNode qualifier : qualifiers) {
            if (NOT_GUARDED.contains(qualifier.stringValue(""))) {
                grounding.add(qualifier.stringValue());
            }
        }
        return grounding;
    }

    /** The source is refused before the query, as the text of each was recorded. */
    private static void requireGrounding(boolean groundingSource, boolean query) {
        if (!groundingSource) {
            throw new AwsException(VALIDATION, NO_GROUNDING_SOURCE, 400);
        }
        if (!query) {
            throw new AwsException(VALIDATION, NO_QUERY, 400);
        }
    }

    /** Whether a text block of {@code content} is qualified {@code name}. */
    private static boolean anyQualified(JsonNode content, String name) {
        for (JsonNode block : content) {
            if (hasQualifier(block.path("text").path("qualifiers"), name)) {
                return true;
            }
        }
        return false;
    }

    /** Whether one block's {@code qualifiers} include {@code name}. */
    static boolean hasQualifier(JsonNode qualifiers, String name) {
        for (JsonNode qualifier : qualifiers) {
            if (name.equals(qualifier.stringValue(""))) {
                return true;
            }
        }
        return false;
    }

    private static int characters(String text) {
        return text.codePointCount(0, text.length());
    }

    /**
     * One unit per started 1,000 guarded characters for each policy configured, for PII entities only when one applies
     * to the source and no custom word or denied topic already blocked the request, for content filters only when one
     * looks at the source, for regexes only once one matched, and for grounding on an output only, at least one unit.
     */
    private static ObjectNode usage(Guardrail guardrail, String source, List<String> guarded,
            GuardrailTextMatcher matcher) {
        int units = guarded.stream().mapToInt(text -> (characters(text) + CHARACTERS_PER_UNIT - 1) / CHARACTERS_PER_UNIT)
                .sum();
        JsonNode words = guardrail.getWordPolicy();
        return JSON.objectNode()
                .put("topicPolicyUnits", configured(guardrail.getTopicPolicy(), "topics") ? units : 0)
                .put("contentPolicyUnits", contentPolicyApplies(guardrail, source) ? units : 0)
                .put("wordPolicyUnits",
                        configured(words, "words") || configured(words, "managedWordLists") ? units : 0)
                .put("sensitiveInformationPolicyUnits", matcher.piiApplies() ? units : 0)
                .put("sensitiveInformationPolicyFreeUnits", matcher.regexDetected() ? units : 0)
                .put("contextualGroundingPolicyUnits",
                        "OUTPUT".equals(source) && configured(guardrail.getContextualGroundingPolicy(), "filters")
                                ? Math.max(units, 1) : 0)
                .put("contentPolicyImageUnits", 0)
                .put("automatedReasoningPolicyUnits", 0)
                .put("automatedReasoningPolicies", 0);
    }

    /** Whether a content filter of {@code guardrail} looks at {@code source}, which bills the content units. */
    private static boolean contentPolicyApplies(Guardrail guardrail, String source) {
        JsonNode contentPolicy = guardrail.getContentPolicy();
        for (JsonNode filter : contentPolicy == null ? JSON.arrayNode() : contentPolicy.path("filters")) {
            if (contentFilterApplies(filter, source)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code filter} looks at the text of the source: a strength above NONE for it, TEXT among its modalities
     * for it, or none set, and PROMPT_ATTACK on INPUT only.
     */
    static boolean contentFilterApplies(JsonNode filter, String source) {
        String prefix = "INPUT".equals(source) ? "input" : "output";
        JsonNode modalities = filter.path(prefix + "Modalities");
        return !("PROMPT_ATTACK".equals(filter.path("type").stringValue("")) && "OUTPUT".equals(source))
                && !"NONE".equals(filter.path(prefix + "Strength").stringValue("NONE"))
                && (!modalities.isArray()
                || modalities.valueStream().anyMatch(modality -> "TEXT".equals(modality.stringValue(""))));
    }

    /** With the semantic checks off, {@code FULL} reports each topic enabled for {@code source} as not detected. */
    private static void reportTopics(JsonNode topicPolicy, String source, ObjectNode assessment) {
        String enabled = "INPUT".equals(source) ? "inputEnabled" : "outputEnabled";
        ArrayNode topics = JSON.arrayNode();
        for (JsonNode topic : topicPolicy == null ? JSON.arrayNode() : topicPolicy.path("topics")) {
            String name = topic.path("name").stringValue(null);
            if (name != null && topic.path(enabled).asBoolean(true)) {
                topics.addObject().put("name", name)
                        .put("type", topic.path("type").stringValue("DENY")).put("action", "NONE")
                        .put("detected", false);
            }
        }
        if (!topics.isEmpty()) {
            assessment.putObject("topicPolicy").set("topics", topics);
        }
    }

    private static boolean configured(JsonNode policy, String member) {
        return policy != null && policy.path(member).isArray() && !policy.path(member).isEmpty();
    }
}
