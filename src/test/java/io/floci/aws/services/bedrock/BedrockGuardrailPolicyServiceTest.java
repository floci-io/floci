package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.kms.KmsService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The guardrail policy rules AWS applies on {@code CreateGuardrail} and {@code UpdateGuardrail} that the AWS model
 * does not state. Each refusal and each accepted case was measured on AWS in ap-northeast-1 on 2026-12-17; the
 * probe ids (E3, U1, ...) are the ones in that measurement; R1 to R4 were measured on 2026-12-18. AWS reports every
 * contextual grounding filter over its threshold, in list order, one message per line (R3, R4). Otherwise only one
 * rule was ever measured at a time, so the order pinned here is Floci's own: the policies in the order the AWS model
 * lists them, and inside a policy the rules on one entry before the uniqueness of the list.
 */
class BedrockGuardrailPolicyServiceTest {

    private static final String REGION = "us-east-1";
    // AWS's wording, written here on its own so a wrong message in GuardrailPolicyRules fails these tests.
    private static final String GROUNDING_THRESHOLD =
            "The Contextual Grounding policy grounding threshold cannot be greater than or equal to 1.";
    private static final String RELEVANCE_THRESHOLD =
            "The Contextual Grounding policy relevance threshold cannot be greater than or equal to 1.";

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

    private ObjectNode withWords(String name, String... words) {
        ObjectNode request = bare(name);
        ArrayNode list = request.putObject("wordPolicyConfig").putArray("wordsConfig");
        for (String word : words) {
            list.addObject().put("text", word);
        }
        return request;
    }

    private static ArrayNode topics(ObjectNode request) {
        return request.putObject("topicPolicyConfig").putArray("topicsConfig");
    }

    private static ArrayNode filters(ObjectNode request) {
        return request.putObject("contentPolicyConfig").putArray("filtersConfig");
    }

    private static ObjectNode filter(ArrayNode filters, String type, String inputStrength, String outputStrength) {
        return filters.addObject().put("type", type).put("inputStrength", inputStrength)
                .put("outputStrength", outputStrength);
    }

    private static ArrayNode regexes(ObjectNode request) {
        return request.putObject("sensitiveInformationPolicyConfig").putArray("regexesConfig");
    }

    private static ArrayNode groundingFilters(ObjectNode request) {
        return request.putObject("contextualGroundingPolicyConfig").putArray("filtersConfig");
    }

