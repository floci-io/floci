package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.kms.KmsService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code CreateGuardrail} and {@code UpdateGuardrail} checked against the AWS model's constraints, generated from
 * botocore, and the places AWS departs from that model. Every message is the one AWS answered in ap-northeast-1 on
 * 2026-12-17 and 2026-12-18; the probe ids (E1, H2, N1, ...) are the ones in that measurement.
 */
class BedrockGuardrailModelServiceTest {

    private static final String REGION = "us-east-1";

    /** One content filter giving only its type and strengths, as AWS quoted it inside the list in H2. */
    private static final String QUOTED_FILTER = "GuardrailContentFilterConfig(type=*** REDACTED ***, "
            + "inputStrength=*** REDACTED ***, outputStrength=*** REDACTED ***, inputModalities=*** REDACTED ***, "
            + "outputModalities=*** REDACTED ***, inputAction=*** REDACTED ***, outputAction=*** REDACTED ***, "
            + "inputEnabled=null, outputEnabled=null)";

    /** E2: the values AWS listed, in the order it listed them, which is not the model's. */
    private static final List<String> AWS_PII_TYPES = List.of("US_INDIVIDUAL_TAX_IDENTIFICATION_NUMBER",
            "US_BANK_ROUTING_NUMBER", "MAC_ADDRESS", "AWS_ACCESS_KEY", "VEHICLE_IDENTIFICATION_NUMBER",
            "CREDIT_DEBIT_CARD_EXPIRY", "NAME", "CA_HEALTH_NUMBER", "UK_UNIQUE_TAXPAYER_REFERENCE_NUMBER",
            "INTERNATIONAL_BANK_ACCOUNT_NUMBER", "CREDIT_DEBIT_CARD_CVV", "PHONE", "URL",
            "UK_NATIONAL_INSURANCE_NUMBER", "UK_NATIONAL_HEALTH_SERVICE_NUMBER", "DRIVER_ID", "AWS_SECRET_KEY",
            "ADDRESS", "US_PASSPORT_NUMBER", "PIN", "USERNAME", "US_SOCIAL_SECURITY_NUMBER", "LICENSE_PLATE",
            "SWIFT_CODE", "PASSWORD", "IP_ADDRESS", "EMAIL", "US_BANK_ACCOUNT_NUMBER", "CREDIT_DEBIT_CARD_NUMBER",
            "CA_SOCIAL_INSURANCE_NUMBER", "AGE");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private BedrockService service;

