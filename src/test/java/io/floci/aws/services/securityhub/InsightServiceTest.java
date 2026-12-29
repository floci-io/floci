package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.securityhub.model.SecurityHubInsight;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static io.floci.aws.services.securityhub.SecurityHubFixtures.assertRefused;
import static io.floci.aws.services.securityhub.SecurityHubFixtures.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The insights and the custom action targets of an account. */
class InsightServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String FILTERS = "'Filters':{'Title':[{'Value':'open','Comparison':'EQUALS'}]}";

    private final SecurityHubFindingsService findings = mock(SecurityHubFindingsService.class);
    private InsightService insights;
    private ActionTargetService targets;

    @BeforeEach
    void setUp() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        SecurityHubService hub = new SecurityHubService(storage, regions, mock(OrganizationsService.class));
        hub.enableSecurityHub(REGION, json("{}"));
        insights = new InsightService(storage, hub, findings, regions);
        targets = new ActionTargetService(storage, hub, regions);
    }

    @Test
    void anUpdateKeepsWhatItDoesNotGive() {
        String arn = insight("first");
        insights.update(REGION, arn, json("{'Name':'second','GroupByAttribute':null}"));
        insights.update(REGION, arn, json("{'GroupByAttribute':'ResourceType'}"));
        SecurityHubInsight insight = insights.insights(REGION, json("{'InsightArns':['" + arn + "']}"))
                .items().getFirst();
        assertEquals("second", insight.name());
        assertEquals("ResourceType", insight.groupByAttribute());
        assertEquals("open", insight.filters().path("Title").path(0).path("Value").asString());

        assertRefused("InvalidInputException", () -> insights.update(REGION, arn,
                json("{'Name':'third','GroupByAttribute':'Nothing'}")));
        assertEquals("second", insights.forResults(REGION, arn).name());
    }

    @Test
    void resultsCountEveryValueTheMostFrequentFirst() {
        String arn = insight("types");
        insights.update(REGION, arn, json("{'GroupByAttribute':'ResourceType'}"));
        when(findings.matching(eq(REGION), any())).thenReturn(List.of(
                finding("AwsS3Bucket", "AwsIamRole"), finding("AwsIamRole", "AwsIamRole"), finding("AwsEc2Vpc")));
        assertEquals(List.of(new InsightService.Count("AwsIamRole", 2), new InsightService.Count("AwsEc2Vpc", 1),
                        new InsightService.Count("AwsS3Bucket", 1)),
                insights.results(REGION, insights.forResults(REGION, arn)));
    }

    @Test
    void anInsightIsReadInItsOwnRegionOnly() {
        String arn = insight("one");
        String other = arn.replace(REGION, "eu-west-1");
        assertRefused("ResourceNotFoundException", () -> insights.delete(REGION, other));
        assertRefused("ResourceNotFoundException", () -> insights.insights(REGION,
                json("{'InsightArns':['" + arn + "','" + other + "']}")));
        assertRefused("InvalidInputException", () -> insights.forResults(REGION, other));
        assertRefused("InvalidAccessException", () -> insights.insights("eu-west-1", json("{}")));
    }

    @Test
    void anAccountCanHaveAHundredInsights() {
        for (int number = 1; number <= 100; number++) {
            insight("i" + number);
        }
        assertRefused("LimitExceededException", () -> insight("more"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'Name':'n','GroupByAttribute':'ResourceId'}",
        "{'Name':'n'," + FILTERS + "}",
        "{'Name':'n'," + FILTERS + ",'GroupByAttribute':'CreatedAt'}",
        "{'Name':'n','Filters':{'Nothing':[{'Value':'a','Comparison':'EQUALS'}]},'GroupByAttribute':'ResourceId'}"})
    void anInsightThatIsNotValidIsRefused(String request) {
        assertRefused("InvalidInputException", () -> insights.create(REGION, json(request)));
        assertTrue(insights.insights(REGION, json("{}")).items().isEmpty());
    }

    @Test
    void actionTargetsAreCountedAndTheirNamesChecked() {
        for (int number = 1; number <= 50; number++) {
            targets.create(REGION, target("id" + number, "name"));
        }
        assertRefused("LimitExceededException", () -> targets.create(REGION, target("more", "name")));
        assertRefused("ResourceConflictException", () -> targets.create(REGION, target("id1", "name")));
        String arn = "arn:aws:securityhub:us-east-1:" + ACCOUNT + ":action/custom/id1";
        assertRefused("InvalidInputException", () -> targets.update(REGION, arn,
                json("{'Name':'" + "n".repeat(21) + "'}")));
        targets.delete(REGION, arn);
        assertRefused("InvalidInputException", () -> targets.create(REGION, target("with-hyphen", "name")));
        assertRefused("InvalidInputException", () -> targets.create(REGION, target("a".repeat(21), "name")));
        targets.create(REGION, target("a".repeat(20), "n".repeat(20)));
    }

    private String insight(String name) {
        return insights.create(REGION, json("{'Name':'" + name + "'," + FILTERS + ",'GroupByAttribute':'ResourceId'}"));
    }

    private static JsonNode target(String id, String name) {
        return json("{'Id':'" + id + "','Name':'" + name + "','Description':'d'}");
    }

    private static ObjectNode finding(String... types) {
        ObjectNode finding = JacksonConfig.jsonMapper().createObjectNode();
        for (String type : types) {
            finding.withArray("Resources").addObject().put("Type", type);
        }
        return finding;
    }
}