    private void assertCreateRefused(ObjectNode request, String message) {
        AwsException error = assertThrows(AwsException.class, () -> service.createGuardrail(request, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());
        assertTrue(service.listGuardrails(null, null, null, REGION).items().isEmpty(), "nothing is stored");
    }

    @Test
    void createRefusesAGuardrailWithoutAnyPolicy() {
        // E19
        assertCreateRefused(bare("no-policy"), "Guardrail must have at least one policy.");
    }

    @Test
    void createRefusesACrossRegionConfigAsTheOnlyMember() {
        ObjectNode request = bare("cross-region-only");
        request.putObject("crossRegionConfig").put("guardrailProfileIdentifier", "us.guardrail.v1:0");

        assertCreateRefused(request, "Guardrail must have at least one policy.");
    }

    @Test
    void createRefusesPolicyMembersThatAreNotObjectsBeforeThePolicyRules() {
        // The model's type check answers first, so such a member never reaches the no-policy rule.
        ObjectNode request = bare("not-objects");
        request.putArray("wordPolicyConfig");
        request.put("topicPolicyConfig", "topics");

        AwsException error = assertThrows(AwsException.class, () -> service.createGuardrail(request, REGION));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(service.listGuardrails(null, null, null, REGION).items().isEmpty(), "nothing is stored");
    }

    @ParameterizedTest
    @ValueSource(strings = {"topicPolicyConfig", "contentPolicyConfig", "wordPolicyConfig",
            "sensitiveInformationPolicyConfig", "contextualGroundingPolicyConfig", "automatedReasoningPolicyConfig"})
    void createCountsEachPolicyMemberAsAPolicy(String member) {
        ObjectNode request = bare("one-" + member.length());
        switch (member) {
            case "topicPolicyConfig" -> topics(request).addObject().put("name", "Investments")
                    .put("definition", "Investment advice").put("type", "DENY");
            case "contentPolicyConfig" -> filter(filters(request), "HATE", "HIGH", "HIGH");
            case "wordPolicyConfig" -> request.putObject(member).putArray("wordsConfig").addObject().put("text", "w");
            case "sensitiveInformationPolicyConfig" -> request.putObject(member).putArray("piiEntitiesConfig")
                    .addObject().put("type", "EMAIL").put("action", "BLOCK");
            case "contextualGroundingPolicyConfig" -> groundingFilters(request).addObject()
                    .put("type", "GROUNDING").put("threshold", 0.5);
            default -> request.putObject(member).putArray("policies")
                    .add("arn:aws:bedrock:us-east-1:000000000000:automated-reasoning-policy/abcdefghijkl");
        }

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", "[a-"})
    void createRefusesARegexThatDoesNotCompile(String pattern) {
        // E3, E4
        ObjectNode request = bare("bad-regex");
        regexes(request).addObject().put("name", "ids").put("pattern", pattern).put("action", "BLOCK");

        assertCreateRefused(request, "Regex pattern is invalid.");
    }

    @Test
    void createRefusesAPromptAttackFilterThatFiltersResponses() {
        // E5
        ObjectNode request = bare("prompt-attack");
        filter(filters(request), "PROMPT_ATTACK", "HIGH", "HIGH");

        assertCreateRefused(request, "PROMPT ATTACK content filter strength for response must be NONE.");
    }

    @Test
    void createAcceptsAPromptAttackFilterWithNoResponseStrength() {
        ObjectNode request = bare("prompt-attack-none");
        filter(filters(request), "PROMPT_ATTACK", "HIGH", "NONE");

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @Test
    void createRefusesTwoContentFiltersOfOneType() {
        // E6
        ObjectNode request = bare("duplicate-filter");
        ArrayNode filters = filters(request);
        filter(filters, "HATE", "HIGH", "HIGH");
        filter(filters, "HATE", "LOW", "LOW");

        assertCreateRefused(request, "Content policy must not include duplicate filters.");
    }

    @Test
    void createRefusesTwoPiiEntityConfigsOfOneType() {
        // E7
        ObjectNode request = bare("duplicate-pii");
        ArrayNode pii = request.putObject("sensitiveInformationPolicyConfig").putArray("piiEntitiesConfig");
        pii.addObject().put("type", "EMAIL").put("action", "BLOCK");
        pii.addObject().put("type", "EMAIL").put("action", "ANONYMIZE");

        assertCreateRefused(request, "The PII entity configs cannot have duplicates.");
    }

    @Test
    void createAcceptsAPiiEntityWithActionNoneAndInputActionBlock() {
        // E17
        ObjectNode request = bare("pii-none-block");
        request.putObject("sensitiveInformationPolicyConfig").putArray("piiEntitiesConfig").addObject()
                .put("type", "EMAIL").put("action", "NONE").put("inputAction", "BLOCK");

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @Test
    void createRefusesCustomWordsThatDifferOnlyInCase() {
        // E8
        assertCreateRefused(withWords("duplicate-word", "Forbidden", "forbidden"),
                "Custom words cannot have case-insensitive duplicates.");
    }

    @Test
    void createAcceptsDistinctCustomWords() {
        assertDoesNotThrow(() -> service.createGuardrail(withWords("distinct-words", "forbid", "forbidden"),
                REGION));
    }

    @Test
    void createRefusesACustomWordOverTheQuota() {
        // E15: AWS answers this with its own message, not a Smithy length violation.
        assertCreateRefused(withWords("long-word", "w".repeat(101)),
                "The custom word length in this Word policy exceeds quota limit.");
    }

    @Test
    void createAcceptsACustomWordAtTheQuota() {
        assertDoesNotThrow(() -> service.createGuardrail(withWords("word-at-quota", "w".repeat(100)), REGION));
    }

    @Test
    void createAcceptsAWordWithBothDirectionsDisabled() {
        // E18
        ObjectNode request = bare("word-disabled");
        request.putObject("wordPolicyConfig").putArray("wordsConfig").addObject().put("text", "quiet")
                .put("inputEnabled", false).put("outputEnabled", false);

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @Test
    void createRefusesTwoTopicsOfOneName() {
        // E9
        ObjectNode request = bare("duplicate-topic");
        ArrayNode topics = topics(request);
        topics.addObject().put("name", "Investments").put("definition", "one").put("type", "DENY");
        topics.addObject().put("name", "Investments").put("definition", "two").put("type", "DENY");

        assertCreateRefused(request, "Topic policy topic names are not unique.");
    }

    @Test
    void createRefusesTwoRegexesOfOneName() {
        // E10
        ObjectNode request = bare("duplicate-regex");
        ArrayNode regexes = regexes(request);
        regexes.addObject().put("name", "ids").put("pattern", "[0-9]+").put("action", "BLOCK");
        regexes.addObject().put("name", "ids").put("pattern", "[a-z]+").put("action", "BLOCK");

        assertCreateRefused(request, "All regex names must be unique.");
    }

    @ParameterizedTest
    @ValueSource(doubles = {1.0, 1.5})
    void createRefusesAGroundingThresholdOfOneOrMore(double threshold) {
        // E11
        ObjectNode request = bare("grounding-one");
        groundingFilters(request).addObject().put("type", "GROUNDING").put("threshold", threshold);

        assertCreateRefused(request, GROUNDING_THRESHOLD);
    }

    @Test
    void createAcceptsAGroundingThresholdJustUnderOne() {
        // E12
        ObjectNode request = bare("grounding-under-one");
        groundingFilters(request).addObject().put("type", "GROUNDING").put("threshold", 0.99);

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @ParameterizedTest
    @ValueSource(doubles = {1.0, 1.5})
    void createRefusesARelevanceThresholdOfOneOrMore(double threshold) {
        // R1
        ObjectNode request = bare("relevance-one");
        groundingFilters(request).addObject().put("type", "RELEVANCE").put("threshold", threshold);

        assertCreateRefused(request, RELEVANCE_THRESHOLD);
    }

    @Test
    void createAcceptsARelevanceThresholdJustUnderOne() {
        // R2
        ObjectNode request = bare("relevance-under-one");
        groundingFilters(request).addObject().put("type", "RELEVANCE").put("threshold", 0.99);

        assertDoesNotThrow(() -> service.createGuardrail(request, REGION));
    }

    @Test
    void createReportsEveryGroundingFilterOverTheThresholdInListOrder() {
        // R3
        ObjectNode request = bare("grounding-then-relevance");
        ArrayNode filters = groundingFilters(request);
        filters.addObject().put("type", "GROUNDING").put("threshold", 1.0);
        filters.addObject().put("type", "RELEVANCE").put("threshold", 1.0);

        assertCreateRefused(request, GROUNDING_THRESHOLD + "\n" + RELEVANCE_THRESHOLD);
    }

    @Test
    void createReportsARelevanceFilterListedFirstBeforeTheGroundingFilter() {
        // R4
        ObjectNode request = bare("relevance-then-grounding");
        ArrayNode filters = groundingFilters(request);
        filters.addObject().put("type", "RELEVANCE").put("threshold", 1.0);
        filters.addObject().put("type", "GROUNDING").put("threshold", 1.0);

        assertCreateRefused(request, RELEVANCE_THRESHOLD + "\n" + GROUNDING_THRESHOLD);
    }

    @Test
    void createReportsTheEarlierPolicyWhenTwoPoliciesBreakARule() {
        ObjectNode request = bare("two-policies");
        ArrayNode filters = filters(request);
        filter(filters, "HATE", "HIGH", "HIGH");
        filter(filters, "HATE", "HIGH", "HIGH");
        ArrayNode topics = topics(request);
        topics.addObject().put("name", "Investments").put("definition", "one").put("type", "DENY");
        topics.addObject().put("name", "Investments").put("definition", "two").put("type", "DENY");

        assertCreateRefused(request, "Topic policy topic names are not unique.");
    }

    @Test
    void createReportsARuleOnOneEntryBeforeTheUniquenessOfTheList() {
        ObjectNode request = bare("entry-before-list");
        ArrayNode filters = filters(request);
        filter(filters, "HATE", "HIGH", "HIGH");
        filter(filters, "HATE", "HIGH", "HIGH");
        filter(filters, "PROMPT_ATTACK", "HIGH", "HIGH");

        assertCreateRefused(request, "PROMPT ATTACK content filter strength for response must be NONE.");
    }

    private Guardrail createValid(String name) {
        ObjectNode request = bare(name);
        topics(request).addObject().put("name", "Investments").put("definition", "Investment advice")
                .put("type", "DENY");
        return service.createGuardrail(request, REGION);
    }

    private void assertUpdateRefusedAndDraftUnchanged(Guardrail created, ObjectNode update, String message) {
        // created is the stored draft itself, so its values are read before the update.
        JsonNode topicPolicy = created.getTopicPolicy().deepCopy();
        Instant updatedAt = created.getUpdatedAt();
        AwsException error = assertThrows(AwsException.class,
                () -> service.updateGuardrail(created.getGuardrailId(), update, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(message, error.getMessage());

        Guardrail draft = service.getGuardrail(created.getGuardrailId(), null, REGION);
        assertEquals("input blocked", draft.getBlockedInputMessaging());
        assertEquals(topicPolicy, draft.getTopicPolicy());
        assertEquals(null, draft.getContentPolicy());
        assertEquals(null, draft.getSensitiveInformationPolicy());
        assertEquals(null, draft.getContextualGroundingPolicy());
        assertEquals(updatedAt, draft.getUpdatedAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", "[a-"})
    void updateRefusesARegexThatDoesNotCompileAndKeepsTheDraft(String pattern) {
        // U1
        Guardrail created = createValid("update-regex");
        ObjectNode update = bare("update-regex");
        update.put("blockedInputMessaging", "changed");
        regexes(update).addObject().put("name", "ids").put("pattern", pattern).put("action", "BLOCK");

        assertUpdateRefusedAndDraftUnchanged(created, update, "Regex pattern is invalid.");
    }

    @Test
    void updateRefusesAPromptAttackFilterThatFiltersResponsesAndKeepsTheDraft() {
        // U3
        Guardrail created = createValid("update-prompt");
        ObjectNode update = bare("update-prompt");
        update.put("blockedInputMessaging", "changed");
        filter(filters(update), "PROMPT_ATTACK", "HIGH", "MEDIUM");

        assertUpdateRefusedAndDraftUnchanged(created, update,
                "PROMPT ATTACK content filter strength for response must be NONE.");
    }

    @Test
    void updateRefusesTwoTopicsOfOneNameAndKeepsTheDraft() {
        // U4
        Guardrail created = createValid("update-topic");
        ObjectNode update = bare("update-topic");
        update.put("blockedInputMessaging", "changed");
        ArrayNode topics = topics(update);
        topics.addObject().put("name", "Crypto").put("definition", "one").put("type", "DENY");
        topics.addObject().put("name", "Crypto").put("definition", "two").put("type", "DENY");

        assertUpdateRefusedAndDraftUnchanged(created, update, "Topic policy topic names are not unique.");
    }

    @Test
    void updateRefusesARelevanceThresholdOfOneAndKeepsTheDraft() {
        Guardrail created = createValid("update-relevance");
        ObjectNode update = bare("update-relevance");
        update.put("blockedInputMessaging", "changed");
        groundingFilters(update).addObject().put("type", "RELEVANCE").put("threshold", 1.0);

        assertUpdateRefusedAndDraftUnchanged(created, update, RELEVANCE_THRESHOLD);
    }

    @Test
    void updateRefusesARequestWithoutAnyPolicyAndKeepsTheDraft() {
        Guardrail created = createValid("update-no-policy");
        ObjectNode update = bare("update-no-policy");
        update.put("blockedInputMessaging", "changed");

        assertUpdateRefusedAndDraftUnchanged(created, update, "Guardrail must have at least one policy.");
    }

    @Test
    void updateRefusesAPolicyMemberThatIsNotAnObjectAndKeepsTheDraft() {
        Guardrail created = createValid("update-not-object");
        Instant updatedAt = created.getUpdatedAt();
        ObjectNode update = bare("update-not-object");
        update.put("blockedInputMessaging", "changed");
        update.putArray("topicPolicyConfig");

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateGuardrail(created.getGuardrailId(), update, REGION));
        assertEquals("SerializationException", error.getErrorCode());
        Guardrail draft = service.getGuardrail(created.getGuardrailId(), null, REGION);
        assertEquals("input blocked", draft.getBlockedInputMessaging());
        assertEquals(updatedAt, draft.getUpdatedAt());
    }

    @Test
    void updateAppliesEveryOtherRuleAsCreateDoes() {
        Guardrail created = createValid("update-rules");
        ObjectNode duplicatePii = bare("update-rules");
        ArrayNode pii = duplicatePii.putObject("sensitiveInformationPolicyConfig").putArray("piiEntitiesConfig");
        pii.addObject().put("type", "NAME").put("action", "BLOCK");
        pii.addObject().put("type", "NAME").put("action", "BLOCK");

        assertUpdateRefusedAndDraftUnchanged(created, duplicatePii, "The PII entity configs cannot have duplicates.");
        assertUpdateRefusedAndDraftUnchanged(created, withWords("update-rules", "a", "A"),
                "Custom words cannot have case-insensitive duplicates.");
        assertUpdateRefusedAndDraftUnchanged(created, withWords("update-rules", "w".repeat(101)),
                "The custom word length in this Word policy exceeds quota limit.");
    }
}
