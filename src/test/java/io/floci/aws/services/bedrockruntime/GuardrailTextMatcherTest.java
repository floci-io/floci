package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuardrailTextMatcherTest {

    private static final long FAR_DEADLINE = Long.MAX_VALUE;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private GuardrailTextMatcher matcher() {
        return new GuardrailTextMatcher(null, null, "OUTPUT", false, FAR_DEADLINE);
    }

    private JsonNode report(GuardrailTextMatcher matcher) {
        ObjectNode assessment = mapper.createObjectNode();
        matcher.report(assessment);
        return assessment;
    }

    @Test
    void aLiteralPiiMatchIsMaskedByItsType() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Casey Lin")));

        String masked = matcher.match("Ask Casey Lin, or casey lin's team.");

        assertEquals("Ask {NAME}, or casey lin's team.", masked);
        assertTrue(matcher.anonymized());
        assertFalse(matcher.blocked());
        JsonNode hit = report(matcher).path("sensitiveInformationPolicy").path("piiEntities").get(0);
        assertEquals("Casey Lin", hit.path("match").stringValue());
        assertEquals("NAME", hit.path("type").stringValue());
        assertEquals("ANONYMIZED", hit.path("action").stringValue());
        assertTrue(hit.path("detected").asBoolean());
    }

    @Test
    void aLiteralPiiMatchIsQuotedNotReadAsARegex() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("USERNAME", "action", "BLOCK")));
        matcher.addContextPii(Map.of("USERNAME", List.of("a.b+c")));

        matcher.match("axb+c");
        assertFalse(matcher.blocked());

        matcher.match("see a.b+c");
        assertTrue(matcher.blocked());
    }

    @Test
    void aLiteralPiiMatchWithActionNoneOnlyReports() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "NONE")));
        matcher.addContextPii(Map.of("NAME", List.of("Casey")));

        assertEquals("Casey", matcher.match("Casey"));

        assertFalse(matcher.blocked());
        assertFalse(matcher.anonymized());
        assertEquals("NONE", report(matcher).path("sensitiveInformationPolicy").path("piiEntities").get(0)
                .path("action").stringValue());
    }

    @Test
    void aLiteralPiiMatchIsNotFoundInsideAnotherWord() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Li")));

        assertEquals("{NAME} said. Like it.", matcher.match("Li said. Like it."));
        assertEquals(1, report(matcher).path("sensitiveInformationPolicy").path("piiEntities").size());
    }

    @Test
    void aLiteralPiiNumberIsNotFoundInsideAnotherNumber() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("AGE", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("AGE", List.of("30")));

        assertEquals("I am {AGE} and owe $300.", matcher.match("I am 30 and owe $300."));
    }

    @Test
    void aLiteralPiiMatchNextToCjkCharactersIsFound() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("\u738B\u5C0F\u660E")));

        assertEquals("\u6211\u662F{NAME}\u4ECA\u5929", matcher.match("\u6211\u662F\u738B\u5C0F\u660E\u4ECA\u5929"));
    }

    @Test
    void aLiteralPiiMatchIsNotFoundInsideAnAccentedOrCyrillicWord() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Li", "Ana", "Иван")));

        assertEquals("Liège, Anaïs, Ивановой and {NAME}.",
                matcher.match("Liège, Anaïs, Ивановой and Ana."));
    }

    @Test
    void aLiteralPiiTypeIsHeldToAThousandMatchesInATextBlock() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "NONE")));
        matcher.addContextPii(Map.of("NAME", List.of("Jo")));

        matcher.match("Jo ".repeat(1_500));

        assertEquals(1_000, report(matcher).path("sensitiveInformationPolicy").path("piiEntities").size());
    }

    @Test
    void overlappingLiteralPiiMatchesAreMaskedTogether() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false,
                policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Ann Marie", "Marie Claire")));

        assertEquals("Hi {NAME}.", matcher.match("Hi Ann Marie Claire."));
        assertEquals(List.of("Ann Marie", "Marie Claire"), matches(matcher));
    }

    @Test
    void aLiteralPiiMatchInsideAnotherIsReportedOnce() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false,
                policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Jane Doe", "Doe")));

        assertEquals("{NAME} met {NAME}.", matcher.match("Jane Doe met Doe."));
        assertEquals(List.of("Jane Doe", "Doe"), matches(matcher));
    }

    @Test
    void fullListsAFormatCheckedEntityNotFoundWithAnEmptyMatch() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", true,
                policy(entity("EMAIL", "action", "BLOCK"), entity("PHONE", "action", "BLOCK")));
        matcher.addContextPii(Map.of("PHONE", List.of()));

        matcher.match("Nothing personal here.");

        JsonNode hits = report(matcher).path("sensitiveInformationPolicy").path("piiEntities");
        assertEquals(List.of("EMAIL", "PHONE"), hits.valueStream().map(hit -> hit.path("type").stringValue()).toList());
        assertTrue(hits.valueStream().allMatch(hit -> hit.path("match").stringValue().isEmpty()
                && "NONE".equals(hit.path("action").stringValue()) && !hit.path("detected").asBoolean(true)));
    }

    private List<String> matches(GuardrailTextMatcher matcher) {
        return report(matcher).path("sensitiveInformationPolicy").path("piiEntities").valueStream()
                .map(hit -> hit.path("match").stringValue()).toList();
    }

    @Test
    void everyLiteralPiiMatchIsMaskedPastTheThousandReported() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false,
                policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Jo")));

        String masked = matcher.match("Jo ".repeat(1_001));

        assertEquals("{NAME} ".repeat(1_001), masked);
        assertEquals(1_000, report(matcher).path("sensitiveInformationPolicy").path("piiEntities").size());
    }

    @Test
    void aLiteralPiiScanIsHeldToTheDeadline() {
        GuardrailTextMatcher matcher = new GuardrailTextMatcher(null,
                policy(entity("NAME", "action", "NONE")), "OUTPUT", false, System.nanoTime());
        matcher.addContextPii(Map.of("NAME", List.of("Jo")));

        AwsException error = assertThrows(AwsException.class, () -> matcher.match("Jo ".repeat(70_000)));

        assertEquals(500, error.getHttpStatus());
    }

    private ObjectNode policy(ObjectNode... entities) {
        ObjectNode policy = mapper.createObjectNode();
        policy.putArray("piiEntities").addAll(List.of(entities));
        return policy;
    }

    private ObjectNode entity(String type, String member, String action) {
        return mapper.createObjectNode().put("type", type).put(member, action);
    }

    private GuardrailTextMatcher contextMatcher(String source, boolean full, ObjectNode policy) {
        return new GuardrailTextMatcher(null, policy, source, full, FAR_DEADLINE);
    }

    private static Map<String, String> contextPii(ObjectNode policy, String source) {
        return GuardrailTextMatcher.contextPii(policy, source);
    }

    @Test
    void contextTypesAreTheOnesWithoutAFormatDetectorThatApplyToTheSource() {
        ObjectNode address = entity("ADDRESS", "inputAction", "BLOCK").put("outputEnabled", false);
        ObjectNode policy = policy(entity("NAME", "action", "ANONYMIZE"), entity("EMAIL", "action", "BLOCK"), address);

        assertEquals(Map.of("NAME", "ANONYMIZED"), contextPii(policy, "OUTPUT"));
        assertEquals(Map.of("ADDRESS", "BLOCKED"), contextPii(policy, "INPUT"));
    }

    @Test
    void anActionNoneOnlyBlocksAnInputAndAnInputActionNoneDetects() {
        ObjectNode onlyNone = policy(entity("PHONE", "action", "NONE"));
        ObjectNode detectOnly = policy(entity("PHONE", "inputAction", "NONE"));

        assertEquals(Map.of("PHONE", "BLOCKED"), contextPii(onlyNone, "INPUT"));
        assertEquals(Map.of("PHONE", "NONE"), contextPii(onlyNone, "OUTPUT"));
        assertEquals(Map.of("PHONE", "NONE"), contextPii(detectOnly, "INPUT"));
    }

    @Test
    void everyOccurrenceOfAContextMatchIsMaskedByItsType() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy(entity("NAME", "action", "ANONYMIZE")));
        matcher.addContextPii(Map.of("NAME", List.of("Jane Doe", "Jane")));

        String masked = matcher.match("Jane Doe met Jane, and jane doe left; Jane Doe stayed.");

        assertEquals("{NAME} met {NAME}, and jane doe left; {NAME} stayed.", masked);
        JsonNode hits = report(matcher).path("sensitiveInformationPolicy").path("piiEntities");
        assertEquals(List.of("Jane Doe", "Jane", "Jane Doe"), hits.valueStream()
                .map(hit -> hit.path("match").stringValue()).toList());
    }

    @Test
    void aBlockingContextMatchBeatsAnAnonymizingOne() {
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false,
                policy(entity("NAME", "action", "ANONYMIZE"), entity("ADDRESS", "action", "BLOCK")));
        matcher.addContextPii(Map.of("NAME", List.of("Jane"), "ADDRESS", List.of("1 Main Street")));

        matcher.match("Jane lives at 1 Main Street.");

        assertTrue(matcher.blocked());
        assertTrue(matcher.anonymized());
        ArrayNode hits = (ArrayNode) report(matcher).path("sensitiveInformationPolicy").path("piiEntities");
        assertEquals(2, hits.size());
    }

    @Test
    void aRegexMatchAndAContextMatchOverlappingAreMaskedTogetherByTheEarliest() {
        ObjectNode policy = policy(entity("NAME", "action", "ANONYMIZE"));
        policy.putArray("regexes").addObject().put("name", "cue").put("pattern", "to [a-z]+")
                .put("action", "ANONYMIZE");
        GuardrailTextMatcher matcher = contextMatcher("OUTPUT", false, policy);
        matcher.addContextPii(Map.of("NAME", List.of("casey")));

        assertEquals("Write {cue} now.", matcher.match("Write to casey now."));
    }

    @Test
    void underFullAContextTypeWithNoMatchIsListedWithAnEmptyMatch() {
        ObjectNode policy = policy(entity("NAME", "action", "ANONYMIZE"), entity("PHONE", "action", "ANONYMIZE"));
        GuardrailTextMatcher full = contextMatcher("OUTPUT", true, policy);
        GuardrailTextMatcher lean = contextMatcher("OUTPUT", false, policy);
        Map<String, List<String>> found = Map.of("NAME", List.of("Jane"), "PHONE", List.of());
        full.addContextPii(found);
        lean.addContextPii(found);

        full.match("Jane called.");
        lean.match("Jane called.");

        JsonNode listed = report(full).path("sensitiveInformationPolicy").path("piiEntities");
        assertEquals(2, listed.size());
        assertEquals("PHONE", listed.get(1).path("type").stringValue());
        assertEquals("", listed.get(1).path("match").stringValue());
        assertEquals("NONE", listed.get(1).path("action").stringValue());
        assertFalse(listed.get(1).path("detected").asBoolean(true));
        assertEquals(1, report(lean).path("sensitiveInformationPolicy").path("piiEntities").size());
    }
}
