package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.UsageLine;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CostCategoryServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private static final String SERVICE_RULE =
            "[{'Value':'%s','Rule':{'Dimensions':{'Key':'SERVICE','Values':['AmazonS3']}}}]";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CostCategoryService service = service("us-east-1");

    @Test
    void anUpdateKeepsTheRulesOfEarlierMonthsAndADeletionTheMonthsBeforeIt() {
        String arn = create("Team", "'EffectiveStart':'2026-10-01T00:00:00Z'", SERVICE_RULE.formatted("old"));
        ObjectNode updated = service.update(json("{'CostCategoryArn':'" + arn + "','RuleVersion':"
                + "'CostCategoryExpression.v1','Rules':" + SERVICE_RULE.formatted("new") + "}"));
        assertEquals("2026-12-01T00:00:00Z", updated.path("EffectiveStart").asString());

        JsonNode november = describe(arn, "2026-11-20T00:00:00Z");
        assertEquals("old", november.at("/Rules/0/Value").asString());
        assertEquals("2026-10-01T00:00:00Z", november.path("EffectiveStart").asString());
        assertEquals("2026-11-30T23:59:59Z", november.path("EffectiveEnd").asString());
        JsonNode now = describe(arn, null);
        assertEquals("new", now.at("/Rules/0/Value").asString());
        assertFalse(now.has("EffectiveEnd"));
        assertEquals("old", value("Team", usage("2026-11-05", Map.of())));
        assertEquals("new", value("Team", usage("2026-12-05", Map.of())));
        assertNull(value("Team", usage("2026-09-05", Map.of())));

        ObjectNode deleted = service.delete(json("{'CostCategoryArn':'" + arn + "'}"));
        assertEquals("2026-11-30T23:59:59Z", deleted.path("EffectiveEnd").asString());
        assertRefused("ResourceNotFoundException", "The specified ARN in the request doesn't exist.",
                () -> describe(arn, null));
        assertEquals("old", describe(arn, "2026-11-20T00:00:00Z").at("/Rules/0/Value").asString());
        assertEquals("old", value("Team", usage("2026-11-05", Map.of())));
        assertNull(value("Team", usage("2026-12-05", Map.of())));
        assertTrue(service.tags(arn).isEmpty());
        assertRefused("ResourceNotFoundException", "The specified ARN in the request doesn't exist.",
                () -> service.delete(json("{'CostCategoryArn':'" + arn + "'}")));
        // The name is free again, and the new category's months come before the deleted one's.
        create("Team", "'EffectiveStart':'2026-11-01T00:00:00Z'", SERVICE_RULE.formatted("again"));
        assertEquals("again", value("Team", usage("2026-11-05", Map.of())));
        assertEquals("old", value("Team", usage("2026-10-05", Map.of())));
    }

    @Test
    void theFirstMatchingRuleGivesTheValueAndTheDefaultValueTheRest() {
        create("Team", "'DefaultValue':'other'", """
                [{'Value':'data','Rule':{'And':[
                    {'Dimensions':{'Key':'SERVICE','Values':['Amazon'],'MatchOptions':['STARTS_WITH']}},
                    {'Not':{'Tags':{'Key':'team','Values':['web']}}},
                    {'Tags':{'Key':'env','Values':['rod'],'MatchOptions':['ENDS_WITH']}}]}},
                 {'Value':'untagged','Rule':{'Tags':{'Key':'team','MatchOptions':['ABSENT']}}},
                 {'Type':'INHERITED_VALUE','InheritedValue':{'DimensionName':'TAG','DimensionKey':'team'}}]
                """);
        create("Unit", "'EffectiveStart':'2026-12-01T00:00:00Z'",
                "[{'Value':'core','Rule':{'CostCategories':{'Key':'Team','Values':['data','web']}}}]");

        assertEquals("data", value("Team", usage("2026-12-05", Map.of("env", "prod"))));
        assertEquals("untagged", value("Team", usage("2026-12-05", Map.of())));
        assertEquals("web", value("Team", usage("2026-12-05", Map.of("team", "web", "env", "prod"))));
        assertEquals("other", value("Team", usage("2026-12-05", Map.of("team", ""))));
        assertEquals("core", value("Unit", usage("2026-12-05", Map.of("team", "web"))));
        assertNull(value("Unit", usage("2026-12-05", Map.of())));
    }

    @Test
    void categoriesReferringToEachOtherHaveTheSameValuesWhicheverIsAskedForFirst() {
        create("A", "'DefaultValue':'a'",
                "[{'Value':'a','Rule':{'CostCategories':{'Key':'B','Values':['b']}}}]");
        create("B", "'EffectiveStart':'2026-12-01T00:00:00Z'",
                "[{'Value':'b','Rule':{'CostCategories':{'Key':'A','Values':['a']}}}]");
        create("C", "'EffectiveStart':'2026-12-01T00:00:00Z'",
                "[{'Value':'c','Rule':{'CostCategories':{'Key':'A','Values':['a']}}}]");
        UsageLine line = usage("2026-12-05", Map.of());
        for (List<String> order : List.of(List.of("A", "B", "C"), List.of("C", "B", "A"))) {
            CostCategoryLookup lookup = service.lookup();
            Map<String, String> values = new HashMap<>();
            order.forEach(name -> values.put(name, lookup.value(name, line)));
            assertEquals("a", values.get("A"));
            assertNull(values.get("B"));
            assertEquals("c", values.get("C"));
        }
    }

    @Test
    void aLineCrossingMonthsIsSplitAtThem() {
        create("Team", "'DefaultValue':'x'", SERVICE_RULE.formatted("s3"));
        UsageLine line = new UsageLine(Instant.parse("2026-11-21T00:00:00Z"), Instant.parse("2026-12-11T00:00:00Z"),
                "AmazonS3", "us-east-1", "t", "o", UsageLine.RECORD_TYPE_USAGE, ACCOUNT, "r", Map.of(), 20, "GB-Mo");
        List<UsageLine> months = service.lookup().byMonth(List.of(line));
        assertEquals(List.of(10.0, 10.0), months.stream().map(UsageLine::quantity).toList());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), months.get(1).periodStart());
        assertEquals(line.periodEnd(), months.get(1).periodEnd());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            [{'Rule':{'Tags':{'Key':'k','Values':['v']}}}] | A REGULAR rule must specify Value and Rule.
            [{'Type':'INHERITED_VALUE','Value':'v','InheritedValue':{'DimensionName':'LINKED_ACCOUNT_NAME'}}] | An INHERITED_VALUE rule must not specify Value or Rule.
            [{'Type':'INHERITED_VALUE','InheritedValue':{'DimensionName':'TAG'}}] | DimensionKey must be a tag key of at most 128 characters when DimensionName is TAG.
            [{'Type':'INHERITED_VALUE','InheritedValue':{'DimensionName':'LINKED_ACCOUNT_NAME','DimensionKey':'k'}}] | DimensionKey must not be specified when DimensionName is LINKED_ACCOUNT_NAME.
            [{'Value':'v','Rule':{}}] | Expression must have one root operator.
            [{'Value':'v','Rule':{'And':[{'Tags':{'Key':'k','Values':['v']}}],'Tags':{'Key':'k','Values':['v']}}}] | Expression has more than one roots. Only one root operator is allowed for each expression: And, Or, Not, Dimensions, Tags, CostCategories
            [{'Value':'v','Rule':{'Not':{'Dimensions':{'Key':'AZ','Values':['v']}}}}] | The dimension AZ is not supported in a cost category rule.
            [{'Value':'v','Rule':{'Dimensions':{'Key':'REGION','Values':['us'],'MatchOptions':['CONTAINS']}}}] | The match option CONTAINS is not supported for REGION in a cost category rule.
            [{'Value':'v','Rule':{'CostCategories':{'Key':'k','MatchOptions':['ABSENT']}}}] | The match option ABSENT is not supported for CostCategories in a cost category rule.
            [{'Value':'v','Rule':{'Tags':{'Key':'k'}}}] | Tags must specify Values.
            """)
    void aRuleTheApiDoesNotDescribeIsRefused(String rules, String message) {
        assertRefused("ValidationException", message, () -> create("Bad", "'DefaultValue':'d'", rules));
        assertTrue(service.list(json("{}")).path("CostCategoryReferences").isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {'Source':'a','Targets':['b','c'],'Method':'FIXED'} | The FIXED method requires one ALLOCATION_PERCENTAGES parameter with one value for each target.
            {'Source':'a','Targets':['b','c'],'Method':'FIXED','Parameters':[{'Type':'ALLOCATION_PERCENTAGES','Values':['50','40']}]} | The ALLOCATION_PERCENTAGES values must add up to 100.
            {'Source':'a','Targets':['b','c'],'Method':'FIXED','Parameters':[{'Type':'ALLOCATION_PERCENTAGES','Values':['100','0']}]} | Each ALLOCATION_PERCENTAGES value must be a positive number.
            {'Source':'a','Targets':['b'],'Method':'EVEN','Parameters':[{'Type':'ALLOCATION_PERCENTAGES','Values':['100']}]} | ALLOCATION_PERCENTAGES can be specified only with the FIXED method.
            {'Source':'a','Targets':['b'],'Method':'EVEN'},{'Source':'b','Targets':['c'],'Method':'EVEN'} | A cost category value cannot be both the source and a target of split charge rules.
            {'Source':'a','Targets':['b'],'Method':'EVEN'},{'Source':'a','Targets':['c'],'Method':'EVEN'} | A cost category value can be the source of only one split charge rule.
            """)
    void aSplitChargeRuleTheApiDoesNotDescribeIsRefused(String splits, String message) {
        assertRefused("ValidationException", message,
                () -> create("Bad", "'SplitChargeRules':[" + splits + "]", SERVICE_RULE.formatted("a")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            2026-12-02T00:00:00Z | EffectiveStart must be the first day of a month.
            2027-01-01T00:00:00Z | EffectiveStart must not be before the previous twelve months or in the future.
            2025-11-01T00:00:00Z | EffectiveStart must not be before the previous twelve months or in the future.
            2026-13-01T00:00:00Z | EffectiveStart '2026-13-01T00:00:00Z' is not a valid date.
            """)
    void anEffectiveStartIsTheFirstDayOfOneOfThePreviousTwelveMonths(String start, String message) {
        assertRefused("ValidationException", message,
                () -> create("Bad", "'EffectiveStart':'" + start + "'", SERVICE_RULE.formatted("a")));
    }

    @Test
    void aNameIsTakenOnceAndAnAccountHasFiftyCategories() {
        for (int index = 0; index < 50; index++) {
            create("category " + index, "'DefaultValue':'d'", SERVICE_RULE.formatted("a"));
        }
        assertRefused("ValidationException", "A cost category named 'category 0' already exists.",
                () -> create("category 0", "'DefaultValue':'d'", SERVICE_RULE.formatted("a")));
        assertRefused("ServiceQuotaExceededException", "The account's limit of 50 cost categories has been reached.",
                () -> create("Category 0", "'DefaultValue':'d'", SERVICE_RULE.formatted("a")));

        JsonNode first = service.list(json("{'MaxResults':30}"));
        JsonNode second = service.list(json(
                "{'MaxResults':30,'NextToken':'" + first.path("NextToken").asString() + "'}"));
        assertEquals(30, first.path("CostCategoryReferences").size());
        assertEquals(20, second.path("CostCategoryReferences").size());
        assertFalse(second.has("NextToken"));
        assertRefused("ValidationException", "The NextToken is not valid.", () -> service.list(json(
                "{'EffectiveOn':'2026-12-20T00:00:00Z','NextToken':'" + first.path("NextToken").asString() + "'}")));
        assertRefused("ValidationException", "The NextToken is not valid.", () -> service.list(json(
                "{'SupportedResourceTypes':['billing:rispgroupsharing'],'NextToken':'"
                        + first.path("NextToken").asString() + "'}")));
    }

    @Test
    void arnsTakeTheRequestsPartition() {
        ObjectNode created = service("cn-north-1").create(request("Team", "'DefaultValue':'d'",
                SERVICE_RULE.formatted("a")));
        String arn = created.path("CostCategoryArn").asString();
        assertTrue(arn.startsWith("arn:aws-cn:ce::" + ACCOUNT + ":costcategory/"), arn);
    }

    @Test
    void aCategoryIsReadBackFromStorage(@TempDir Path directory) {
        String arn = persisted(directory).create(request("Team", "'ResourceTags':[{'Key':'k','Value':'v'}]",
                SERVICE_RULE.formatted("a"))).path("CostCategoryArn").asString();
        CostCategoryService reloaded = persisted(directory);
        assertEquals(Map.of("k", "v"), reloaded.tags(arn).orElseThrow());
        assertEquals("a", reloaded.lookup().value("Team", usage("2026-12-05", Map.of())));
    }

    private CostCategoryService persisted(Path directory) {
        PersistentStorage<String, CostCategory> storage = new PersistentStorage<>(
                directory.resolve("categories.json"), new TypeReference<Map<String, CostCategory>>() {});
        storage.load();
        return new CostCategoryService(new AccountAwareStorageBackend<>(storage, null, ACCOUNT), mapper,
                new RegionResolver("us-east-1", ACCOUNT), CLOCK);
    }

    private CostCategoryService service(String region) {
        return new CostCategoryService(AccountAwareStorageBackend.inMemory(ACCOUNT), mapper,
                new RegionResolver(region, ACCOUNT), CLOCK);
    }

    private String create(String name, String extra, String rules) {
        return service.create(request(name, extra, rules)).path("CostCategoryArn").asString();
    }

    private JsonNode request(String name, String extra, String rules) {
        return json("{'Name':'" + name + "','RuleVersion':'CostCategoryExpression.v1'," + extra + ",'Rules':" + rules
                + "}");
    }

    private JsonNode describe(String arn, String effectiveOn) {
        return service.describe(json("{'CostCategoryArn':'" + arn + "'"
                + (effectiveOn == null ? "" : ",'EffectiveOn':'" + effectiveOn + "'") + "}")).path("CostCategory");
    }

    private String value(String category, UsageLine line) {
        return service.lookup().value(category, line);
    }

    private static UsageLine usage(String day, Map<String, String> tags) {
        Instant start = Instant.parse(day + "T00:00:00Z");
        return new UsageLine(start, start.plusSeconds(86_400), "AmazonS3", "us-east-1", "TimedStorage-Standard",
                "StandardStorage", UsageLine.RECORD_TYPE_USAGE, ACCOUNT, "bucket", tags, 1, "GB-Mo");
    }

    private JsonNode json(String text) {
        return mapper.readTree(text.replace("'", "\""));
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals(code, refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }
}
