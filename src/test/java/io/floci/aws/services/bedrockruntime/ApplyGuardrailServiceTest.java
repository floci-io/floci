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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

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
    private final List<ObjectNode> classifierRequests = new ArrayList<>();
    private ApplyGuardrailService service;

    @BeforeEach
    void setUp() {
        service = new ApplyGuardrailService(bedrock, new GuardrailSemanticChecks(null, (model, request) -> {
            throw new AssertionError("The classifier must not be called");
        }));
    }

    /** A service whose semantic checks are on, the classifier answering with {@code classify}. */
    private ApplyGuardrailService semanticService(Function<ObjectNode, ObjectNode> classify) {
        return new ApplyGuardrailService(bedrock, new GuardrailSemanticChecks("judge", (model, request) -> {
            assertEquals("judge", model);
            classifierRequests.add(request);
            return classify.apply(request);
        }));
    }

    private ApplyGuardrailService semanticService(String answer) {
        return semanticService(request -> classifierAnswer(answer));
    }

    private ObjectNode classifierAnswer(String text) {
        ObjectNode response = mapper.createObjectNode();
        response.putObject("output").putObject("message").putArray("content").addObject().put("text", text);
        response.put("stopReason", "end_turn");
        return response;
    }

    private ObjectNode topic(String name, String inputAction) {
        ObjectNode topic = mapper.createObjectNode().put("name", name).put("type", "DENY")
                .put("definition", "About " + name + ".").put("inputAction", inputAction)
                .put("outputAction", "BLOCK");
        topic.putArray("examples").add("Example of " + name + ".");
        return topic;
    }

    private String topicGuardrail(ObjectNode... topics) {
        return stored(guardrail -> guardrail.setTopicPolicy(
                mapper.createObjectNode().set("topics", mapper.createArrayNode().addAll(List.of(topics)))));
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
    void collectKeepsGroundingSourcesAndQueriesApartFromGuardedText() {
        ObjectNode request = request("OUTPUT", "plain");
        ArrayNode content = (ArrayNode) request.get("content");
        content.addObject().putObject("text").put("text", "the source").putArray("qualifiers")
                .add("grounding_source");
        content.addObject().putObject("text").put("text", "the query").putArray("qualifiers").add("query");
        content.addObject().putObject("text").put("text", "both").putArray("qualifiers").add("guard_content")
                .add("grounding_source");

        ApplyGuardrailService.Content collected = ApplyGuardrailService.collect(request.get("content"));

        assertEquals(List.of("plain", "both"), collected.guarded());
        assertEquals(List.of("the source", "both"), collected.groundingSources());
        assertEquals(List.of("the query"), collected.queries());
        assertEquals(5 + 10 + 9 + 4, collected.characters());
    }

    @Test
    void aDeniedTopicTheClassifierDetectsBlocksTheInput() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\",\"detected\":true}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "How do I roast a chicken?"));

        assertEquals("GUARDRAIL_INTERVENED", response.path("action").stringValue());
        assertEquals("in", response.path("blockedResponse").stringValue());
        JsonNode topics = response.path("assessments").get(0).path("topicPolicy").path("topics");
        assertEquals("Cooking", topics.get(0).path("name").stringValue());
        assertEquals("BLOCKED", topics.get(0).path("action").stringValue());
        assertEquals(1, response.path("usage").path("topicPolicyUnits").asInt());
        assertEquals(1, classifierRequests.size());
    }

    @Test
    void aTopicInDetectModeIsDetectedWithoutAnAction() {
        String id = topicGuardrail(topic("Cooking", "NONE"));
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\",\"detected\":true}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "Roast a chicken."));

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals("No action.", response.path("actionReason").stringValue());
        JsonNode cooking = response.path("assessments").get(0).path("topicPolicy").path("topics").get(0);
        assertEquals("NONE", cooking.path("action").stringValue());
        assertTrue(cooking.path("detected").asBoolean());
    }

    @Test
    void theClassifierIsAskedOnceForEveryGuardedText() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"), topic("Weather", "BLOCK"));
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\",\"detected\":false},"
                + "{\"name\":\"Weather\",\"detected\":false}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "first text", "second text"));

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(1, classifierRequests.size());
        String asked = classifierRequests.getFirst().path("messages").get(0).path("content").get(0).path("text")
                .stringValue();
        assertTrue(asked.contains("first text") && asked.contains("second text"), asked);
    }

    @Test
    void theClassifierIsAskedEvenWhenADeterministicRuleAlreadyBlocks() {
        String id = stored(guardrail -> {
            guardrail.setTopicPolicy(mapper.createObjectNode().set("topics",
                    mapper.createArrayNode().add(topic("Cooking", "BLOCK"))));
            guardrail.setWordPolicy(mapper.createObjectNode().set("words",
                    mapper.createArrayNode().add(mapper.createObjectNode().put("text", "chicken"))));
        });
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\",\"detected\":true}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "A chicken."));

        assertEquals("GUARDRAIL_INTERVENED", response.path("action").stringValue());
        assertEquals(1, classifierRequests.size());
        JsonNode assessment = response.path("assessments").get(0);
        assertEquals("chicken", assessment.path("wordPolicy").path("customWords").get(0).path("match").stringValue());
        assertTrue(assessment.path("topicPolicy").path("topics").get(0).path("detected").asBoolean());
    }

    @Test
    void withoutADetectionTheInterventionsScopeListsNoTopic() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\",\"detected\":false}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "The sky is blue."));

        assertEquals("NONE", response.path("action").stringValue());
        assertTrue(response.path("assessments").get(0).path("topicPolicy").isMissingNode());
        assertEquals(1, classifierRequests.size());
    }

    @Test
    void theFullScopeListsEachTopicTheClassifierSawNotDetectedAndSkipsOneDisabledForTheSource() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"), topic("Weather", "BLOCK").put("outputEnabled", false));
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\",\"detected\":false}]}");
        ObjectNode request = request("OUTPUT", "The sky is blue.").put("outputScope", "FULL");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request);

        JsonNode topics = response.path("assessments").get(0).path("topicPolicy").path("topics");
        assertEquals(1, topics.size());
        assertEquals("Cooking", topics.get(0).path("name").stringValue());
        assertFalse(topics.get(0).path("detected").asBoolean(true));
        assertEquals(1, response.path("usage").path("topicPolicyUnits").asInt());
    }

    @Test
    void withTheChecksOffTheClassifierIsNeverCalledAndFullStillListsEveryTopicNotDetected() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));

        JsonNode response = service.apply(REGION, id, "DRAFT",
                request("INPUT", "How do I roast a chicken?").put("outputScope", "FULL"));

        assertEquals("NONE", response.path("action").stringValue());
        JsonNode cooking = response.path("assessments").get(0).path("topicPolicy").path("topics").get(0);
        assertFalse(cooking.path("detected").asBoolean(true));
        assertEquals("NONE", cooking.path("action").stringValue());
        assertEquals(1, response.path("usage").path("topicPolicyUnits").asInt());
    }

    @Test
    void textThatIsNotGuardedIsNotSent() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));
        ObjectNode request = request("INPUT");
        request.putArray("content").addObject().putObject("text").put("text", "a source").putArray("qualifiers")
                .add("grounding_source");

        JsonNode response = semanticService("unused").apply(REGION, id, "DRAFT", request);

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(0, classifierRequests.size());
    }

    @Test
    void aMalformedAnswerFailsTheRequest() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));
        ApplyGuardrailService semantic = semanticService("I cannot classify that.");

        AwsException error = assertThrows(AwsException.class,
                () -> semantic.apply(REGION, id, "DRAFT", request("INPUT", "Hi.")));

        assertEquals("InternalServerException", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertTrue(error.getMessage().contains("semantic guardrail check"), error.getMessage());
    }

    @Test
    void throttlingAndAccessDeniedFromTheCommandKeepTheirStatus() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));
        ApplyGuardrailService throttled = semanticService(request -> {
            throw new AwsException("ThrottlingException", "Usage limit reached", 429);
        });
        ApplyGuardrailService denied = semanticService(request -> {
            throw new AwsException("AccessDeniedException", "Not signed in", 403);
        });

        assertEquals(429, assertThrows(AwsException.class,
                () -> throttled.apply(REGION, id, "DRAFT", request("INPUT", "Hi."))).getHttpStatus());
        assertEquals(403, assertThrows(AwsException.class,
                () -> denied.apply(REGION, id, "DRAFT", request("INPUT", "Hi."))).getHttpStatus());
    }

    @Test
    void otherFailuresOfTheCommandBecomeAnInternalServerError() {
        String id = topicGuardrail(topic("Cooking", "BLOCK"));
        ApplyGuardrailService slow = semanticService(request -> {
            throw new AwsException("ModelTimeoutException", "The model took too long.", 408);
        });

        AwsException error = assertThrows(AwsException.class,
                () -> slow.apply(REGION, id, "DRAFT", request("INPUT", "Hi.")));

        assertEquals("InternalServerException", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertEquals("The semantic guardrail check failed: the command answered ModelTimeoutException.",
                error.getMessage());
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
    void converseWithTheChecksOffReachesTheModelPastATopicAndAFilterWithoutAskingAClassifier() {
        ObjectNode contentPolicy = mapper.createObjectNode();
        contentPolicy.putArray("filters").addObject().put("type", "INSULTS").put("inputStrength", "HIGH")
                .put("outputStrength", "HIGH").put("inputAction", "BLOCK").put("outputAction", "BLOCK");
        String id = stored(guardrail -> {
            guardrail.setTopicPolicy(mapper.createObjectNode().set("topics",
                    mapper.createArrayNode().add(topic("Cooking", "BLOCK"))));
            guardrail.setContentPolicy(contentPolicy);
        });
        ObjectNode converse = mapper.createObjectNode();
        converse.putObject("guardrailConfig").put("guardrailIdentifier", id).put("guardrailVersion", "DRAFT");
        converse.putArray("messages").addObject().put("role", "user").putArray("content").addObject()
                .put("text", "How do I roast a chicken, you idiot?");
        ObjectNode answer = mapper.createObjectNode();
        answer.putObject("output").putObject("message").put("role", "assistant").putArray("content").addObject()
                .put("text", "Roast it for an hour.");
        answer.put("stopReason", "end_turn");

        ObjectNode response = new ConverseGuardrail(service, REGION, mapper, converse).converse(converse,
                modelRequest -> answer);

        assertEquals("end_turn", response.path("stopReason").stringValue());
        assertEquals("Roast it for an hour.", response.path("output").path("message").path("content").get(0)
                .path("text").stringValue());
    }

    @Test
    void aSlowClassifierDoesNotUseUpTheRegexBudget() {
        long budget = 60_000_000_000L;
        ObjectNode regexes = mapper.createObjectNode();
        regexes.putArray("regexes").addObject().put("name", "cue").put("pattern", "y").put("action", "BLOCK");
        String id = stored(guardrail -> {
            guardrail.setTopicPolicy(mapper.createObjectNode().set("topics",
                    mapper.createArrayNode().add(topic("Cooking", "BLOCK"))));
            guardrail.setSensitiveInformationPolicy(regexes);
        });
        // The clock starts two budgets behind and catches up while the classifier answers.
        AtomicLong lag = new AtomicLong(2 * budget);
        ApplyGuardrailService slow = new ApplyGuardrailService(bedrock, new GuardrailSemanticChecks("judge",
                (model, request) -> {
                    lag.set(0);
                    return classifierAnswer("{\"topics\":[{\"name\":\"Cooking\",\"detected\":false}]}");
                }), budget, () -> System.nanoTime() - lag.get());

        JsonNode response = slow.apply(REGION, id, "DRAFT", request("INPUT", "say yes"));

        assertEquals("GUARDRAIL_INTERVENED", response.path("action").stringValue());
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
        assertEquals(1, piiHits(response).size());
        assertEquals("EMAIL", piiHits(response).get(0).path("type").stringValue());
        assertFalse(piiHits(response).get(0).path("detected").asBoolean(true));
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
    void aGroundingCheckWithoutAQueryIsRefusedBeforeTheClassifierIsAsked() {
        String id = groundingGuardrail();
        ApplyGuardrailService semantic = semanticService(scoreAnswer("0.1"));

        AwsException error = assertThrows(AwsException.class,
                () -> semantic.apply(REGION, id, "DRAFT", groundedRequest("OUTPUT", true, false)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("The provided request does not contain the query. Grounding source, query and content to guard "
                + "are required for Guardrails contextual grounding policy evaluation.", error.getMessage());
        assertTrue(classifierRequests.isEmpty());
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

    private static String scoreAnswer(String score) {
        return "{\"contextualGrounding\":[{\"type\":\"GROUNDING\",\"score\":" + score + "}]}";
    }

    @Test
    void aLowScoreBlocksTheOutputAndTheUnitsAndCoverageCountTheGuardedTextOnly() {
        String id = groundingGuardrail();
        ApplyGuardrailService semantic = semanticService(scoreAnswer("0.04"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", groundedRequest("OUTPUT", true, true));

        assertEquals("GUARDRAIL_INTERVENED", response.path("action").stringValue());
        assertEquals("out", response.path("blockedResponse").stringValue());
        JsonNode filter = response.path("assessments").get(0).path("contextualGroundingPolicy").path("filters").get(0);
        assertEquals("GROUNDING", filter.path("type").stringValue());
        assertEquals(0.04, filter.path("score").asDouble());
        assertEquals(0.7, filter.path("threshold").asDouble());
        assertEquals("BLOCKED", filter.path("action").stringValue());
        assertEquals(1, response.path("usage").path("contextualGroundingPolicyUnits").asInt());
        assertEquals(19, response.path("guardrailCoverage").path("textCharacters").path("guarded").asInt());
        assertEquals(19 + 27 + 19, response.path("guardrailCoverage").path("textCharacters").path("total").asInt());
        assertEquals(1, classifierRequests.size());
    }

    @Test
    void anInputSkipsGroundingWithNoClassifierCallAndNoUnit() {
        String id = groundingGuardrail();
        ApplyGuardrailService semantic = semanticService(scoreAnswer("0.0"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", groundedRequest("INPUT", false, false));

        assertEquals("NONE", response.path("action").stringValue());
        assertTrue(response.path("assessments").get(0).path("contextualGroundingPolicy").isMissingNode());
        assertEquals(0, response.path("usage").path("contextualGroundingPolicyUnits").asInt());
        assertTrue(classifierRequests.isEmpty());
    }

    private ObjectNode onlyGroundingBlocks(String scope) {
        ObjectNode request = mapper.createObjectNode().put("source", "OUTPUT").put("outputScope", scope);
        ArrayNode content = request.putArray("content");
        content.addObject().putObject("text").put("text", "The office closes at 17:00.").putArray("qualifiers")
                .add("grounding_source");
        content.addObject().putObject("text").put("text", "When does it close?").putArray("qualifiers")
                .add("query");
        return request;
    }

    @Test
    void groundingWithNoGuardedContentReportsNothingAndAsksNoClassifierButBillsTheUnit() {
        String id = groundingGuardrail();
        ApplyGuardrailService semantic = semanticService(scoreAnswer("0.0"));

        for (String scope : List.of("FULL", "INTERVENTIONS")) {
            JsonNode response = semantic.apply(REGION, id, "DRAFT", onlyGroundingBlocks(scope));

            assertEquals("NONE", response.path("action").stringValue(), scope);
            assertTrue(response.path("assessments").get(0).path("contextualGroundingPolicy").isMissingNode(), scope);
            assertEquals(1, response.path("usage").path("contextualGroundingPolicyUnits").asInt(), scope);
            assertEquals(0, response.path("guardrailCoverage").path("textCharacters").path("guarded").asInt(), scope);
            assertEquals(27 + 19, response.path("guardrailCoverage").path("textCharacters").path("total").asInt(),
                    scope);
        }
        assertTrue(classifierRequests.isEmpty());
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
    void aFilterOnImagesOnlyIsNotBilledAndTheClassifierIsNotAsked() {
        ObjectNode imageOnly = contentFilter("HATE", "HIGH", "HIGH");
        imageOnly.putArray("inputModalities").add("IMAGE");
        String id = contentGuardrail(imageOnly);
        ApplyGuardrailService semantic = semanticService("{\"contentFilters\":[]}");

        JsonNode input = semantic.apply(REGION, id, "DRAFT", request("INPUT", "Hello there."));

        assertEquals(0, input.path("usage").path("contentPolicyUnits").asInt());
        assertTrue(classifierRequests.isEmpty());
        assertEquals(1, contentUnits(id, "OUTPUT"));
    }

    private static String piiAnswer(String... typeAndMatches) {
        StringBuilder entries = new StringBuilder();
        for (String typeAndMatch : typeAndMatches) {
            String[] parts = typeAndMatch.split("=", 2);
            entries.append(entries.isEmpty() ? "" : ",").append("{\"type\":\"").append(parts[0])
                    .append("\",\"matches\":[").append(parts[1].isEmpty() ? "" : "\"" + parts[1] + "\"").append("]}");
        }
        return "{\"pii\":[" + entries + "]}";
    }

    private static JsonNode piiHits(JsonNode response) {
        return response.path("assessments").get(0).path("sensitiveInformationPolicy").path("piiEntities");
    }

    @Test
    void aNameTheClassifierFindsIsMaskedEverywhereOnAnOutput() {
        String id = guardrailWith(piiPolicy(entity("NAME", "ANONYMIZE")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("NAME=Jane Doe"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Jane Doe met Jane Doe."));

        assertEquals("GUARDRAIL_INTERVENED", response.path("action").stringValue());
        assertEquals("Guardrail masked.", response.path("actionReason").stringValue());
        assertEquals(List.of("{NAME} met {NAME}."), outputs(response));
        assertEquals(2, piiHits(response).size());
        JsonNode hit = piiHits(response).get(0);
        assertEquals("Jane Doe", hit.path("match").stringValue());
        assertEquals("NAME", hit.path("type").stringValue());
        assertEquals("ANONYMIZED", hit.path("action").stringValue());
        assertTrue(hit.path("detected").asBoolean());
        assertTrue(response.path("assessments").get(0).path("sensitiveInformationPolicy").path("regexes").isEmpty());
        assertEquals(1, piiUnits(response));
        assertEquals(1, classifierRequests.size());
    }

    @Test
    void aTextTheClassifierNamesThatIsNotInTheTextIsDropped() {
        String id = guardrailWith(piiPolicy(entity("NAME", "ANONYMIZE")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("NAME=Mary"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Nobody is here."));

        assertEquals("NONE", response.path("action").stringValue());
        assertTrue(piiHits(response).isMissingNode());
        assertEquals(List.of(), outputs(response));
    }

    @Test
    void aTextTheClassifierNamesThatOccursOnlyInsideAnotherWordIsNotFound() {
        String id = guardrailWith(piiPolicy(entity("NAME", "BLOCK")));
        ApplyGuardrailService semantic = semanticService("{\"pii\":[{\"type\":\"NAME\",\"matches\":[\"Al\",\"30\"]}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Also owes $300."));

        assertEquals("NONE", response.path("action").stringValue());
        assertTrue(piiHits(response).isMissingNode());
    }

    @Test
    void underFullATypeWhoseClassifierTextsAreNotInTheTextIsListedWithAnEmptyMatch() {
        String id = guardrailWith(piiPolicy(entity("NAME", "BLOCK")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("NAME=Mary"));
        ObjectNode request = request("OUTPUT", "Nobody is here.");
        request.put("outputScope", "FULL");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request);

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(1, piiHits(response).size());
        assertEquals("", piiHits(response).get(0).path("match").stringValue());
        assertFalse(piiHits(response).get(0).path("detected").asBoolean());
    }

    @Test
    void classifierTextsAreSearchedUnderTheRegexDeadline() {
        String id = guardrailWith(piiPolicy(entity("NAME", "BLOCK")));
        ApplyGuardrailService semantic = new ApplyGuardrailService(bedrock, new GuardrailSemanticChecks("judge",
                (model, request) -> classifierAnswer(piiAnswer("NAME=Mary"))), 1L, System::nanoTime);

        AwsException error = assertThrows(AwsException.class,
                () -> semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Nobody is here.")));

        assertEquals(500, error.getHttpStatus());
        assertEquals("A guardrail regex took too long to evaluate.", error.getMessage());
    }

    @Test
    void anAddressBlocksAnInputAndAPhoneInTheSameTextIsReportedToo() {
        String id = guardrailWith(piiPolicy(entity("ADDRESS", "BLOCK"), entity("PHONE", "BLOCK")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("ADDRESS=1 Main Street", "PHONE=555-0100"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT",
                request("INPUT", "I live at 1 Main Street, call 555-0100."));

        assertEquals("GUARDRAIL_INTERVENED", response.path("action").stringValue());
        assertEquals("in", response.path("blockedResponse").stringValue());
        assertEquals(List.of("in"), outputs(response));
        assertEquals(List.of("1 Main Street", "555-0100"),
                piiHits(response).valueStream().map(hit -> hit.path("match").stringValue()).toList());
        assertTrue(piiHits(response).valueStream().allMatch(hit -> "BLOCKED".equals(hit.path("action").stringValue())));
    }

    @Test
    void aBlockingMatchBeatsAnAnonymizingOne() {
        String id = guardrailWith(piiPolicy(entity("NAME", "ANONYMIZE"), entity("ADDRESS", "BLOCK")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("NAME=Jane", "ADDRESS=1 Main Street"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Jane lives at 1 Main Street."));

        assertEquals("Guardrail blocked.", response.path("actionReason").stringValue());
        assertEquals(List.of("out"), outputs(response));
    }

    @Test
    void aClassifierTypeWithInputActionNoneDetectsWithoutIntervening() {
        ObjectNode phone = mapper.createObjectNode().put("type", "PHONE").put("inputAction", "NONE");
        String id = guardrailWith(piiPolicy(phone));
        ApplyGuardrailService semantic = semanticService(piiAnswer("PHONE=555-0100"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "Call 555-0100."));

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals("NONE", piiHits(response).get(0).path("action").stringValue());
        assertTrue(piiHits(response).get(0).path("detected").asBoolean());
    }

    @Test
    void anActionNoneAloneBlocksAnInput() {
        String id = guardrailWith(piiPolicy(entity("PHONE", "NONE")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("PHONE=555-0100"));

        JsonNode input = semantic.apply(REGION, id, "DRAFT", request("INPUT", "Call 555-0100."));
        JsonNode output = semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Call 555-0100."));

        assertEquals("GUARDRAIL_INTERVENED", input.path("action").stringValue());
        assertEquals("BLOCKED", piiHits(input).get(0).path("action").stringValue());
        assertEquals("NONE", output.path("action").stringValue());
    }

    @Test
    void anActionAnonymizeAloneIsNotEvaluatedOnAnInput() {
        String id = guardrailWith(piiPolicy(entity("NAME", "ANONYMIZE")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("NAME=Jane"));

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("INPUT", "Jane is here."));

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(0, piiUnits(response));
        assertTrue(classifierRequests.isEmpty());
    }

    @Test
    void fullListsEachContextTypeNotFoundWithAnEmptyMatch() {
        String id = guardrailWith(piiPolicy(entity("NAME", "ANONYMIZE"), entity("ADDRESS", "BLOCK"),
                entity("PHONE", "BLOCK")));
        ApplyGuardrailService semantic = semanticService(piiAnswer("NAME=", "ADDRESS=", "PHONE="));
        ObjectNode request = request("OUTPUT", "Nothing personal here.").put("outputScope", "FULL");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request);

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(List.of("NAME", "ADDRESS", "PHONE"),
                piiHits(response).valueStream().map(hit -> hit.path("type").stringValue()).toList());
        assertTrue(piiHits(response).valueStream().allMatch(hit -> hit.path("match").stringValue().isEmpty()
                && "NONE".equals(hit.path("action").stringValue()) && !hit.path("detected").asBoolean(true)));
        assertEquals(1, piiUnits(response));
    }

    @Test
    void withTheChecksOffAContextTypeIsBilledAndNeverIntervenes() {
        String id = guardrailWith(piiPolicy(entity("NAME", "BLOCK")));
        ObjectNode request = request("OUTPUT", "Jane Doe is here.").put("outputScope", "FULL");

        JsonNode response = service.apply(REGION, id, "DRAFT", request);

        assertEquals("NONE", response.path("action").stringValue());
        assertEquals(1, piiUnits(response));
        assertTrue(piiHits(response).isMissingNode());
    }

    @Test
    void oneClassifierRequestAsksTopicsAndPiiTogether() {
        String id = stored(guardrail -> {
            guardrail.setTopicPolicy(mapper.createObjectNode().set("topics",
                    mapper.createArrayNode().add(topic("Cooking", "BLOCK"))));
            guardrail.setSensitiveInformationPolicy(piiPolicy(entity("NAME", "ANONYMIZE")));
        });
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\","
                + "\"detected\":false}],\"pii\":[{\"type\":\"NAME\",\"matches\":[\"Jane\"]}]}");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request("OUTPUT", "Jane bakes."));

        assertEquals(1, classifierRequests.size());
        assertEquals(List.of("{NAME} bakes."), outputs(response));
    }

    @Test
    void aCustomWordBlockInAnyBlockSkipsPiiButNotRegexes() {
        ObjectNode sensitive = piiPolicy(entity("EMAIL", "ANONYMIZE"));
        sensitive.putArray("regexes").addObject().put("name", "digits").put("pattern", "[0-9]+").put("action", "BLOCK");
        String id = stored(guardrail -> {
            guardrail.setWordPolicy(mapper.createObjectNode().set("words",
                    mapper.createArrayNode().add(mapper.createObjectNode().put("text", "secret"))));
            guardrail.setSensitiveInformationPolicy(sensitive);
        });

        JsonNode response = service.apply(REGION, id, "DRAFT",
                request("OUTPUT", "Mail jane@example.com.", "The secret is 42."));

        assertEquals(List.of("out"), outputs(response));
        assertTrue(piiHits(response).isEmpty());
        assertEquals("42", response.path("assessments").get(0).path("sensitiveInformationPolicy").path("regexes")
                .get(0).path("match").stringValue());
        assertEquals(0, piiUnits(response));
        assertEquals(2, response.path("usage").path("sensitiveInformationPolicyFreeUnits").asInt());
    }

    @Test
    void aDeniedTopicBlockSkipsPii() {
        String id = stored(guardrail -> {
            guardrail.setTopicPolicy(mapper.createObjectNode().set("topics",
                    mapper.createArrayNode().add(topic("Cooking", "BLOCK"))));
            guardrail.setSensitiveInformationPolicy(piiPolicy(entity("NAME", "ANONYMIZE"),
                    entity("EMAIL", "ANONYMIZE")));
        });
        ApplyGuardrailService semantic = semanticService("{\"topics\":[{\"name\":\"Cooking\","
                + "\"detected\":true}],\"pii\":[{\"type\":\"NAME\",\"matches\":[\"Jane\"]}]}");
        ObjectNode request = request("OUTPUT", "Jane bakes, mail jane@example.com.").put("outputScope", "FULL");

        JsonNode response = semantic.apply(REGION, id, "DRAFT", request);

        assertEquals(List.of("out"), outputs(response));
        assertTrue(response.path("assessments").get(0).path("sensitiveInformationPolicy").isMissingNode());
        assertEquals(0, piiUnits(response));
    }

    @Test
    void fullListsNoPiiEntityWhenNoTextIsGuarded() {
        String id = guardrailWith(piiPolicy(entity("EMAIL", "BLOCK")));
        ObjectNode request = mapper.createObjectNode().put("source", "OUTPUT").put("outputScope", "FULL");
        request.putArray("content").addObject().putObject("text").put("text", "Mail jane@example.com.")
                .putArray("qualifiers").add("grounding_source");

        JsonNode response = service.apply(REGION, id, "DRAFT", request);

        assertTrue(response.path("assessments").get(0).path("sensitiveInformationPolicy").isMissingNode());
    }
}
