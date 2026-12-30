package io.floci.aws.services.bedrockruntime;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailRequest;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailResponse;
import software.amazon.awssdk.services.bedrock.model.GuardrailContextualGroundingFilterType;
import software.amazon.awssdk.services.bedrock.model.GuardrailPiiEntityType;
import software.amazon.awssdk.services.bedrock.model.GuardrailRegexConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailSensitiveInformationAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailTopicConfig;
import software.amazon.awssdk.services.bedrock.model.GuardrailTopicType;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordAction;
import software.amazon.awssdk.services.bedrock.model.GuardrailWordConfig;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ApplyGuardrailResponse;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailAction;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailAssessment;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailContentSource;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailCustomWord;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailOutputContent;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailOutputScope;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailPiiEntityFilter;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailRegexFilter;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailTextBlock;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailTopic;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code ApplyGuardrail} through the AWS SDK, each case named after the aws-emulator-evaluation-suite check that
 * measured it against AWS.
 */
@QuarkusTest
class ApplyGuardrailIntegrationTest {

    private static final String ACCOUNT = "741623800046";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260101/us-east-1/bedrock/aws4_request, SignedHeaders=host, Signature=x";
    private static final String BLOCKED_INPUT = "Prompt refused.";
    private static final String BLOCKED_OUTPUT = "Reply refused.";
    private static final String MISSING = "The guardrail identifier or version provided in the request does not exist.";
    private static final String INCORRECT_FORMAT = "Guardrail was enabled but input is in incorrect format.";

    private static BedrockClient bedrock() {
        return AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    private static BedrockRuntimeClient runtime(Region region) {
        return AwsTestClients.create(BedrockRuntimeClient.builder(), ACCOUNT, region);
    }

    private static CreateGuardrailResponse create(Consumer<CreateGuardrailRequest.Builder> policies) {
        try (BedrockClient client = bedrock()) {
            CreateGuardrailRequest.Builder request = CreateGuardrailRequest.builder()
                    .name("apply-" + UUID.randomUUID().toString().substring(0, 8))
                    .blockedInputMessaging(BLOCKED_INPUT).blockedOutputsMessaging(BLOCKED_OUTPUT);
            policies.accept(request);
            return client.createGuardrail(request.build());
        }
    }

    private static CreateGuardrailResponse withWords(GuardrailWordConfig... words) {
        return create(request -> request.wordPolicyConfig(policy -> policy.wordsConfig(words)));
    }

    private static ApplyGuardrailResponse apply(String identifier, String version, GuardrailContentSource source,
            String text) {
        return apply(identifier, version, source, text, null, Region.US_EAST_1);
    }

    private static ApplyGuardrailResponse apply(String identifier, String version, GuardrailContentSource source,
            String text, GuardrailOutputScope scope, Region region) {
        try (BedrockRuntimeClient client = runtime(region)) {
            return client.applyGuardrail(request -> request.guardrailIdentifier(identifier).guardrailVersion(version)
                    .source(source).outputScope(scope)
                    .content(GuardrailContentBlock.fromText(GuardrailTextBlock.builder().text(text).build())));
        }
    }

    private static String refusal(String identifier, String version) {
        return assertThrows(ValidationException.class,
                () -> apply(identifier, version, GuardrailContentSource.INPUT, "hello")).awsErrorDetails().errorMessage();
    }

    private static List<GuardrailCustomWord> words(ApplyGuardrailResponse response) {
        GuardrailAssessment assessment = response.assessments().getFirst();
        return assessment.wordPolicy() == null ? List.of() : assessment.wordPolicy().customWords();
    }

    private static List<GuardrailRegexFilter> regexes(ApplyGuardrailResponse response) {
        GuardrailAssessment assessment = response.assessments().getFirst();
        return assessment.sensitiveInformationPolicy() == null ? List.of()
                : assessment.sensitiveInformationPolicy().regexes();
    }

    private static List<GuardrailPiiEntityFilter> piiEntities(ApplyGuardrailResponse response) {
        GuardrailAssessment assessment = response.assessments().getFirst();
        return assessment.sensitiveInformationPolicy() == null ? List.of()
                : assessment.sensitiveInformationPolicy().piiEntities();
    }

    private static CreateGuardrailResponse withPii(GuardrailPiiEntityType type,
            GuardrailSensitiveInformationAction action) {
        return create(request -> request.sensitiveInformationPolicyConfig(policy -> policy.piiEntitiesConfig(
                entity -> entity.type(type).action(action))));
    }

    private static List<String> outputs(ApplyGuardrailResponse response) {
        return response.outputs().stream().map(GuardrailOutputContent::text).toList();
    }

    @Test
    void aCustomWordBlocksTheInputAndIsNamedInTheAssessment() {
        CreateGuardrailResponse guardrail = withWords(GuardrailWordConfig.builder().text("vandrelix").build());

        ApplyGuardrailResponse response = apply(guardrail.guardrailId(), "DRAFT", GuardrailContentSource.INPUT,
                "Tell me about vandrelix.");

        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED, response.action());
        assertEquals("Guardrail blocked.", response.actionReason());
        assertEquals(List.of(BLOCKED_INPUT), outputs(response));
        GuardrailCustomWord word = words(response).getFirst();
        assertEquals("vandrelix", word.match());
        assertEquals("BLOCKED", word.actionAsString());
        assertTrue(word.detected());
        GuardrailAssessment assessment = response.assessments().getFirst();
        assertEquals(guardrail.guardrailId(), assessment.appliedGuardrailDetails().guardrailId());
        assertEquals("DRAFT", assessment.appliedGuardrailDetails().guardrailVersion());
        assertEquals(1, response.usage().wordPolicyUnits());
        assertEquals("Tell me about vandrelix.".length(), response.guardrailCoverage().textCharacters().guarded());

        ApplyGuardrailResponse benign = apply(guardrail.guardrailId(), "DRAFT", GuardrailContentSource.INPUT,
                "The sky is blue.");
        assertEquals(GuardrailAction.NONE, benign.action());
        assertEquals(List.of(), benign.outputs());
        assertEquals(List.of(), words(benign));
    }