    @BeforeEach
    void setUp() {
        service = new BedrockService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), mapper, mock(KmsService.class));
    }

    private ObjectNode bare(String name) {
        return mapper.createObjectNode().put("name", name)
                .put("blockedInputMessaging", "input blocked").put("blockedOutputsMessaging", "output blocked");
    }

    private static ArrayNode topics(ObjectNode request) {
        return request.putObject("topicPolicyConfig").putArray("topicsConfig");
    }

    private static ObjectNode topic(ArrayNode topics, String name) {
        return topics.addObject().put("name", name).put("definition", "Investment advice").put("type", "DENY");
    }

    private static ArrayNode filters(ObjectNode request) {
        return request.putObject("contentPolicyConfig").putArray("filtersConfig");
    }

    private static ObjectNode filter(ArrayNode filters, String type) {
        return filters.addObject().put("type", type).put("inputStrength", "HIGH").put("outputStrength", "HIGH");
    }

    private AwsException createRefused(ObjectNode request) {
        AwsException error = assertThrows(AwsException.class, () -> service.createGuardrail(request, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.listGuardrails(null, null, null, REGION).items().isEmpty(), "nothing is stored");
        return error;
    }

    private void assertCreateRefused(ObjectNode request, String message) {
        assertEquals(message, createRefused(request).getMessage());
    }

    @Test
    void createRefusesATopicActionOutsideTheEnum() {
        // E1
        ObjectNode request = bare("topic-action");
        topic(topics(request), "Investments").put("inputAction", "FOO");

        assertCreateRefused(request, "1 validation error detected: Value at "
                + "'topicPolicyConfig.topicsConfig.1.member.inputAction' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [BLOCK, NONE]");
    }

    @Test
    void createRefusesAnUnknownPiiTypeListingEveryValueInAwsOrder() {
        // E2: AWS lists the values in an order of its own, which is not the model's.
        ObjectNode request = bare("pii-type");
        request.putObject("sensitiveInformationPolicyConfig").putArray("piiEntitiesConfig").addObject()
                .put("type", "FOO").put("action", "BLOCK");

        assertCreateRefused(request, "1 validation error detected: Value at "
                + "'sensitiveInformationPolicyConfig.piiEntitiesConfig.1.member.type' failed to satisfy constraint: "
                + "Member must satisfy enum value set: " + AWS_PII_TYPES);
    }

    @Test
    void createRefusesAnUnknownFilterStrengthListingEveryValueInAwsOrder() {
        // aws-emulator-evaluation-suite create-guardrail-prompt-attack-input-strength-outside-enum-rejected.
        ObjectNode request = bare("filter-strength");
        filters(request).addObject().put("type", "PROMPT_ATTACK").put("inputStrength", "EXTREME")
                .put("outputStrength", "NONE");

        assertCreateRefused(request, "1 validation error detected: Value at "
                + "'contentPolicyConfig.filtersConfig.1.member.inputStrength' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [HIGH, LOW, MEDIUM, NONE]");
    }

    @Test
    void createAnswersTwoModelViolationsTogether() {
        // E13
        ObjectNode request = bare("n".repeat(51));
        topic(topics(request), "Investments").put("type", "FOO");

        assertCreateRefused(request, "2 validation errors detected: Value at 'name' failed to satisfy constraint: "
                + "Member must have length less than or equal to 50; Value at "
                + "'topicPolicyConfig.topicsConfig.1.member.type' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [ALLOW, DENY]");
    }

    @Test
    void createRefusesAnEmptyWordList() {
        // E14
        ObjectNode request = bare("empty-words");
        request.putObject("wordPolicyConfig").putArray("wordsConfig");

        assertCreateRefused(request, "1 validation error detected: Value '[]' at 'wordPolicyConfig.wordsConfig' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 1");
    }

    @Test
    void createLeavesAnUnmeasuredListOfStructuresUnquoted() {
        // No probe has shown AWS quoting the PII entity list, so it is worded as a list nobody quotes.
        ObjectNode request = bare("empty-pii");
        request.putObject("sensitiveInformationPolicyConfig").putArray("piiEntitiesConfig");

        assertCreateRefused(request, "1 validation error detected: Value at "
                + "'sensitiveInformationPolicyConfig.piiEntitiesConfig' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1");
    }

    @Test
    void createRefusesAFilterWithoutItsOutputStrength() {
        // E16
        ObjectNode request = bare("no-output-strength");
        filters(request).addObject().put("type", "HATE").put("inputStrength", "HIGH");

        assertCreateRefused(request, "1 validation error detected: Value at "
                + "'contentPolicyConfig.filtersConfig.1.member.outputStrength' failed to satisfy constraint: "
                + "Member must not be null");
    }

    @Test
    void createQuotesEveryFilterOfAListOverItsSize() {
        // H2: the request also repeats two types, and the size is answered, not the duplicate.
        ObjectNode request = bare("seven-filters");
        ArrayNode filters = filters(request);
        for (String type : List.of("SEXUAL", "VIOLENCE", "HATE", "INSULTS", "MISCONDUCT", "SEXUAL", "VIOLENCE")) {
            filter(filters, type);
        }

        assertCreateRefused(request, "1 validation error detected: Value '"
                + Collections.nCopies(7, QUOTED_FILTER) + "' at 'contentPolicyConfig.filtersConfig' failed to satisfy constraint: "
                + "Member must have length less than or equal to 6");
    }

    @Test
    void createQuotesAPresentFlagAsItsValue() {
        // Not measured: a flag AWS was not sent is null, so a sent one is written as its value.
        ObjectNode request = bare("flag-quoted");
        ArrayNode filters = filters(request);
        List<String> quoted = new ArrayList<>();
        for (String type : List.of("SEXUAL", "VIOLENCE", "HATE", "INSULTS", "MISCONDUCT", "PROMPT_ATTACK", "HATE")) {
            filter(filters, type).put("inputEnabled", true).put("outputEnabled", false);
            quoted.add(QUOTED_FILTER.replace("inputEnabled=null, outputEnabled=null",
                    "inputEnabled=true, outputEnabled=false"));
        }

        assertCreateRefused(request, "1 validation error detected: Value '" + quoted
                + "' at 'contentPolicyConfig.filtersConfig' failed to satisfy constraint: "
                + "Member must have length less than or equal to 6");
    }

    @Test
    void createRefusesANullFilterAsAModelViolation() {
        // N1: AWS answers a 500 InternalServerException here. Floci answers the model's 400 instead.
        ObjectNode request = bare("null-filter");
        ArrayNode filters = filters(request);
        filter(filters, "HATE");
        filters.addNull();

        assertCreateRefused(request, "1 validation error detected: Value '[" + QUOTED_FILTER + ", null]' at "
                + "'contentPolicyConfig.filtersConfig' failed to satisfy constraint: "
                + "Member must satisfy constraint: [Member must not be null]");
    }

    @Test
    void createAnswersTheModelBeforeThePolicyRules() {
        ObjectNode request = bare("model-first");
        ArrayNode topics = topics(request);
        topic(topics, "Investments");
        topic(topics, "Investments").put("outputAction", "FOO");

        assertCreateRefused(request, "1 validation error detected: Value at "
                + "'topicPolicyConfig.topicsConfig.2.member.outputAction' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [BLOCK, NONE]");
    }

    @Test
    void createRefusesMoreTopicsThanTheQuota() {
        // H1: AWS answers its quota message, not the model's length violation.
        ObjectNode request = bare("many-topics");
        ArrayNode topics = topics(request);
        for (int i = 0; i < 31; i++) {
            topic(topics, "Topic" + i);
        }

        assertCreateRefused(request, "Number of topics in topic policy exceeds quota limit.");
    }

    @Test
    void createAcceptsTopicsAtTheQuota() {
        ObjectNode request = bare("topics-at-quota");
        ArrayNode topics = topics(request);
        for (int i = 0; i < 30; i++) {
            topic(topics, "Topic" + i);
        }

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @Test
    void createRefusesMoreExamplesOnATopicThanTheQuota() {
        // H4
        ObjectNode request = bare("many-examples");
        ArrayNode examples = topic(topics(request), "Investments").putArray("examples");
        for (int i = 0; i < 6; i++) {
            examples.add("example " + i);
        }

        assertCreateRefused(request, "Number of examples in topic policy exceeds quota limit.");
    }

    @Test
    void createAcceptsExamplesAtTheQuota() {
        ObjectNode request = bare("examples-at-quota");
        ArrayNode examples = topic(topics(request), "Investments").putArray("examples");
        for (int i = 0; i < 5; i++) {
            examples.add("example " + i);
        }

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @Test
    void createAcceptsElevenRegexes() {
        // H3: the only count over ten AWS was sent; botocore 1.44.22 allows thirty.
        assertDoesNotThrow(() -> service.createGuardrail(withRegexes("eleven-regexes", 11), REGION));
    }

    @Test
    void createRefusesMoreRegexesThanTheQuota() {
        // aws-emulator-evaluation-suite guardrail-regexes-over-max-count-rejected: 31, 50 and 100 measured.
        assertCreateRefused(withRegexes("many-regexes", 31),
                "Number of regexes in sensitive information policy exceeds quota limit.");
    }

    @Test
    void createAcceptsRegexesAtTheQuota() {
        // The same check: thirty accepted and stored.
        assertDoesNotThrow(() -> service.createGuardrail(withRegexes("regexes-at-quota", 30), REGION));
    }

    private ObjectNode withRegexes(String name, int count) {
        ObjectNode request = bare(name);
        ArrayNode regexes = request.putObject("sensitiveInformationPolicyConfig").putArray("regexesConfig");
        for (int i = 0; i < count; i++) {
            regexes.addObject().put("name", "r" + i).put("pattern", "ORD-" + i).put("action", "ANONYMIZE");
        }
        return request;
    }

    @Test
    void createAcceptsAnAllowTopic() {
        // E13 lists ALLOW among AWS's topic types; botocore 1.44.22 has DENY only.
        ObjectNode request = bare("allow-topic");
        topic(topics(request), "Investments").put("type", "ALLOW");

        Guardrail created = assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
        assertEquals("ALLOW", created.getTopicPolicy().path("topics").path(0).path("type").stringValue());
    }

    @Test
    void createAnswersAWrongJsonTypeAsASerializationError() {
        ObjectNode request = bare("wrong-type");
        request.put("description", 5);
        topic(topics(request), "Investments");

        AwsException error = assertThrows(AwsException.class, () -> service.createGuardrail(request, REGION));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void updateRefusesATopicActionOutsideTheEnumAndKeepsTheDraft() {
        // U2
        ObjectNode valid = bare("update-model");
        topic(topics(valid), "Investments");
        Guardrail created = service.createGuardrail(valid, REGION);
        ObjectNode update = bare("update-model");
        update.put("blockedInputMessaging", "changed");
        topic(topics(update), "Investments").put("inputAction", "FOO");

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateGuardrail(created.getGuardrailId(), update, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at "
                + "'topicPolicyConfig.topicsConfig.1.member.inputAction' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [BLOCK, NONE]", error.getMessage());
        assertEquals("input blocked",
                service.getGuardrail(created.getGuardrailId(), null, REGION).getBlockedInputMessaging());
    }

    @Test
    void updateRefusesMoreTopicsThanTheQuota() {
        ObjectNode valid = bare("update-quota");
        topic(topics(valid), "Investments");
        Guardrail created = service.createGuardrail(valid, REGION);
        ObjectNode update = bare("update-quota");
        ArrayNode topics = topics(update);
        for (int i = 0; i < 31; i++) {
            topic(topics, "Topic" + i);
        }

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateGuardrail(created.getGuardrailId(), update, REGION));
        assertEquals("Number of topics in topic policy exceeds quota limit.", error.getMessage());
    }

    @Test
    void updateChecksTheIdentifierItsPathBinds() {
        ObjectNode update = bare("update-identifier");
        topic(topics(update), "Investments");

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateGuardrail("NOT_AN_ID", update, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().startsWith(
                "1 validation error detected: Value at 'guardrailIdentifier' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: "), error.getMessage());
    }
}
