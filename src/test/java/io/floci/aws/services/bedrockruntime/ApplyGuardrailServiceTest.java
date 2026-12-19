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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApplyGuardrailServiceTest {

    private static final String REGION = "us-east-1";
    private static final String GUARDRAIL_ARN = "arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1";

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
        Guardrail guardrail = new Guardrail();
        guardrail.setGuardrailId("gr1");
        guardrail.setGuardrailArn(GUARDRAIL_ARN);
        guardrail.setBlockedInputMessaging("in");
        guardrail.setBlockedOutputsMessaging("out");
        guardrail.setSensitiveInformationPolicy(policy);
        when(bedrock.getGuardrail(any(), eq("DRAFT"), eq(REGION))).thenReturn(guardrail);
        return "gr1";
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
    void anArnOfAnotherAccountIsNotTheStoredGuardrail() {
        String id = guardrailWithRegexes("n", "x");

        assertEquals("NONE", service.apply(REGION, GUARDRAIL_ARN, "DRAFT", request("INPUT", "hi"))
                .path("action").stringValue());
        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION,
                GUARDRAIL_ARN.replace(":000000000000:", ":111111111111:"), "DRAFT", request("INPUT", "hi")));
        assertEquals("The guardrail identifier or version provided in the request does not exist.",
                error.getMessage());
        assertEquals("gr1", id);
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
        ObjectNode request = request("OUTPUT", "TKT-1");
        ArrayNode content = (ArrayNode) request.get("content");
        content.addObject();
        ObjectNode both = content.addObject();
        both.putObject("text").put("text", "x");
        both.putObject("image").put("format", "png").putObject("source").put("bytes", "iVBORw0KGgo=");
        content.addObject().putObject("image").put("format", "png").putObject("source");

        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION, id, "DRAFT", request));

        assertEquals("3 validation errors detected: "
                + "Value at 'content.2.member' failed to satisfy constraint: Member must have exactly one member set; "
                + "Value at 'content.3.member' failed to satisfy constraint: Member must have exactly one member set; "
                + "Value at 'content.4.member.image.source' failed to satisfy constraint: "
                + "Member must have exactly one member set", error.getMessage());
    }

    @Test
    void aMemberTheModelDoesNotNameIsIgnoredByTheUnionRule() {
        String id = guardrailWithRegexes("ticket", "TKT-[0-9]+");
        ObjectNode request = request("OUTPUT");
        ObjectNode block = ((ArrayNode) request.get("content")).addObject();
        block.putObject("text").put("text", "TKT-1");
        block.put("future", 1);
        ((ArrayNode) request.get("content")).addObject().put("future", 1);

        AwsException error = assertThrows(AwsException.class, () -> service.apply(REGION, id, "DRAFT", request));

        assertEquals("1 validation error detected: Value at 'content.2.member' failed to satisfy constraint: "
                + "Member must have exactly one member set", error.getMessage());
    }

    @Test
    void theFullScopeReportsAWordFoundInAnyBlockOnlyAsFound() {
        ObjectNode words = mapper.createObjectNode();
        words.putArray("words").addObject().put("text", "foo");
        Guardrail guardrail = new Guardrail();
        guardrail.setGuardrailId("gr2");
        guardrail.setGuardrailArn(GUARDRAIL_ARN.replace("/gr1", "/gr2"));
        guardrail.setBlockedInputMessaging("in");
        guardrail.setWordPolicy(words);
        when(bedrock.getGuardrail(eq("gr2"), eq("DRAFT"), eq(REGION))).thenReturn(guardrail);
        ObjectNode request = request("INPUT", "a foo here", "nothing");
        request.put("outputScope", "FULL");

        JsonNode found = service.apply(REGION, "gr2", "DRAFT", request).path("assessments").path(0)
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
}
