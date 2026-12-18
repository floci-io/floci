package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The rules {@code CreateGuardrail} and {@code UpdateGuardrail} hold a guardrail's policies to that the AWS model does
 * not state. Each rule, its message and the cases AWS accepts were measured on AWS in ap-northeast-1 on 2026-12-17,
 * the {@code RELEVANCE} threshold on 2026-12-18. Every refusal is a 400 {@code ValidationException}, answered the same
 * on both operations.
 *
 * <p>A member of the wrong JSON type is passed over here: what the model says about it is not this class's to answer.
 * The contextual grounding threshold rule was measured with two filters breaking it, and AWS names each in list order,
 * one message per line. Every other rule was only measured breaking one at a time, so when several break, the one
 * answered is Floci's choice: the policies in the order the model lists them, and inside a policy the rules on one
 * entry before the uniqueness of the list.
 */
final class GuardrailPolicyRules {

    private static final String VALIDATION_EXCEPTION = "ValidationException";

    /**
     * The members that hold a policy. {@code crossRegionConfig} is not one. A member counts only as an object, the one
     * form the service stores as a policy.
     */
    private static final List<String> POLICY_MEMBERS = List.of("topicPolicyConfig", "contentPolicyConfig",
            "wordPolicyConfig", "sensitiveInformationPolicyConfig", "contextualGroundingPolicyConfig",
            "automatedReasoningPolicyConfig");

    /**
     * The longest custom word, {@code GuardrailWordConfigTextString}'s maximum in the AWS model. AWS answers a longer
     * word with a quota message of its own rather than the model's length violation.
     */
    private static final int WORD_MAX = 100;

    private static final String NO_POLICY = "Guardrail must have at least one policy.";
    private static final String DUPLICATE_TOPIC = "Topic policy topic names are not unique.";
    private static final String PROMPT_ATTACK_OUTPUT =
            "PROMPT ATTACK content filter strength for response must be NONE.";
    private static final String DUPLICATE_FILTER = "Content policy must not include duplicate filters.";
    private static final String WORD_TOO_LONG = "The custom word length in this Word policy exceeds quota limit.";
    private static final String DUPLICATE_WORD = "Custom words cannot have case-insensitive duplicates.";
    private static final String DUPLICATE_PII = "The PII entity configs cannot have duplicates.";
    private static final String INVALID_REGEX = "Regex pattern is invalid.";
    private static final String DUPLICATE_REGEX = "All regex names must be unique.";

    /**
     * The message for a contextual grounding filter whose {@code threshold} is 1 or more, by filter type. The Bedrock
     * user guide allows a threshold of grounding and relevance between 0 and 0.99.
     */
    private static final Map<String, String> THRESHOLD_MESSAGES = Map.of(
            "GROUNDING", "The Contextual Grounding policy grounding threshold cannot be greater than or equal to 1.",
            "RELEVANCE", "The Contextual Grounding policy relevance threshold cannot be greater than or equal to 1.");

    private GuardrailPolicyRules() {
    }

    /** Refuses {@code request}, a create or update body, when its policies break a rule. */
    static void check(JsonNode request) {
        if (POLICY_MEMBERS.stream().noneMatch(member -> request.path(member).isObject())) {
            throw invalid(NO_POLICY);
        }
        JsonNode topics = request.path("topicPolicyConfig").path("topicsConfig");
        requireUnique(topics, "name", false, DUPLICATE_TOPIC);
        checkContentFilters(request.path("contentPolicyConfig").path("filtersConfig"));
        checkWords(request.path("wordPolicyConfig").path("wordsConfig"));
        JsonNode sensitiveInformation = request.path("sensitiveInformationPolicyConfig");
        requireUnique(sensitiveInformation.path("piiEntitiesConfig"), "type", false, DUPLICATE_PII);
        checkRegexes(sensitiveInformation.path("regexesConfig"));
        checkGrounding(request.path("contextualGroundingPolicyConfig").path("filtersConfig"));
    }

    private static void checkContentFilters(JsonNode filters) {
        for (JsonNode filter : filters) {
            if ("PROMPT_ATTACK".equals(text(filter, "type")) && filter.path("outputStrength").isString()
                    && !"NONE".equals(text(filter, "outputStrength"))) {
                throw invalid(PROMPT_ATTACK_OUTPUT);
            }
        }
        requireUnique(filters, "type", false, DUPLICATE_FILTER);
    }

    private static void checkWords(JsonNode words) {
        for (JsonNode word : words) {
            String text = text(word, "text");
            if (text != null && text.codePointCount(0, text.length()) > WORD_MAX) {
                throw invalid(WORD_TOO_LONG);
            }
        }
        requireUnique(words, "text", true, DUPLICATE_WORD);
    }

    /** A pattern counts as invalid when it does not compile; only {@code (} and {@code [a-} were measured. */
    private static void checkRegexes(JsonNode regexes) {
        for (JsonNode regex : regexes) {
            String pattern = text(regex, "pattern");
            if (pattern == null) {
                continue;
            }
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException ignored) {
                // The syntax error itself is not part of AWS's answer.
                throw invalid(INVALID_REGEX);
            }
        }
        requireUnique(regexes, "name", false, DUPLICATE_REGEX);
    }

    /** Every filter over its threshold is named, in list order, one message per line. */
    private static void checkGrounding(JsonNode filters) {
        StringJoiner messages = new StringJoiner("\n");
        for (JsonNode filter : filters) {
            String type = text(filter, "type");
            String message = type == null ? null : THRESHOLD_MESSAGES.get(type);
            JsonNode threshold = filter.path("threshold");
            if (message != null && threshold.isNumber() && threshold.doubleValue() >= 1) {
                messages.add(message);
            }
        }
        if (messages.length() > 0) {
            throw invalid(messages.toString());
        }
    }

    private static void requireUnique(JsonNode entries, String member, boolean ignoreCase, String message) {
        Set<String> seen = new HashSet<>();
        for (JsonNode entry : entries) {
            String value = text(entry, member);
            if (value != null && !seen.add(ignoreCase ? value.toLowerCase(Locale.ROOT) : value)) {
                throw invalid(message);
            }
        }
    }

    private static String text(JsonNode entry, String member) {
        JsonNode value = entry.path(member);
        return value.isString() ? value.stringValue() : null;
    }

    private static AwsException invalid(String message) {
        return new AwsException(VALIDATION_EXCEPTION, message, 400);
    }
}
