package io.floci.aws.services.accessanalyzer;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.accessanalyzer.AccessAnalyzerClient;
import software.amazon.awssdk.services.accessanalyzer.model.AccessAnalyzerException;
import software.amazon.awssdk.services.accessanalyzer.model.ArchiveRuleSummary;
import software.amazon.awssdk.services.accessanalyzer.model.ConflictException;
import software.amazon.awssdk.services.accessanalyzer.model.Criterion;
import software.amazon.awssdk.services.accessanalyzer.model.InlineArchiveRule;
import software.amazon.awssdk.services.accessanalyzer.model.ListArchiveRulesResponse;
import software.amazon.awssdk.services.accessanalyzer.model.ResourceNotFoundException;
import software.amazon.awssdk.services.accessanalyzer.model.ServiceQuotaExceededException;
import software.amazon.awssdk.services.accessanalyzer.model.Type;
import software.amazon.awssdk.services.accessanalyzer.model.ValidationException;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ArchiveRulesIntegrationTest {

    private static final String ANALYZER = "_rules";
    private static final Map<String, Criterion> BUCKETS =
            Map.of("resourceType", Criterion.builder().eq("AWS::S3::Bucket").build());
    private static final Map<String, Criterion> QUEUES =
            Map.of("resourceType", Criterion.builder().eq("AWS::SQS::Queue").build());

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = TestAccounts.randomId();
    private AccessAnalyzerClient client;
    private String analyzerArn;

    @BeforeEach
    void createAnalyzer() {
        client = client(Region.US_EAST_1);
        analyzerArn = client.createAnalyzer(r -> r.analyzerName(ANALYZER).type(Type.ACCOUNT)).arn();
        cleanup.register(() -> {
            if (!client.listAnalyzers(r -> {}).analyzers().isEmpty()) {
                client.deleteAnalyzer(r -> r.analyzerName(ANALYZER));
            }
        });
    }

    private AccessAnalyzerClient client(Region region) {
        AccessAnalyzerClient created = AwsTestClients.create(AccessAnalyzerClient.builder(), account, region);
        cleanup.register(created::close);
        return created;
    }

    @Test
    void aRuleKeepsEveryCriterionItsFilterGives() {
        Map<String, Criterion> filter = Map.of(
                "resourceType", Criterion.builder().eq("AWS::SQS::Queue", "AWS::KMS::Key").build(),
                "principal.AWS", Criterion.builder().neq("111122223333").build(),
                "resource", Criterion.builder().contains("shared-").build(),
                "error", Criterion.builder().exists(false).build());

        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("all").filter(filter));

        ArchiveRuleSummary rule = rule("all");
        assertEquals("all", rule.ruleName());
        assertEquals(filter, rule.filter());
        assertEquals(rule.createdAt(), rule.updatedAt());
        assertEquals(0, rule.createdAt().getNano());
        assertEquals(List.of(rule), client.listArchiveRules(r -> r.analyzerName(ANALYZER)).archiveRules());
    }

    @Test
    void anUpdateReplacesTheFilterUnderATokenSeenBeforeToo() {
        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("changed").filter(BUCKETS));
        ArchiveRuleSummary created = rule("changed");

        client.updateArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("changed").filter(QUEUES).clientToken("t"));
        assertEquals(QUEUES, rule("changed").filter());
        client.updateArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("changed").filter(BUCKETS).clientToken("t"));

        assertEquals(BUCKETS, rule("changed").filter());
        assertEquals(created.createdAt(), rule("changed").createdAt());
    }

    @Test
    void aRepeatedCreateChangesNothingAndAnotherFilterIsRefused() {
        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("once").filter(BUCKETS).clientToken("t"));
        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("once").filter(BUCKETS).clientToken("t"));
        assertEquals(1, client.listArchiveRules(r -> r.analyzerName(ANALYZER)).archiveRules().size());

        for (String token : List.of("t", "u")) {
            ConflictException refused = assertThrows(ConflictException.class, () -> client.createArchiveRule(r ->
                    r.analyzerName(ANALYZER).ruleName("once").filter(QUEUES).clientToken(token)));
            assertMessage("Archive rule with the same name already exists", refused);
        }
        assertEquals(BUCKETS, rule("once").filter());
    }

    @Test
    void aDeletedRuleIsGoneAndItsDeleteCanBeRepeated() {
        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("gone").filter(BUCKETS));
        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("kept").filter(QUEUES));

        client.deleteArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("gone"));
        client.deleteArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("gone"));

        assertMessage("Archive rule not found", assertThrows(ResourceNotFoundException.class, () -> rule("gone")));
        assertMessage("Archive rule not found", assertThrows(ResourceNotFoundException.class, () ->
                client.updateArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("gone").filter(QUEUES))));
        assertEquals(QUEUES, rule("kept").filter());
    }

    @Test
    void rulesArePagedByNameAndATokenServesOnlyItsAnalyzer() {
        for (String name : List.of("c", "a", "b")) {
            client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName(name).filter(BUCKETS));
        }

        ListArchiveRulesResponse first = client.listArchiveRules(r -> r.analyzerName(ANALYZER).maxResults(2));
        assertEquals(List.of("a", "b"), first.archiveRules().stream().map(ArchiveRuleSummary::ruleName).toList());
        assertNotNull(first.nextToken());
        ListArchiveRulesResponse last = client.listArchiveRules(r ->
                r.analyzerName(ANALYZER).maxResults(2).nextToken(first.nextToken()));
        assertEquals(List.of("c"), last.archiveRules().stream().map(ArchiveRuleSummary::ruleName).toList());
        assertNull(last.nextToken());
        assertThrows(ValidationException.class, () ->
                client.listArchiveRules(r -> r.analyzerName("another").nextToken(first.nextToken())));
    }

    @Test
    void anAnalyzerIsCreatedWithItsRulesAndTakesThemWithIt() {
        client.deleteAnalyzer(r -> r.analyzerName(ANALYZER).clientToken("delete"));
        client.deleteAnalyzer(r -> r.analyzerName(ANALYZER).clientToken("delete"));
        assertMessage("Analyzer not found", assertThrows(ResourceNotFoundException.class, () ->
                client.deleteAnalyzer(r -> r.analyzerName(ANALYZER).clientToken("another"))));

        InlineArchiveRule inline = InlineArchiveRule.builder().ruleName("inline").filter(BUCKETS).build();
        assertThrows(ConflictException.class, () -> client.createAnalyzer(r ->
                r.analyzerName(ANALYZER).type(Type.ACCOUNT).archiveRules(inline, inline)));
        assertEquals(List.of(), client.listAnalyzers(r -> {}).analyzers());

        client.createAnalyzer(r -> r.analyzerName(ANALYZER).type(Type.ACCOUNT).archiveRules(inline));
        assertEquals(BUCKETS, rule("inline").filter());
        client.deleteAnalyzer(r -> r.analyzerName(ANALYZER));
        client.createAnalyzer(r -> r.analyzerName(ANALYZER).type(Type.ACCOUNT));
        assertEquals(List.of(), client.listArchiveRules(r -> r.analyzerName(ANALYZER)).archiveRules());
    }

    @Test
    void anAnalyzerHoldsAHundredRules() {
        List<InlineArchiveRule> rules = IntStream.range(0, 100)
                .mapToObj(i -> InlineArchiveRule.builder().ruleName("r" + i).filter(BUCKETS).build()).toList();
        client.deleteAnalyzer(r -> r.analyzerName(ANALYZER));
        client.createAnalyzer(r -> r.analyzerName(ANALYZER).type(Type.ACCOUNT).archiveRules(rules));

        assertThrows(ServiceQuotaExceededException.class, () ->
                client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("more").filter(BUCKETS)));
        assertThrows(ResourceNotFoundException.class, () -> rule("more"));
    }

    @Test
    void aRequestOutsideTheModelIsRefusedInAwsWords() {
        assertMessage("[object has missing required properties ([\"filter\"])]",
                assertThrows(ValidationException.class, () ->
                        client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("bare"))));
        assertMessage("[object has missing required properties ([\"filter\",\"ruleName\"])]",
                assertThrows(ValidationException.class, () ->
                        client.createArchiveRule(r -> r.analyzerName(ANALYZER))));
        ValidationException misnamed = assertThrows(ValidationException.class, () ->
                client.createArchiveRule(r -> r.analyzerName(ANALYZER).ruleName("1st").filter(BUCKETS)));
        assertMessage("[ECMA 262 regex \"[A-Za-z][A-Za-z0-9_.-]*\" does not match input string \"1st\"]", misnamed);
        assertEquals("FIELD_VALIDATION_FAILED", misnamed.reasonAsString());
        List<String> values = IntStream.range(0, 21).mapToObj(Integer::toString).toList();
        assertThrows(ValidationException.class, () -> client.createArchiveRule(r -> r.analyzerName(ANALYZER)
                .ruleName("many").filter(Map.of("resource", Criterion.builder().eq(values).build()))));
        assertEquals(List.of(), client.listArchiveRules(r -> r.analyzerName(ANALYZER)).archiveRules());
    }

    @Test
    void aMissingAnalyzerHasNoRulesToListAndTakesNone() {
        assertEquals(List.of(), client.listArchiveRules(r -> r.analyzerName("missing")).archiveRules());
        assertMessage("Analyzer not found", assertThrows(ResourceNotFoundException.class, () ->
                client.createArchiveRule(r -> r.analyzerName("missing").ruleName("r").filter(BUCKETS))));
    }

    @Test
    void anAnalyzersTagsCanBeChanged() {
        // The API models 200 for both, not the 204 a tag operation has by default.
        assertEquals(200, client.tagResource(r -> r.resourceArn(analyzerArn)
                .tags(Map.of("team", "data", "tier", "web"))).sdkHttpResponse().statusCode());
        client.tagResource(r -> r.resourceArn(analyzerArn).tags(Map.of("tier", "db")));
        assertEquals(Map.of("team", "data", "tier", "db"), tags());
        assertEquals(tags(), client.getAnalyzer(r -> r.analyzerName(ANALYZER)).analyzer().tags());

        assertEquals(200, client.untagResource(r -> r.resourceArn(analyzerArn).tagKeys("team", "never"))
                .sdkHttpResponse().statusCode());
        assertEquals(Map.of("tier", "db"), tags());
        assertThrows(ValidationException.class, () ->
                client.tagResource(r -> r.resourceArn(analyzerArn).tags(Map.of("aws:mine", "x"))));
        assertEquals(Map.of("tier", "db"), tags());
    }

    @Test
    void anArnOfAnotherAccountRegionPartitionOrResourceNamesNoAnalyzer() {
        for (String arn : List.of(analyzerArn.replace(account, TestAccounts.randomId()),
                analyzerArn.replace("us-east-1", "eu-west-1"), analyzerArn.replace("arn:aws:", "arn:aws-cn:"),
                analyzerArn + "/archive-rule/" + ANALYZER)) {
            assertThrows(ResourceNotFoundException.class, () ->
                    client.tagResource(r -> r.resourceArn(arn).tags(Map.of("team", "data"))), arn);
        }
        assertThrows(ResourceNotFoundException.class, () ->
                client(Region.EU_WEST_1).listTagsForResource(r -> r.resourceArn(analyzerArn)));
        assertTrue(tags().isEmpty());
    }

    private ArchiveRuleSummary rule(String name) {
        return client.getArchiveRule(r -> r.analyzerName(ANALYZER).ruleName(name)).archiveRule();
    }

    private Map<String, String> tags() {
        return client.listTagsForResource(r -> r.resourceArn(analyzerArn)).tags();
    }

    private static void assertMessage(String expected, AccessAnalyzerException refused) {
        assertEquals(expected, refused.awsErrorDetails().errorMessage());
    }
}