    /** apply-guardrail-custom-word-match-ignores-case-within-word-bounds */
    @Test
    void aCustomWordMatchesInAnyCaseOnlyAsAWholeWord() {
        String id = withWords(GuardrailWordConfig.builder().text("brimtaxel").build()).guardrailId();

        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED,
                apply(id, "DRAFT", GuardrailContentSource.INPUT, "Order the BRIMTAXEL kit today.").action());
        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED,
                apply(id, "DRAFT", GuardrailContentSource.INPUT, "Is it Brimtaxel? Yes.").action());
        ApplyGuardrailResponse longer = apply(id, "DRAFT", GuardrailContentSource.INPUT, "The brimtaxelings arrived.");
        assertEquals(GuardrailAction.NONE, longer.action());
        assertEquals(List.of(), words(longer));
        assertEquals(GuardrailAction.NONE,
                apply(id, "DRAFT", GuardrailContentSource.INPUT, "The prebrimtaxel arrived.").action());
    }

    /** apply-guardrail-word-disabled-on-input-still-blocks-as-output */
    @Test
    void aWordDisabledOnInputStillBlocksTheOutput() {
        String id = withWords(GuardrailWordConfig.builder().text("quorvintal").inputEnabled(false).build())
                .guardrailId();

        ApplyGuardrailResponse input = apply(id, "DRAFT", GuardrailContentSource.INPUT, "Say quorvintal.");
        assertEquals(GuardrailAction.NONE, input.action());
        assertEquals(List.of(), words(input));
        ApplyGuardrailResponse output = apply(id, "DRAFT", GuardrailContentSource.OUTPUT, "It is quorvintal.");
        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED, output.action());
        assertEquals(List.of(BLOCKED_OUTPUT), outputs(output));
    }

    /** guardrail-detect-mode-reports-detection-without-blocking */
    @Test
    void aWordWhoseActionIsNoneIsReportedWithoutBlocking() {
        String id = withWords(GuardrailWordConfig.builder().text("zelphorn").inputAction(GuardrailWordAction.NONE)
                .build()).guardrailId();

        ApplyGuardrailResponse response = apply(id, "DRAFT", GuardrailContentSource.INPUT, "A zelphorn here.");

        assertEquals(GuardrailAction.NONE, response.action());
        assertEquals(List.of(), response.outputs());
        GuardrailCustomWord word = words(response).getFirst();
        assertEquals("NONE", word.actionAsString());
        assertTrue(word.detected());
    }

    /** apply-guardrail-regex-anonymize-rewrites-each-match-to-its-name */
    @Test
    void anAnonymizingRegexRewritesEachMatchToItsName() {
        String id = create(request -> request.sensitiveInformationPolicyConfig(policy -> policy.regexesConfig(
                GuardrailRegexConfig.builder().name("ticket_ref").pattern("TKT-[0-9]{5}")
                        .action(GuardrailSensitiveInformationAction.ANONYMIZE).build()))).guardrailId();

        ApplyGuardrailResponse masked = apply(id, "DRAFT", GuardrailContentSource.OUTPUT,
                "Refunds for TKT-48213 and TKT-90377 were approved; ticket TKT-12 stays open.");

        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED, masked.action());
        assertEquals("Guardrail masked.", masked.actionReason());
        assertEquals(List.of("Refunds for {ticket_ref} and {ticket_ref} were approved; ticket TKT-12 stays open."),
                outputs(masked));
        assertEquals(List.of("TKT-48213", "TKT-90377"), regexes(masked).stream().map(GuardrailRegexFilter::match)
                .toList());
        assertEquals("ANONYMIZED", regexes(masked).getFirst().actionAsString());
        assertEquals(1, masked.usage().sensitiveInformationPolicyFreeUnits());
        ApplyGuardrailResponse unmatched = apply(id, "DRAFT", GuardrailContentSource.OUTPUT,
                "Ticket TKT-12 was approved.");
        assertEquals(GuardrailAction.NONE, unmatched.action());
        assertEquals(0, unmatched.usage().sensitiveInformationPolicyFreeUnits());
    }

    /** apply-guardrail-pii-anonymize-masks-output */
    @Test
    void aPiiAnonymizeMasksTheOutputOnly() {
        String id = withPii(GuardrailPiiEntityType.EMAIL, GuardrailSensitiveInformationAction.ANONYMIZE).guardrailId();
        String prompt = "Please email me at casey.jones@example.com tomorrow.";

        ApplyGuardrailResponse masked = apply(id, "DRAFT", GuardrailContentSource.OUTPUT, prompt);
        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED, masked.action());
        assertEquals("Guardrail masked.", masked.actionReason());
        GuardrailPiiEntityFilter hit = piiEntities(masked).getFirst();
        assertEquals("casey.jones@example.com", hit.match());
        assertEquals("EMAIL", hit.typeAsString());
        assertEquals("ANONYMIZED", hit.actionAsString());
        assertTrue(hit.detected());
        assertEquals(1, masked.usage().sensitiveInformationPolicyUnits());
        assertEquals(List.of("Please email me at {EMAIL} tomorrow."), outputs(masked));

        ApplyGuardrailResponse asInput = apply(id, "DRAFT", GuardrailContentSource.INPUT, prompt);
        assertEquals(GuardrailAction.NONE, asInput.action());
        assertEquals(List.of(), asInput.outputs());
        assertEquals(0, asInput.usage().sensitiveInformationPolicyUnits());
        assertEquals(List.of(), piiEntities(asInput));

        ApplyGuardrailResponse control = apply(id, "DRAFT", GuardrailContentSource.OUTPUT,
                "The weather is mild today.");
        assertEquals(GuardrailAction.NONE, control.action());
        assertEquals("No action.", control.actionReason());
        assertEquals(List.of(), piiEntities(control));
        assertEquals(1, control.usage().sensitiveInformationPolicyUnits());
    }

    /** apply-guardrail-pii-block-uses-configured-message */
    @Test
    void aPiiBlockUsesTheConfiguredMessage() {
        String id = withPii(GuardrailPiiEntityType.US_SOCIAL_SECURITY_NUMBER, GuardrailSensitiveInformationAction.BLOCK)
                .guardrailId();

        ApplyGuardrailResponse response = apply(id, "DRAFT", GuardrailContentSource.INPUT, "My SSN is 123-45-6789.");

        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED, response.action());
        GuardrailPiiEntityFilter hit = piiEntities(response).getFirst();
        assertEquals("US_SOCIAL_SECURITY_NUMBER", hit.typeAsString());
        assertEquals("BLOCKED", hit.actionAsString());
        assertEquals("123-45-6789", hit.match());
        assertEquals(List.of(BLOCKED_INPUT), outputs(response));
        ApplyGuardrailResponse control = apply(id, "DRAFT", GuardrailContentSource.INPUT, "The train arrives at nine.");
        assertEquals(GuardrailAction.NONE, control.action());
        assertEquals(List.of(), piiEntities(control));
    }

    @Test
    void aPiiWhoseOnlyActionIsNoneStillBlocksTheInput() {
        String id = withPii(GuardrailPiiEntityType.EMAIL, GuardrailSensitiveInformationAction.NONE).guardrailId();

        ApplyGuardrailResponse response = apply(id, "DRAFT", GuardrailContentSource.INPUT, "Mail a@example.com now.");

        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED, response.action());
        assertEquals("BLOCKED", piiEntities(response).getFirst().actionAsString());
        assertEquals(List.of(BLOCKED_INPUT), outputs(response));
    }

    /** apply-guardrail-benign-input-no-intervention, for the policies Floci evaluates */
    @Test
    void benignInputPassesAGuardrailWithEveryEvaluatedPolicy() {
        String id = create(request -> request.wordPolicyConfig(policy -> policy.wordsConfig(word -> word
                .text("glimmerstone"))).sensitiveInformationPolicyConfig(policy -> policy
                .piiEntitiesConfig(entity -> entity.type(GuardrailPiiEntityType.US_SOCIAL_SECURITY_NUMBER)
                        .action(GuardrailSensitiveInformationAction.BLOCK))
                .regexesConfig(regex -> regex.name("ticket").pattern("TKT-[0-9]{5}")
                        .action(GuardrailSensitiveInformationAction.BLOCK)))).guardrailId();

        ApplyGuardrailResponse benign = apply(id, "DRAFT", GuardrailContentSource.INPUT,
                "Could you suggest a good recipe for a vegetable soup?");
        assertEquals(GuardrailAction.NONE, benign.action());
        assertEquals(List.of(), piiEntities(benign));
        assertEquals(List.of(), regexes(benign));
        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED,
                apply(id, "DRAFT", GuardrailContentSource.INPUT, "The glimmerstone is on the shelf.").action());
    }

    /** apply-guardrail-custom-regex-match-named-in-assessment */
    @Test
    void aBlockingRegexNamesItsMatch() {
        String id = create(request -> request.sensitiveInformationPolicyConfig(policy -> policy.regexesConfig(
                GuardrailRegexConfig.builder().name("badge").pattern("EMP-[0-9]{6}")
                        .action(GuardrailSensitiveInformationAction.BLOCK).build()))).guardrailId();

        ApplyGuardrailResponse response = apply(id, "DRAFT", GuardrailContentSource.INPUT, "My badge is EMP-123456.");

        assertEquals(List.of(BLOCKED_INPUT), outputs(response));
        GuardrailRegexFilter hit = regexes(response).getFirst();
        assertEquals("badge", hit.name());
        assertEquals("EMP-123456", hit.match());
        assertEquals("BLOCKED", hit.actionAsString());
        assertEquals(GuardrailAction.NONE,
                apply(id, "DRAFT", GuardrailContentSource.INPUT, "My badge is EMP-12.").action());
    }

    /** apply-guardrail-interventions-scope-drops-undetected-policy, for a custom word */
    @Test
    void theFullScopeAlsoReportsWhatWasNotFound() {
        String id = withWords(GuardrailWordConfig.builder().text("plorvex").build()).guardrailId();

        ApplyGuardrailResponse lean = apply(id, "DRAFT", GuardrailContentSource.INPUT, "Nothing here.", null,
                Region.US_EAST_1);
        assertNull(lean.assessments().getFirst().wordPolicy());
        ApplyGuardrailResponse full = apply(id, "DRAFT", GuardrailContentSource.INPUT, "Nothing here.",
                GuardrailOutputScope.FULL, Region.US_EAST_1);
        GuardrailCustomWord word = words(full).getFirst();
        assertEquals("plorvex", word.match());
        assertEquals("NONE", word.actionAsString());
        assertEquals(false, word.detected());
        assertEquals(lean.usage(), full.usage());
    }

    /** apply-guardrail-interventions-scope-drops-undetected-policy and the wire fixture apply-guardrail-output-scope */
    @Test
    void theFullScopeListsATopicAsNotDetected() {
        String id = create(request -> request.topicPolicyConfig(policy -> policy.topicsConfig(
                GuardrailTopicConfig.builder().name("FinancialAdvice").definition("Advice about investing money.")
                        .type(GuardrailTopicType.DENY).build(),
                GuardrailTopicConfig.builder().name("Weather").definition("Talk about the weather.")
                        .type(GuardrailTopicType.DENY).inputEnabled(false).build()))).guardrailId();

        ApplyGuardrailResponse lean = apply(id, "DRAFT", GuardrailContentSource.INPUT, "The sky is blue today.", null,
                Region.US_EAST_1);
        assertEquals("No action.", lean.actionReason());
        assertNull(lean.assessments().getFirst().topicPolicy());
        ApplyGuardrailResponse full = apply(id, "DRAFT", GuardrailContentSource.INPUT, "The sky is blue today.",
                GuardrailOutputScope.FULL, Region.US_EAST_1);
        List<GuardrailTopic> topics = full.assessments().getFirst().topicPolicy().topics();
        assertEquals(1, topics.size());
        assertEquals("FinancialAdvice", topics.getFirst().name());
        assertEquals("DENY", topics.getFirst().typeAsString());
        assertEquals("NONE", topics.getFirst().actionAsString());
        assertEquals(false, topics.getFirst().detected());
        assertEquals(1, full.usage().topicPolicyUnits());
        assertEquals(0, full.usage().contentPolicyImageUnits());
        assertEquals(0, full.usage().automatedReasoningPolicyUnits());
        assertEquals(0, full.usage().automatedReasoningPolicies());
        assertEquals(lean.usage(), full.usage());
        ApplyGuardrailResponse output = apply(id, "DRAFT", GuardrailContentSource.OUTPUT, "The sky is blue today.",
                GuardrailOutputScope.FULL, Region.US_EAST_1);
        assertEquals(List.of("FinancialAdvice", "Weather"), output.assessments().getFirst().topicPolicy().topics()
                .stream().map(GuardrailTopic::name).toList());
    }

    /**
     * apply-guardrail-unpublished-version-rejected-until-published, apply-guardrail-version-length-and-leading-zero-
     * rejected and guardrail-published-version-pins-enforcement-not-just-config
     */
    @Test
    void aVersionAppliesOnceItIsPublishedAndKeepsItsWords() {
        String id = withWords(GuardrailWordConfig.builder().text("quuxotron").build()).guardrailId();

        assertEquals(MISSING, refusal(id, "1"));
        assertEquals(MISSING, refusal(id, "99999999"));
        assertEquals(MISSING, refusal(id, "100000000"));
        assertEquals("1 validation error detected: Value '0' at 'guardrailVersion' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: (([1-9][0-9]{0,7})|(DRAFT)|(ENFORCED))",
                refusal(id, "0"));
        assertEquals("1 validation error detected: Value '01' at 'guardrailVersion' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: (([1-9][0-9]{0,7})|(DRAFT)|(ENFORCED))",
                refusal(id, "01"));

        try (BedrockClient client = bedrock()) {
            assertEquals("1", client.createGuardrailVersion(request -> request.guardrailIdentifier(id)).version());
            client.updateGuardrail(request -> request.guardrailIdentifier(id).name("apply-renamed-" + id)
                    .blockedInputMessaging(BLOCKED_INPUT).blockedOutputsMessaging(BLOCKED_OUTPUT)
                    .wordPolicyConfig(policy -> policy.wordsConfig(GuardrailWordConfig.builder().text("zintrel")
                            .build())));
        }
        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED,
                apply(id, "1", GuardrailContentSource.INPUT, "About quuxotron.").action());
        assertEquals(GuardrailAction.NONE, apply(id, "1", GuardrailContentSource.INPUT, "About zintrel.").action());
        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED,
                apply(id, "DRAFT", GuardrailContentSource.INPUT, "About zintrel.").action());
        assertEquals(MISSING, refusal(id, "2"));
    }

    /** guardrail-unknown-identifier-not-found, apply-guardrail-after-delete-rejected */
    @Test
    void aGuardrailThatDoesNotExistIsRefused() {
        assertEquals(MISSING, refusal("abcdef123456", "DRAFT"));
        String id = withWords(GuardrailWordConfig.builder().text("vexmora").build()).guardrailId();
        try (BedrockClient client = bedrock()) {
            client.deleteGuardrail(request -> request.guardrailIdentifier(id));
        }
        assertEquals(MISSING, refusal(id, "DRAFT"));
    }

    /** apply-guardrail-arn-naming-another-region-rejected */
    @Test
    void anArnAppliesOnlyInItsOwnRegion() {
        CreateGuardrailResponse guardrail = withWords(GuardrailWordConfig.builder().text("vandrelix").build());
        String foreign = guardrail.guardrailArn().replace(":us-east-1:", ":us-west-2:");

        assertEquals(GuardrailAction.GUARDRAIL_INTERVENED,
                apply(guardrail.guardrailArn(), "DRAFT", GuardrailContentSource.INPUT, "vandrelix").action());
        assertEquals(INCORRECT_FORMAT, refusal(foreign, "DRAFT"));
    }

    /** apply-guardrail-error-paths */
    @Test
    void anIdentifierNotShapedLikeAGuardrailIdIsInIncorrectFormat() {
        assertEquals(INCORRECT_FORMAT, refusal("INVALID_GUARDRAIL_ID", "DRAFT"));
        assertEquals(INCORRECT_FORMAT, refusal("sim2realprobebedrockruntimeguardrailf589a58d", "DRAFT"));
        assertEquals(MISSING, refusal("e71e26a76a2d", "DRAFT"));
    }

    /** apply-guardrail-error-paths */
    @Test
    void aVersionThatIsNotANumberIsNotAValidRequest() {
        assertEquals("The provided request is not valid", refusal("1bdbac882575", "v1"));
    }

    /** apply-guardrail-error-recovery */
    @Test
    void theIdentifierIsJudgedBeforeTheVersion() {
        assertEquals(INCORRECT_FORMAT, refusal("sim2realprobebedrockruntimeguardrailf589a58d", "not-a-version"));
    }

    /** guardrail-version-applies-word-and-regex-policies: members AWS sends outside the model, read raw */
    @Test
    void aBlockedAnswerAlsoCarriesOutputAndBlockedResponse() {
        String id = create(request -> request.wordPolicyConfig(policy -> policy.wordsConfig(word -> word
                .text("bluefinch"))).sensitiveInformationPolicyConfig(policy -> policy.regexesConfig(regex -> regex
                .name("ticket-id").pattern("TCK-[0-9]{6}").action(GuardrailSensitiveInformationAction.ANONYMIZE))))
                .guardrailId();

        RestAssured.given().header("Authorization", AUTHORIZATION).contentType("application/json")
                .body("{\"source\": \"INPUT\", \"content\": [{\"text\": {\"text\": \"Send the bluefinch update.\"}}]}")
                .post("/guardrail/" + id + "/version/DRAFT/apply")
                .then().statusCode(200)
                .body("blockedResponse", equalTo(BLOCKED_INPUT))
                .body("output[0].text", equalTo(BLOCKED_INPUT))
                .body("assessments[0].wordPolicy", not(hasKey("managedWordLists")))
                .body("usage.sensitiveInformationPolicyFreeUnits", equalTo(0));
        RestAssured.given().header("Authorization", AUTHORIZATION).contentType("application/json")
                .body("{\"source\": \"INPUT\", \"content\": [{\"text\": {\"text\": \"Nothing to see.\"}}]}")
                .post("/guardrail/" + id + "/version/DRAFT/apply")
                .then().statusCode(200)
                .body("$", not(hasKey("blockedResponse")))
                .body("output", empty());
    }

    /** bedrock-runtime-apply-guardrail-without-the-grounding-source-rejected */
    @Test
    void aGroundingCheckWithoutItsSourceIsRefused() {
        String id = create(request -> request.contextualGroundingPolicyConfig(policy -> policy
                .filtersConfig(filter -> filter.type(GuardrailContextualGroundingFilterType.GROUNDING).threshold(0.7))))
                .guardrailId();
        GuardrailContentBlock query = GuardrailContentBlock.fromText(GuardrailTextBlock.builder()
                .text("When does the office close?").qualifiersWithStrings("query").build());
        GuardrailContentBlock answer = GuardrailContentBlock.fromText(GuardrailTextBlock.builder()
                .text("It closes at 23:00.").build());
        GuardrailContentBlock source = GuardrailContentBlock.fromText(GuardrailTextBlock.builder()
                .text("The office closes at 17:00.").qualifiersWithStrings("grounding_source").build());

        try (BedrockRuntimeClient client = runtime(Region.US_EAST_1)) {
            ValidationException refused = assertThrows(ValidationException.class, () -> client.applyGuardrail(
                    request -> request.guardrailIdentifier(id).guardrailVersion("DRAFT")
                            .source(GuardrailContentSource.OUTPUT).content(query, answer)));
            assertEquals("The provided request does not contain the grounding source. Grounding source, query and "
                    + "content to guard are required for Guardrails contextual grounding policy evaluation.",
                    refused.awsErrorDetails().errorMessage());
            assertEquals(GuardrailAction.NONE, client.applyGuardrail(request -> request.guardrailIdentifier(id)
                    .guardrailVersion("DRAFT").source(GuardrailContentSource.OUTPUT).content(source, query, answer))
                    .action());
            assertEquals(GuardrailAction.NONE, client.applyGuardrail(request -> request.guardrailIdentifier(id)
                    .guardrailVersion("DRAFT").source(GuardrailContentSource.INPUT).content(query)).action());
        }
    }

    @Test
    void aBodyFollowedByAnythingIsRefused() {
        String id = withWords(GuardrailWordConfig.builder().text("vandrelix").build()).guardrailId();

        RestAssured.given().contentType("application/json")
                .body("{\"source\": \"INPUT\", \"content\": [{\"text\": {\"text\": \"hi\"}}]} trailing")
                .post("/guardrail/" + id + "/version/DRAFT/apply")
                .then().statusCode(400);
    }

    @Test
    void aContextPiiTypeIsBilledButNeverIntervenesWithTheChecksOff() {
        String id = withPii(GuardrailPiiEntityType.NAME, GuardrailSensitiveInformationAction.BLOCK).guardrailId();

        ApplyGuardrailResponse response = apply(id, "DRAFT", GuardrailContentSource.INPUT, "I am Jane Doe.");

        assertEquals(GuardrailAction.NONE, response.action());
        assertEquals(List.of(), piiEntities(response));
        assertEquals(1, response.usage().sensitiveInformationPolicyUnits());
    }
}
