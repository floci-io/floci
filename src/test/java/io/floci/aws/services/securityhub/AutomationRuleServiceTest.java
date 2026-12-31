package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.securityhub.model.SecurityHubAutomationRule;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.securityhub.SecurityHubFixtures.assertRefused;
import static io.floci.aws.services.securityhub.SecurityHubFixtures.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AutomationRuleServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String CRITERIA = "'Criteria':{'Title':[{'Value':'open','Comparison':'EQUALS'}]}";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-15T10:00:00Z"));
    private AutomationRuleService service;

    @BeforeEach
    void setUp() {
        OrganizationsService organizations = mock(OrganizationsService.class);
        SecurityHubService hub = new SecurityHubService(storage, regions, organizations);
        hub.enableSecurityHub(REGION, json("{}"));
        service = service(hub);
    }

    private AutomationRuleService service(SecurityHubService hub) {
        RequestCallerResolver callers = mock(RequestCallerResolver.class);
        when(callers.caller()).thenReturn(IamService.CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":root",
                ACCOUNT));
        return new AutomationRuleService(storage, hub, regions, callers, clock);
    }

    @Test
    void rulesApplyInOrderToTheFindingAsItWasProvided() {
        rule(2, "'Severity':{'Label':'LOW'},'Confidence':20", "");
        rule(1, "'Title':'ignored','Severity':{'Label':'CRITICAL'},'Note':{'Text':'t','UpdatedBy':'u'}", "");
        ObjectNode finding = finding();
        service.findingRules(REGION).apply(finding.deepCopy(), finding, clock.instant());

        assertEquals("LOW", finding.path("Severity").path("Label").asString());
        assertEquals(1, finding.path("Severity").path("Normalized").asInt());
        assertEquals("8", finding.path("Severity").path("Original").asString());
        assertEquals(20, finding.path("Confidence").asInt());
        assertEquals("2026-12-15T10:00:00Z", finding.path("Note").path("UpdatedAt").asString());
    }

    @Test
    void ofTwoRulesWithOneOrderTheOneEditedLastAppliesLast() {
        String first = rule(1, "'Confidence':1", "");
        clock.advance(Duration.ofSeconds(1));
        rule(1, "'Confidence':2", "");
        assertEquals(2, applied().path("Confidence").asInt());

        clock.advance(Duration.ofMillis(500));
        service.update(REGION, json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + first + "'}]}"));
        assertEquals(1, applied().path("Confidence").asInt());
    }

    @Test
    void aTerminalRuleIsTheLastAndADisabledOneIsSkipped() {
        rule(1, "'Confidence':1", ",'RuleStatus':'DISABLED','IsTerminal':true");
        String terminal = rule(2, "'Confidence':2", ",'IsTerminal':true");
        rule(3, "'Confidence':3", "");
        assertEquals(2, applied().path("Confidence").asInt());

        service.update(REGION, json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + terminal
                + "','Criteria':{'Title':[{'Value':'shut'}]}}]}"));
        assertEquals(3, applied().path("Confidence").asInt());
        assertTrue(service.findingRules("eu-west-1").isEmpty());
    }

    @Test
    void anUpdateWithAnItemThatIsNotValidChangesNothing() {
        String arn = rule(1, "'Confidence':1", "");
        JsonNode request = json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + arn + "','RuleOrder':5},"
                + "{'RuleArn':'" + arn + "','Criteria':{}}]}");
        assertRefused("InvalidInputException", () -> service.update(REGION, request));
        assertEquals(1, service.list(REGION, null, null).items().getFirst().order());

        AutomationRuleService.Batch batch = service.update(REGION, json("{'UpdateAutomationRulesRequestItems':["
                + "{'RuleArn':'" + arn + "','RuleOrder':5},{'RuleArn':'" + arn + "x'}]}"));
        assertEquals(List.of(arn + "x"), batch.unknown());
        assertEquals(5, batch.rules().getFirst().order());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{'RuleOrder':0," + "'RuleName':'r','Description':'d'," + CRITERIA
        + ",'Actions':[{'Type':'FINDING_FIELDS_UPDATE','FindingFieldsUpdate':{'Confidence':1}}]}",
        "{'RuleOrder':1,'RuleName':'r','Description':'d','Criteria':{},"
        + "'Actions':[{'Type':'FINDING_FIELDS_UPDATE','FindingFieldsUpdate':{'Confidence':1}}]}",
        "{'RuleOrder':1,'RuleName':'r','Description':'d'," + CRITERIA + ",'Actions':[]}",
        "{'RuleOrder':1,'RuleName':'r','Description':'d'," + CRITERIA
        + ",'Actions':[{'Type':'FINDING_FIELDS_UPDATE'}]}",
        "{'RuleOrder':1,'RuleName':'r','Description':'d'," + CRITERIA + ",'Actions':[{'Type':'FINDING_FIELDS_UPDATE',"
        + "'FindingFieldsUpdate':{'Confidence':101}}]}"})
    void aRuleThatIsNotValidIsRefused(String request) {
        assertRefused("InvalidInputException", () -> service.create(REGION, json(request)));
        assertTrue(service.list(REGION, null, null).items().isEmpty());
    }

    @Test
    void tagsAreReadFromTheRuleTheArnNames() {
        String arn = rule(1, "'Confidence':1", ",'Tags':{'team1':'red'}");
        service.tag(REGION, arn, Map.of("env", "dev"));
        service.untag(REGION, arn, List.of("team1"));
        assertEquals(Map.of("env", "dev"), service.storedTags(arn));
        assertTrue(service.storedTags(arn + "x").isEmpty());
        assertRefused("ResourceNotFoundException", () -> service.tags("eu-west-1", arn));
    }

    @Test
    void aMemberCannotChangeTheTagsOfARuleItMadeBefore() {
        String arn = rule(1, "'Confidence':1", ",'Tags':{'team':'red'}");
        SecurityHubService joined = mock(SecurityHubService.class);
        when(joined.administratorOf(REGION)).thenReturn("222222222222");
        AutomationRuleService member = service(joined);
        assertRefused("AccessDeniedException", () -> member.tag(REGION, arn, Map.of("env", "dev")));
        assertRefused("AccessDeniedException", () -> member.untag(REGION, arn, List.of("team")));
        assertEquals(Map.of("team", "red"), member.tags(REGION, arn));
    }

    @Test
    void aRuleUpdatedBetweenTwoPagesIsListedOnce() {
        List<String> arns = new ArrayList<>();
        for (int number = 1; number <= 3; number++) {
            arns.add(rule(number, "'Confidence':1", ""));
            clock.advance(Duration.ofMillis(5));
        }
        PaginatedResult<SecurityHubAutomationRule> page = service.list(REGION, 1, null);
        assertEquals(arns.getFirst(), page.items().getFirst().arn());
        service.update(REGION, json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + arns.getFirst()
                + "','RuleOrder':9},{'RuleArn':'" + arns.get(2) + "','RuleOrder':1}]}"));
        assertEquals(arns.subList(1, 3), service.list(REGION, 5, page.nextToken()).items().stream()
                .map(SecurityHubAutomationRule::arn).toList());
    }

    @Test
    void anAccountCanHaveAHundredRules() {
        for (int number = 1; number <= 100; number++) {
            rule(number, "'Confidence':1", "");
        }
        assertRefused("LimitExceededException", () -> rule(1, "'Confidence':1", ""));
        List<SecurityHubAutomationRule> rules = service.list(REGION, null, null).items();
        assertEquals(100, rules.size());
        assertFalse(rules.getFirst().terminal());
    }

    private String rule(int order, String update, String more) {
        return service.create(REGION, json("{'RuleOrder':" + order + ",'RuleName':'r','Description':'d'," + CRITERIA
                + ",'Actions':[{'Type':'FINDING_FIELDS_UPDATE','FindingFieldsUpdate':{" + update + "}}]" + more + "}"));
    }

    private ObjectNode applied() {
        ObjectNode finding = finding();
        service.findingRules(REGION).apply(finding.deepCopy(), finding, clock.instant());
        return finding;
    }

    private static ObjectNode finding() {
        return (ObjectNode) json("{'Title':'open','Severity':{'Label':'HIGH','Normalized':70,'Original':'8'}}");
    }
}
