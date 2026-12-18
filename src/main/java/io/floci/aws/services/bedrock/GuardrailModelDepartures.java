package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where AWS departs from the guardrail shapes {@code tools/aws/regen_bedrock_shapes.py} generates from botocore 1.44.22,
 * as measured on {@code CreateGuardrail} in ap-northeast-1 on 2026-12-17 and 2026-12-18. Each departure names the shape
 * it adjusts and keeps whatever bound the model gives, so nothing here restates a limit:
 *
 * <ul>
 *   <li>More topics than {@code GuardrailTopicsConfig}'s maximum (31, probe H1), more examples on one topic than
 *   {@code GuardrailTopicExamples}'s (6, H4), a custom word longer than {@code GuardrailWordConfigTextString}'s
 *   (101 characters, E15) and more regexes than {@code GuardrailRegexesConfig}'s (31, 50 and 100, measured by the
 *   aws-emulator-evaluation-suite check {@code guardrail-regexes-over-max-count-rejected}, which also has 30 accepted)
 *   are answered with AWS's own quota messages, not the model's length violation. The check leaves those maximums out
 *   and {@link #checkQuotas} answers them, after the model's violations.</li>
 *   <li>A topic of type {@code ALLOW} is accepted: AWS lists the topic types as {@code [ALLOW, DENY]} (E13), botocore
 *   as {@code DENY} alone.</li>
 *   <li>A list of content filters over its size quotes each filter's {@code type}, {@code inputStrength} and
 *   {@code outputStrength} as {@code *** REDACTED ***} (H2), though the model does not mark their shapes sensitive.</li>
 *   <li>An enum violation lists the values in the order AWS listed them where that order was measured: the PII entity
 *   types (E2) and the filter strengths (aws-emulator-evaluation-suite check
 *   {@code create-guardrail-prompt-attack-input-strength-outside-enum-rejected}). Neither order follows a rule Floci
 *   could derive, so {@link #AWS_ENUM_ORDER} holds them; only the model's own values are listed, and any the model has
 *   that AWS did not list follow in the model's order.</li>
 * </ul>
 */
final class GuardrailModelDepartures {

    private static final String VALIDATION_EXCEPTION = "ValidationException";

    private static final String TOPICS = "GuardrailTopicsConfig";
    private static final String EXAMPLES = "GuardrailTopicExamples";
    private static final String WORD_TEXT = "GuardrailWordConfigTextString";
    private static final String REGEXES = "GuardrailRegexesConfig";
    private static final String TOPIC_TYPE = "GuardrailTopicType";
    private static final String ALLOW = "ALLOW";

    private static final String TOO_MANY_TOPICS = "Number of topics in topic policy exceeds quota limit.";
    private static final String TOO_MANY_EXAMPLES = "Number of examples in topic policy exceeds quota limit.";
    private static final String WORD_TOO_LONG = "The custom word length in this Word policy exceeds quota limit.";
    private static final String TOO_MANY_REGEXES =
            "Number of regexes in sensitive information policy exceeds quota limit.";

    /** The enums whose order AWS was measured listing, each in that order. */
    private static final Map<String, List<String>> AWS_ENUM_ORDER = Map.of(
            "GuardrailFilterStrength", List.of("HIGH", "LOW", "MEDIUM", "NONE"),
            "GuardrailPiiEntityType", List.of("US_INDIVIDUAL_TAX_IDENTIFICATION_NUMBER", "US_BANK_ROUTING_NUMBER",
                    "MAC_ADDRESS", "AWS_ACCESS_KEY", "VEHICLE_IDENTIFICATION_NUMBER", "CREDIT_DEBIT_CARD_EXPIRY", "NAME",
                    "CA_HEALTH_NUMBER", "UK_UNIQUE_TAXPAYER_REFERENCE_NUMBER", "INTERNATIONAL_BANK_ACCOUNT_NUMBER",
                    "CREDIT_DEBIT_CARD_CVV", "PHONE", "URL", "UK_NATIONAL_INSURANCE_NUMBER",
                    "UK_NATIONAL_HEALTH_SERVICE_NUMBER", "DRIVER_ID", "AWS_SECRET_KEY", "ADDRESS", "US_PASSPORT_NUMBER",
                    "PIN", "USERNAME", "US_SOCIAL_SECURITY_NUMBER", "LICENSE_PLATE", "SWIFT_CODE", "PASSWORD",
                    "IP_ADDRESS", "EMAIL", "US_BANK_ACCOUNT_NUMBER", "CREDIT_DEBIT_CARD_NUMBER",
                    "CA_SOCIAL_INSURANCE_NUMBER", "AGE"));

    private GuardrailModelDepartures() {
    }

    /** {@code shapes}, the generated ones, adjusted to what AWS was measured to answer. */
    static void apply(ObjectNode shapes) {
        for (String quota : new String[] {TOPICS, EXAMPLES, WORD_TEXT, REGEXES}) {
            ((ObjectNode) shapes.get(quota)).remove("max");
        }
        ArrayNode topicTypes = (ArrayNode) shapes.get(TOPIC_TYPE).get("enum");
        boolean listed = false;
        for (JsonNode type : topicTypes) {
            listed |= ALLOW.equals(type.stringValue(null));
        }
        if (!listed) {
            topicTypes.insert(0, ALLOW);
        }
        for (String redacted : new String[] {"GuardrailContentFilterType", "GuardrailFilterStrength"}) {
            ((ObjectNode) shapes.get(redacted)).put("sensitive", true);
        }
        AWS_ENUM_ORDER.forEach((shape, awsOrder) -> reorder((ArrayNode) shapes.get(shape).get("enum"), awsOrder));
    }

    /** Lists {@code values} in {@code awsOrder}, the ones AWS did not list after them in their own order. */
    private static void reorder(ArrayNode values, List<String> awsOrder) {
        Set<String> model = new LinkedHashSet<>();
        values.forEach(value -> model.add(value.stringValue(null)));
        List<String> ordered = new ArrayList<>();
        for (String value : awsOrder) {
            if (model.remove(value)) {
                ordered.add(value);
            }
        }
        ordered.addAll(model);
        values.removeAll();
        ordered.forEach(values::add);
    }

    /**
     * Refuses {@code request} when it goes over a quota AWS answers with its own message, the generated maximums read
     * from {@code generated}. The policies come in the model's order: topics, words, then regexes.
     */
    static void checkQuotas(JsonNode generated, JsonNode request) {
        JsonNode topics = request.path("topicPolicyConfig").path("topicsConfig");
        if (topics.size() > max(generated, TOPICS)) {
            throw invalid(TOO_MANY_TOPICS);
        }
        for (JsonNode topic : topics) {
            if (topic.path("examples").size() > max(generated, EXAMPLES)) {
                throw invalid(TOO_MANY_EXAMPLES);
            }
        }
        for (JsonNode word : request.path("wordPolicyConfig").path("wordsConfig")) {
            String text = word.path("text").stringValue(null);
            if (text != null && text.codePointCount(0, text.length()) > max(generated, WORD_TEXT)) {
                throw invalid(WORD_TOO_LONG);
            }
        }
        if (request.path("sensitiveInformationPolicyConfig").path("regexesConfig").size() > max(generated, REGEXES)) {
            throw invalid(TOO_MANY_REGEXES);
        }
    }

    private static long max(JsonNode generated, String shape) {
        return JsonNodes.asLong(generated.path(shape).path("max"), Long.MAX_VALUE);
    }

    private static AwsException invalid(String message) {
        return new AwsException(VALIDATION_EXCEPTION, message, 400);
    }
}
