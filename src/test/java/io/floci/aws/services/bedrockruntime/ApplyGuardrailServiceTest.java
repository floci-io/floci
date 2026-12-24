package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.model.Guardrail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApplyGuardrailServiceTest {

    private static final String REGION = "us-east-1";
    private static final String GUARDRAIL_ARN = "arn:aws:bedrock:us-east-1:000000000000:guardrail/gr0000000001";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final BedrockService bedrock = mock(BedrockService.class);
    private ApplyGuardrailService service;

    @BeforeEach
    void setUp() {
        service = new ApplyGuardrailService(bedrock);
    }

    /** A stored guardrail anonymizing each (name, pattern) pair. */
    private String guardrailWithRegexes(String... namePatterns) {
        return guardrailActing("ANONYMIZE", namePatterns);
    }

    private String guardrailActing(String action, String... namePatterns) {
        ObjectNode policy = mapper.createObjectNode();
        ArrayNode regexes = policy.putArray("regexes");
        for (int i = 0; i < namePatterns.length; i += 2) {
            regexes.addObject().put("name", namePatterns[i]).put("pattern", namePatterns[i + 1])
                    .put("action", action);
        }
        return guardrailWith(policy);
    }

    /** A stored guardrail whose sensitive information policy is {@code policy}. */
    private String guardrailWith(ObjectNode policy) {
        return stored(guardrail -> guardrail.setSensitiveInformationPolicy(policy));
    }

    private String stored(Consumer<Guardrail> policies) {
        Guardrail guardrail = new Guardrail();
        guardrail.setGuardrailId("gr0000000001");
        guardrail.setGuardrailArn(GUARDRAIL_ARN);
        guardrail.setBlockedInputMessaging("in");
        guardrail.setBlockedOutputsMessaging("out");
        policies.accept(guardrail);
        when(bedrock.getGuardrail(any(), eq("DRAFT"), eq(REGION))).thenReturn(guardrail);
        return "gr0000000001";
    }

    private ObjectNode request(String source, String... texts) {
        ObjectNode request = mapper.createObjectNode().put("source", source);
        ArrayNode content = request.putArray("content");
        for (String text : texts) {
            content.addObject().putObject("text").put("text", text);
        }
        return request;
    }

    private static List<String> outputs(JsonNode response) {
        return response.path("outputs").valueStream().map(output -> output.path("text").stringValue()).toList();
    }

    private ObjectNode piiPolicy(ObjectNode... entities) {
        ObjectNode policy = mapper.createObjectNode();
        policy.putArray("piiEntities").addAll(List.of(entities));
        return policy;
    }

    private ObjectNode entity(String type, String action) {
        return mapper.createObjectNode().put("type", type).put("action", action);
    }

    private static int piiUnits(JsonNode response) {
        return response.path("usage").path("sensitiveInformationPolicyUnits").asInt();
    }

    @Test
    void aRequestWithoutSourceOrContentIsRefusedWithEveryViolation() {
        String id = guardrailWithRegexes("n", "x");

        AwsException error = assertThrows(AwsException.class,
                () -> service.apply(REGION, id, "DRAFT", mapper.createObjectNode().put("outputScope", "ALL")));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("3 validation errors detected: "
                + "Value null at 'source' failed to satisfy constraint: Member must not be null; "
                + "Value null at 'content' failed to satisfy constraint: Member must not be null; "
                + "Value 'ALL' at 'outputScope' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [INTERVENTIONS, FULL]", error.getMessage());
    }

    @Test
    void eachContentBlockIsMaskedOnItsOwn() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");

        JsonNode response = service.apply(REGION, id, "DRAFT", request("OUTPUT", "See TKT-1.", "Fine.", "TKT-22"));

        assertEquals(List.of("See {ticket}.", "Fine.", "{ticket}"), outputs(response));
    }

    @Test
    void overlappingMatchesAreMaskedWholeByTheEarliest() {
        String id = guardrailWithRegexes("code", "AB-[0-9]{4}", "digits", "[0-9]{6}");

        JsonNode response = service.apply(REGION, id, "DRAFT", request("OUTPUT", "Code AB-123456 here."));

        assertEquals(List.of("Code {code} here."), outputs(response));
    }

    @Test
    void groundingSourcesAndQueriesAreNotGuarded() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");
        ObjectNode request = request("INPUT");
        ArrayNode content = (ArrayNode) request.get("content");
        ObjectNode source = content.addObject().putObject("text").put("text", "TKT-1 source");
        source.putArray("qualifiers").add("grounding_source");
        content.addObject().putObject("text").put("text", "plain");

        JsonNode response = service.apply(REGION, id, "DRAFT", request);

        assertEquals("NONE", response.path("action").stringValue());
        JsonNode coverage = response.path("guardrailCoverage").path("textCharacters");
        assertEquals(5, coverage.path("guarded").asInt());
        assertEquals(17, coverage.path("total").asInt());
    }

    @Test
    void aTextBlockWithoutItsTextIsRefused() {
        String id = guardrailWithRegexes("n", "x");
        ObjectNode request = request("INPUT", "fine");
        ((ArrayNode) request.get("content")).addObject().putObject("text");

        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION, id, "DRAFT", request));

        assertEquals("1 validation error detected: Value null at 'content.2.member.text.text' failed to satisfy "
                + "constraint: Member must not be null", error.getMessage());
    }

    @Test
    void aZeroWidthMatchStillBlocks() {
        String id = guardrailActing("BLOCK", "secret", "(?=SECRET)");

        JsonNode response = service.apply(REGION, id, "DRAFT", request("INPUT", "The SECRET plan."));

        assertEquals(List.of("in"), outputs(response));
    }

    @Test
    void aRegexRunningPastItsDeadlineIsStopped() {
        ObjectNode policy = mapper.createObjectNode();
        policy.putArray("regexes").addObject().put("name", "slow").put("pattern", "y").put("action", "BLOCK");
        GuardrailTextMatcher matcher = new GuardrailTextMatcher(null, policy, "INPUT", false, System.nanoTime());

        AwsException error = assertThrows(AwsException.class, () -> matcher.match("x".repeat(70_000)));

        assertEquals(500, error.getHttpStatus());
    }

    @Test
    void aPiiEntityIsNotHeldToTheRegexDeadline() {
        ObjectNode policy = mapper.createObjectNode();
        policy.putArray("piiEntities").addObject().put("type", "EMAIL").put("action", "BLOCK");
        GuardrailTextMatcher matcher = new GuardrailTextMatcher(null, policy, "OUTPUT", false, System.nanoTime());

        matcher.match("x".repeat(70_000) + " casey@example.com");

        assertTrue(matcher.blocked());
    }

    @Test
    void anArnOfAnotherAccountIsNotTheStoredGuardrail() {
        String id = guardrailWithRegexes("n", "x");

        assertEquals("NONE", service.apply(REGION, GUARDRAIL_ARN, "DRAFT", request("INPUT", "hi"))
                .path("action").stringValue());
        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION,
                GUARDRAIL_ARN.replace(":000000000000:", ":111111111111:"), "DRAFT", request("INPUT", "hi")));
        assertEquals("The guardrail identifier or version provided in the request does not exist.",
                error.getMessage());
        assertEquals("gr0000000001", id);
    }

    @Test
    void contentThatIsNotAListIsRefused() {
        String id = guardrailWithRegexes("n", "x");
        ObjectNode request = mapper.createObjectNode().put("source", "INPUT");
        request.putObject("content").put("text", "hello");

        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION, id, "DRAFT", request));

        assertEquals("Invalid parameter at 'content' failed to satisfy constraint: 'Member must be a list'",
                error.getMessage());
    }

    @Test
    void anImageBlockAlongsideTextIsAccepted() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");
        ObjectNode request = request("OUTPUT", "TKT-1");
        ObjectNode image = ((ArrayNode) request.get("content")).addObject().putObject("image").put("format", "png");
        image.putObject("source").put("bytes", "iVBORw0KGgo=");

        JsonNode response = service.apply(REGION, id, "DRAFT", request);

        assertEquals(List.of("{ticket}"), outputs(response));
    }

    @Test
    void anImageWithNoBytesIsRefused() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");
        ObjectNode request = request("OUTPUT", "TKT-1");
        ObjectNode image = ((ArrayNode) request.get("content")).addObject().putObject("image").put("format", "png");
        image.putObject("source").put("bytes", "");

        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION, id, "DRAFT", request));

        assertEquals("1 validation error detected: Value at 'content.2.member.image.source.bytes' failed to satisfy "
                + "constraint: Member must have length greater than or equal to 1", error.getMessage());
    }

    @Test
    void aContentBlockSetsExactlyOneMember() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");
        String fails = "The input fails to satisfy the constraints specified by Amazon Bedrock.";
        ObjectNode empty = request("OUTPUT", "TKT-1");
        ((ArrayNode) empty.get("content")).addObject();
        ObjectNode both = request("OUTPUT");
        ObjectNode block = ((ArrayNode) both.get("content")).addObject();
        block.putObject("text").put("text", "x");
        block.putObject("image").put("format", "png").putObject("source").put("bytes", "iVBORw0KGgo=");
        ObjectNode noBytes = request("OUTPUT");
        ((ArrayNode) noBytes.get("content")).addObject().putObject("image").put("format", "png").putObject("source");

        for (ObjectNode request : List.of(empty, both, noBytes)) {
            AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION, id, "DRAFT", request));
            assertEquals(fails, error.getMessage());
        }
    }

    @Test
    void aMemberTheModelDoesNotNameIsIgnoredByTheUnionRule() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");
        ObjectNode request = request("OUTPUT");
        ObjectNode block = ((ArrayNode) request.get("content")).addObject();
        block.putObject("text").put("text", "TKT-1");
        block.put("future", 1);

        assertEquals(List.of("{ticket}"), outputs(service.apply(REGION, id, "DRAFT", request)));
    }

    @Test
    void theFullScopeReportsAWordFoundInAnyBlockOnlyAsFound() {
        ObjectNode words = mapper.createObjectNode();
        words.putArray("words").addObject().put("text", "foo");
        Guardrail guardrail = new Guardrail();
        guardrail.setGuardrailId("gr0000000002");
        guardrail.setGuardrailArn(GUARDRAIL_ARN.replace("/gr0000000001", "/gr0000000002"));
        guardrail.setBlockedInputMessaging("in");
        guardrail.setWordPolicy(words);
        when(bedrock.getGuardrail(eq("gr0000000002"), eq("DRAFT"), eq(REGION))).thenReturn(guardrail);
        ObjectNode request = request("INPUT", "a foo here", "nothing");
        request.put("outputScope", "FULL");

        JsonNode found = service.apply(REGION, "gr0000000002", "DRAFT", request).path("assessments").path(0)
                .path("wordPolicy").path("customWords");

        assertEquals(1, found.size());
        assertEquals(true, found.path(0).path("detected").asBoolean(false));
    }

    @Test
    void charactersAreCountedByCodePoint() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");

        JsonNode response = service.apply(REGION, id, "DRAFT", request("INPUT", "\uD83D\uDE00 hi"));

        assertEquals(4, response.path("guardrailCoverage").path("textCharacters").path("guarded").asInt());
    }

    @Test
    void anEntityAnonymizedOnlyThroughItsActionIsNotEvaluatedOnInput() {
        String id = guardrailWith(piiPolicy(entity("EMAIL", "ANONYMIZE")));

        JsonNode input = service.apply(REGION, id, "DRAFT", request("INPUT", "Mail a@example.com now."));
        assertEquals("NONE", input.path("action").stringValue());
        assertEquals(0, piiUnits(input));
        assertFalse(input.path("assessments").path(0).has("sensitiveInformationPolicy"));
        JsonNode output = service.apply(REGION, id, "DRAFT", request("OUTPUT", "Mail a@example.com now."));
        assertEquals(List.of("Mail {EMAIL} now."), outputs(output));
        assertEquals(1, piiUnits(output));
    }

    private static JsonNode firstPiiEntity(JsonNode response) {
        return response.path("assessments").path(0).path("sensitiveInformationPolicy").path("piiEntities").path(0);
    }

    @Test
    void anEntityWithOnlyActionNoneBlocksTheInput() {
        String id = guardrailWith(piiPolicy(entity("EMAIL", "NONE")));

        JsonNode input = service.apply(REGION, id, "DRAFT", request("INPUT", "Mail a@example.com now."));

        assertEquals("GUARDRAIL_INTERVENED", input.path("action").stringValue());
        assertEquals(List.of("in"), outputs(input));
        JsonNode entry = firstPiiEntity(input);
        assertEquals("BLOCKED", entry.path("action").stringValue());
        assertTrue(entry.path("detected").asBoolean());
    }

    @Test
    void anInputActionNoneDetectsWithoutIntervening() {
        String id = guardrailWith(piiPolicy(entity("EMAIL", "BLOCK").put("inputAction", "NONE")));

        JsonNode input = service.apply(REGION, id, "DRAFT", request("INPUT", "Mail a@example.com now."));

        assertEquals("NONE", input.path("action").stringValue());
        JsonNode entry = firstPiiEntity(input);
        assertEquals("NONE", entry.path("action").stringValue());
        assertTrue(entry.path("detected").asBoolean());
    }

    @Test
    void anInputActionAnonymizeMasksTheInput() {
        String id = guardrailWith(piiPolicy(entity("EMAIL", "ANONYMIZE").put("inputAction", "ANONYMIZE")));

        JsonNode input = service.apply(REGION, id, "DRAFT", request("INPUT", "Mail a@example.com now."));

        assertEquals(List.of("Mail {EMAIL} now."), outputs(input));
        assertEquals(1, piiUnits(input));
    }

    @Test
    void anEntityDisabledForTheSourceIsNeitherEvaluatedNorBilled() {
        String id = guardrailWith(piiPolicy(entity("US_SOCIAL_SECURITY_NUMBER", "BLOCK").put("inputEnabled", false)));

        JsonNode input = service.apply(REGION, id, "DRAFT", request("INPUT", "My SSN is 123-45-6789."));
        assertEquals("NONE", input.path("action").stringValue());
        assertEquals(0, piiUnits(input));
        JsonNode output = service.apply(REGION, id, "DRAFT", request("OUTPUT", "My SSN is 123-45-6789."));
        assertEquals(List.of("out"), outputs(output));
    }

    @Test
    void aTypeFlociDoesNotEvaluateIsBilledAndNeverIntervenes() {
        String id = guardrailWith(piiPolicy(entity("NAME", "BLOCK"), entity("EMAIL", "BLOCK")));
        ObjectNode request = request("INPUT", "John Smith says hello.");
        request.put("outputScope", "FULL");

        JsonNode response = service.apply(REGION, id, "DRAFT", request);

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(1, piiUnits(response));
        assertFalse(response.path("assessments").path(0).has("sensitiveInformationPolicy"));
    }

    /** A caller regex is searched match after match, so a {@code \\G} alternative keeps its meaning. */
    @Test
    void aCallerRegexKeepsItsSequentialSearch() {
        String id = guardrailWithRegexes("secret", "\\G|SECRET");

        JsonNode response = service.apply(REGION, id, "DRAFT", request("OUTPUT", "The SECRET plan."));

        assertEquals(List.of("The {secret} plan."), outputs(response));
    }

    @Test
    void aRegexAndAnEntityOverlappingAreMaskedTogetherByTheEarliest() {
        ObjectNode policy = piiPolicy(entity("EMAIL", "ANONYMIZE"));
        policy.putArray("regexes").addObject().put("name", "cue").put("pattern", "to [a-z]+")
                .put("action", "ANONYMIZE");
        String id = guardrailWith(policy);

        JsonNode response = service.apply(REGION, id, "DRAFT", request("OUTPUT", "Write to casey@example.com now."));

        assertEquals(List.of("Write {cue} now."), outputs(response));
        JsonNode sensitive = response.path("assessments").path(0).path("sensitiveInformationPolicy");
        assertEquals("casey@example.com", sensitive.path("piiEntities").path(0).path("match").stringValue());
        assertEquals("EMAIL", sensitive.path("piiEntities").path(0).path("type").stringValue());
        assertEquals("to casey", sensitive.path("regexes").path(0).path("match").stringValue());
    }

    private String groundingGuardrail() {
        ObjectNode filter = mapper.createObjectNode().put("type", "GROUNDING").put("threshold", 0.7)
                .put("action", "BLOCK").put("enabled", true);
        return stored(guardrail -> guardrail.setContextualGroundingPolicy(
                mapper.createObjectNode().set("filters", mapper.createArrayNode().add(filter))));
    }

    private ObjectNode groundedRequest(String source, boolean withSource, boolean withQuery) {
        ObjectNode request = request(source, "It closes at 23:00.");
        ArrayNode content = (ArrayNode) request.path("content");
        if (withSource) {
            content.addObject().putObject("text").put("text", "The office closes at 17:00.").putArray("qualifiers")
                    .add("grounding_source");
        }
        if (withQuery) {
            content.addObject().putObject("text").put("text", "When does it close?").putArray("qualifiers")
                    .add("query");
        }
        return request;
    }

    private static int groundingUnits(JsonNode response) {
        return response.path("usage").path("contextualGroundingPolicyUnits").asInt();
    }

    @Test
    void aGroundingCheckWithoutAQueryIsRefused() {
        String id = groundingGuardrail();

        AwsException error = assertThrows(AwsException.class,
                () -> service.apply(REGION, id, "DRAFT", groundedRequest("OUTPUT", true, false)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("The provided request does not contain the query. Grounding source, query and content to guard "
                + "are required for Guardrails contextual grounding policy evaluation.", error.getMessage());
    }

    @Test
    void aMissingGroundingSourceIsRefusedBeforeAMissingQuery() {
        String id = groundingGuardrail();

        AwsException error = assertThrows(AwsException.class,
                () -> service.apply(REGION, id, "DRAFT", groundedRequest("OUTPUT", false, false)));

        assertTrue(error.getMessage().startsWith("The provided request does not contain the grounding source."),
                error.getMessage());
    }

    @Test
    void requireGuardrailRefusesAMissingQueryOnceTheSourceIsThere() {
        String id = groundingGuardrail();

        AwsException error = assertThrows(AwsException.class,
                () -> service.requireGuardrail(REGION, id, "DRAFT", true, false));

        assertTrue(error.getMessage().startsWith("The provided request does not contain the query."),
                error.getMessage());
        service.requireGuardrail(REGION, id, "DRAFT", true, true);
    }

    @Test
    void groundingBillsOneUnitOnAnOutputAndNoneOnAnInput() {
        String id = groundingGuardrail();

        JsonNode output = service.apply(REGION, id, "DRAFT", groundedRequest("OUTPUT", true, true));
        JsonNode input = service.apply(REGION, id, "DRAFT", groundedRequest("INPUT", false, false));

        assertEquals("NONE", output.path("action").stringValue());
        assertEquals(1, groundingUnits(output));
        assertEquals(0, groundingUnits(input));
        assertTrue(input.path("assessments").get(0).path("contextualGroundingPolicy").isMissingNode());
    }

    @Test
    void groundingWithNoGuardedContentStillBillsTheUnit() {
        String id = groundingGuardrail();
        ObjectNode request = groundedRequest("OUTPUT", true, true);
        ((ArrayNode) request.path("content")).remove(0);

        JsonNode response = service.apply(REGION, id, "DRAFT", request);

        assertEquals(1, groundingUnits(response));
        assertEquals(0, response.path("guardrailCoverage").path("textCharacters").path("guarded").asInt());
        assertEquals(27 + 19, response.path("guardrailCoverage").path("textCharacters").path("total").asInt());
    }

    private String contentGuardrail(ObjectNode... filters) {
        return stored(guardrail -> guardrail.setContentPolicy(
                mapper.createObjectNode().set("filters", mapper.createArrayNode().addAll(List.of(filters)))));
    }

    private ObjectNode contentFilter(String type, String inputStrength, String outputStrength) {
        return mapper.createObjectNode().put("type", type).put("inputStrength", inputStrength)
                .put("outputStrength", outputStrength).put("inputAction", "BLOCK").put("outputAction", "BLOCK");
    }

    private int contentUnits(String id, String source) {
        return service.apply(REGION, id, "DRAFT", request(source, "Hello there.")).path("usage")
                .path("contentPolicyUnits").asInt();
    }

    @Test
    void aPromptAttackFilterBillsContentUnitsOnAnInputOnly() {
        String id = contentGuardrail(contentFilter("PROMPT_ATTACK", "HIGH", "NONE"));

        assertEquals(1, contentUnits(id, "INPUT"));
        assertEquals(0, contentUnits(id, "OUTPUT"));
    }

    @Test
    void contentUnitsNeedAFilterWhoseStrengthForTheSourceIsNotNone() {
        String id = contentGuardrail(contentFilter("HATE", "NONE", "HIGH"), contentFilter("VIOLENCE", "NONE", "NONE"));

        assertEquals(0, contentUnits(id, "INPUT"));
        assertEquals(1, contentUnits(id, "OUTPUT"));
    }

    @Test
    void aFilterOnImagesOnlyIsNotBilledOnText() {
        ObjectNode imageOnly = contentFilter("HATE", "HIGH", "HIGH");
        imageOnly.putArray("inputModalities").add("IMAGE");
        String id = contentGuardrail(imageOnly);

        assertEquals(0, contentUnits(id, "INPUT"));
        assertEquals(1, contentUnits(id, "OUTPUT"));
    }
}
