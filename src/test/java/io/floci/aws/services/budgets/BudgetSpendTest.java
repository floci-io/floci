package io.floci.aws.services.budgets;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.budgets.model.BudgetActionRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BudgetSpendTest {
    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws:iam::123456789012:role/builder";
    private static final String USER = "90677c608a-7afcdc23-2bf4-5fb0-a1e2-5a2d1a1c9a11";
    private static final String BY_ROLE = "'SpendAttributions':['IAM_PRINCIPAL'],"
            + "'BudgetLimitDimensions':[{'Type':'DIMENSION','Key':'IAM_PRINCIPAL'}]";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final BudgetSpend spend = new BudgetSpend(mapper);
    private BudgetsService service;

    @BeforeEach
    void setUp() {
        service = new BudgetsService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.<BudgetActionRecord>inMemory(ACCOUNT), mapper,
                new RegionResolver("us-east-1", ACCOUNT));
    }

    @Test
    void aBudgetWithOneLimitHasItsTotalAsTheOnlyRow() {
        create("total", "'CalculatedSpend':{'ActualSpend':{'Amount':'100.0','Unit':'USD'}}");

        ObjectNode answer = describe("total", "");

        assertEquals(1, answer.path("SpendByGroup").size());
        JsonNode row = answer.path("SpendByGroup").get(0);
        assertTrue(row.path("Keys").isArray() && row.path("Keys").isEmpty());
        assertEquals("100.0", row.path("Spend").path("Amount").asString());
        assertEquals("LIMIT_REACHED", row.path("LimitStatus").asString());
        assertFalse(row.has("LastUsageTime"));
        assertTrue(answer.path("GroupDefinitions").isEmpty());
        assertFalse(answer.has("BudgetLimitDimensions"));
        assertFalse(answer.has("NextToken"));
    }

    @Test
    void aBudgetWithoutSpendIsWithinItsLimit() {
        create("unused", "");

        JsonNode row = describe("unused", "").path("SpendByGroup").get(0);

        assertEquals("0", row.path("Spend").path("Amount").asString());
        assertEquals("WITHIN_LIMIT", row.path("LimitStatus").asString());
    }

    @Test
    void groupingByPrincipalHasNoRows() {
        create("each", BY_ROLE);
        create("shared", "'SpendAttributions':['IAM_PRINCIPAL']");

        ObjectNode each = describe("each", "");
        assertEquals("IAM_PRINCIPAL", each.path("BudgetLimitDimensions").get(0).path("Key").asString());
        assertEquals(each.path("BudgetLimitDimensions"), each.path("GroupDefinitions"));
        assertTrue(each.path("SpendByGroup").isEmpty());

        ObjectNode shared = describe("shared", ",'GroupBy':[{'Type':'DIMENSION','Key':'IAM_PRINCIPAL'}],"
                + "'FilterExpression':{'Dimensions':{'Key':'IAM_PRINCIPAL','Values':['" + ROLE
                + "'],'MatchOptions':['EQUALS']}}");
        assertEquals("IAM_PRINCIPAL", shared.path("GroupDefinitions").get(0).path("Key").asString());
        assertTrue(shared.path("SpendByGroup").isEmpty());
        assertEquals(1, describe("shared", "").path("SpendByGroup").size());
    }

    @Test
    void aFilterByPrincipalLeavesTheirSpendOnly() {
        create("shared", "'SpendAttributions':['IAM_PRINCIPAL'],"
                + "'CalculatedSpend':{'ActualSpend':{'Amount':'70','Unit':'USD'}}");
        String filter = ",'FilterExpression':{'Dimensions':{'Key':'IAM_PRINCIPAL','Values':['" + ROLE + "']}}";

        assertEquals("70", describe("shared", "").path("SpendByGroup").get(0).path("Spend").path("Amount").asString());
        assertEquals("0", describe("shared", filter).path("SpendByGroup").get(0)
                .path("Spend").path("Amount").asString());
    }

    @Test
    void aPlannedBudgetStartsWithNoSpendInItsOwnUnit() {
        service.createBudget(json("{'AccountId':'" + ACCOUNT + "','Budget':{'BudgetName':'planned','BudgetType':'COST',"
                + "'TimeUnit':'MONTHLY','Metrics':['PublicOnDemandCost'],"
                + "'PlannedBudgetLimits':{'1777593600':{'Amount':'5','Unit':'EUR'}}}}"));

        assertEquals("EUR", describe("planned", "").path("SpendByGroup").get(0).path("Spend").path("Unit").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ",'GroupBy':[{'Type':'DIMENSION','Key':'IDENTITY_CENTER_USER'}]",
            ",'GroupBy':[{'Type':'TAG','Key':'IAM_PRINCIPAL'}]",
            ",'GroupBy':[{'Type':'DIMENSION','Key':'IAM_PRINCIPAL'},{'Type':'DIMENSION','Key':'IAM_PRINCIPAL'}]",
            ",'FilterExpression':{'Tags':{'Key':'team','Values':['a']}}",
            ",'FilterExpression':{'Dimensions':{'Key':'REGION','Values':['us-east-1']}}",
            ",'FilterExpression':{'Dimensions':{'Key':'IAM_PRINCIPAL','Values':[]}}",
            ",'FilterExpression':{'Dimensions':{'Key':'IAM_PRINCIPAL','Values':[123]}}",
            ",'FilterExpression':{'Dimensions':{'Key':'IAM_PRINCIPAL','Values':['a'],'MatchOptions':['CONTAINS']}}",
            ",'MaxResults':1001"})
    void aRequestOutsideWhatAwsDocumentsIsRefused(String members) {
        create("each", BY_ROLE);

        assertError("InvalidParameterException", () -> describe("each", members));
    }

    @Test
    void onlyTheOnDemandCostMetricsReportSpend() {
        service.createBudget(json("{'AccountId':'" + ACCOUNT + "','Budget':{'BudgetName':'plain','BudgetType':'COST',"
                + "'TimeUnit':'MONTHLY','BudgetLimit':{'Amount':'5','Unit':'USD'}}}"));

        assertError("InvalidParameterException", () -> describe("plain", ""));
        assertError("NotFoundException", () -> describe("missing", ""));
        assertFalse(service.describeBudget(named("plain", "")).has("SpendSummary"));
    }

    @Test
    void aTokenOfNoPageIsRefused() {
        create("each", BY_ROLE);

        assertError("InvalidNextTokenException", () -> describe("each", ",'NextToken':'abc'"));
    }

    @Test
    void aPrincipalHasAnItemInEachBudgetOfItsKind() {
        create("b-shared", "'SpendAttributions':['IAM_PRINCIPAL']");
        create("a-each", BY_ROLE);
        create("c-users", "'SpendAttributions':['IDENTITY_CENTER_USER']");
        create("d-account", "");

        PaginatedResult<JsonNode> first = forPrincipal("IAM_PRINCIPAL", ROLE, ",'MaxResults':1");
        JsonNode each = first.items().getFirst();
        assertEquals("a-each", each.path("BudgetName").asString());
        assertEquals(ROLE, each.path("Keys").get(0).asString());
        assertEquals("0", each.path("Spend").path("Amount").asString());
        assertEquals("WITHIN_LIMIT", each.path("LimitStatus").asString());

        PaginatedResult<JsonNode> second = forPrincipal("IAM_PRINCIPAL", ROLE,
                ",'MaxResults':1,'NextToken':'" + first.nextToken() + "'");
        assertEquals("b-shared", second.items().getFirst().path("BudgetName").asString());
        assertTrue(second.items().getFirst().path("Keys").isEmpty());
        assertEquals(null, second.nextToken());
        assertEquals("c-users", forPrincipal("IDENTITY_CENTER_USER", USER, "").items().getFirst()
                .path("BudgetName").asString());
    }

    @ParameterizedTest
    @CsvSource({
            "IAM_PRINCIPAL, builder",
            "IAM_PRINCIPAL, arn:aws:iam::123456789012:group/admins",
            "IDENTITY_CENTER_USER, arn:aws:iam::123456789012:role/builder",
            "GROUP, builder"})
    void aPrincipalMustMatchItsType(String type, String id) {
        assertError("InvalidParameterException", () -> forPrincipal(type, id, ""));
    }

    @Test
    void theLimitDimensionMustBeTheSpendAttribution() {
        for (String members : new String[] {
                "'BudgetLimitDimensions':[{'Type':'DIMENSION','Key':'IAM_PRINCIPAL'}]",
                "'SpendAttributions':['IDENTITY_CENTER_USER'],"
                        + "'BudgetLimitDimensions':[{'Type':'DIMENSION','Key':'IAM_PRINCIPAL'}]",
                "'SpendAttributions':[]",
                "'SpendAttributions':['IAM_PRINCIPAL','IDENTITY_CENTER_USER']",
                "'SpendAttributions':['ACCOUNT']"}) {
            assertError("InvalidParameterException", () -> create("refused", members));
            assertError("NotFoundException", () -> service.describeBudget(named("refused", "")));
        }
    }

    @Test
    void describeBudgetSummarizesTheSpend() {
        create("total", "'SpendSummary':{'LimitsReached':9}");
        create("each", BY_ROLE);

        JsonNode total = service.describeBudget(named("total", "")).path("SpendSummary");
        assertEquals("0", total.path("TotalSpend").path("Amount").asString());
        assertTrue(total.has("LastUpdatedTime"));
        assertFalse(total.has("LimitsReached"));
        assertFalse(total.has("PrincipalsWithSpend"));
        JsonNode each = service.describeBudgets(json("{'AccountId':'" + ACCOUNT + "'}")).items().getFirst()
                .path("SpendSummary");
        assertEquals(0, each.path("LimitsReached").asInt());
        assertEquals(0, each.path("PrincipalsWithSpend").asInt());
    }

    @ParameterizedTest
    @CsvSource({
            "DAILY, , , 2026-05-20T00:00:00Z, 2026-05-21T00:00:00Z",
            "MONTHLY, , , 2026-05-01T00:00:00Z, 2026-06-01T00:00:00Z",
            "QUARTERLY, , , 2026-04-01T00:00:00Z, 2026-07-01T00:00:00Z",
            "ANNUALLY, , , 2026-01-01T00:00:00Z, 2027-01-01T00:00:00Z",
            "MONTHLY, 2026-05-10T00:00:00Z, 2026-05-25T00:00:00Z, 2026-05-10T00:00:00Z, 2026-05-25T00:00:00Z",
            "MONTHLY, 2026-08-10T00:00:00Z, , 2026-08-10T00:00:00Z, 2026-09-01T00:00:00Z",
            "MONTHLY, 2026-01-01T00:00:00Z, 2026-03-01T00:00:00Z, 2026-02-01T00:00:00Z, 2026-03-01T00:00:00Z",
            "CUSTOM, 2026-05-03T00:00:00Z, 2026-06-17T00:00:00Z, 2026-05-03T00:00:00Z, 2026-06-17T00:00:00Z",
            "CUSTOM, 2026-05-03T00:00:00Z, , 2026-05-03T00:00:00Z, 2087-06-15T00:00:00Z"})
    void theCurrentPeriodIsCutToTheBudget(String unit, Instant start, Instant end, Instant from, Instant to) {
        ObjectNode budget = mapper.createObjectNode().put("TimeUnit", unit);
        ObjectNode period = budget.putObject("TimePeriod");
        if (start != null) {
            period.put("Start", start.getEpochSecond());
        }
        if (end != null) {
            period.put("End", end.getEpochSecond());
        }

        JsonNode current = spend.currentPeriod(budget, Instant.parse("2026-05-20T13:45:00Z"));

        assertEquals(from.getEpochSecond(), current.path("Start").asLong());
        assertEquals(to.getEpochSecond(), current.path("End").asLong());
    }

    @ParameterizedTest
    @CsvSource({"MONTHLY", "CUSTOM"})
    void aFractionOfASecondInTheBudgetsDatesIsKept(String unit) {
        ObjectNode budget = mapper.createObjectNode().put("TimeUnit", unit);
        double start = Instant.parse("2026-05-10T00:00:00Z").getEpochSecond() + 0.5;
        double end = Instant.parse("2026-06-01T00:00:00Z").getEpochSecond() - 0.25;
        budget.putObject("TimePeriod").put("Start", start).put("End", end);

        JsonNode current = spend.currentPeriod(budget, Instant.parse("2026-05-20T13:45:00Z"));

        assertEquals(start, current.path("Start").asDouble());
        assertEquals(end, current.path("End").asDouble());
    }

    @Test
    void aBudgetThatEndsWithinTheFirstSecondOfAMonthEndsInThatMonth() {
        ObjectNode budget = mapper.createObjectNode().put("TimeUnit", "MONTHLY");
        long june = Instant.parse("2026-06-01T00:00:00Z").getEpochSecond();
        budget.putObject("TimePeriod").put("End", june + 0.5);

        JsonNode current = spend.currentPeriod(budget, Instant.parse("2026-07-20T00:00:00Z"));

        assertEquals(june, current.path("Start").asLong());
        assertEquals(june + 0.5, current.path("End").asDouble());
    }

    @ParameterizedTest
    @CsvSource({"2026-04-30T00:00:00Z, 10", "2026-05-20T00:00:00Z, 10", "2026-06-01T00:00:00Z, 20",
            "2027-01-01T00:00:00Z, 20"})
    void aPlannedBudgetHasTheLimitOfTheCurrentPeriod(Instant now, String amount) {
        ObjectNode budget = json("{'BudgetType':'COST','TimeUnit':'MONTHLY','Metrics':['PublicOnDemandCost']}");
        ObjectNode planned = budget.putObject("PlannedBudgetLimits");
        planned.putObject(String.valueOf(Instant.parse("2026-06-01T00:00:00Z").getEpochSecond()))
                .put("Amount", "20").put("Unit", "USD");
        planned.putObject(String.valueOf(Instant.parse("2026-05-01T00:00:00Z").getEpochSecond()))
                .put("Amount", "10").put("Unit", "USD");
        planned.putObject("later").put("Amount", "30").put("Unit", "USD");

        assertEquals(amount, spend.describe(budget, mapper.createObjectNode(), now)
                .path("BudgetLimit").path("Amount").asString());
    }

    @Test
    void anEndedBudgetKeepsTheLimitOfItsLastPeriod() {
        ObjectNode budget = json("{'BudgetType':'COST','TimeUnit':'MONTHLY','Metrics':['PublicOnDemandCost']}");
        long june = Instant.parse("2026-06-01T00:00:00Z").getEpochSecond();
        budget.putObject("TimePeriod").put("End", june);
        ObjectNode planned = budget.putObject("PlannedBudgetLimits");
        planned.putObject(String.valueOf(Instant.parse("2026-05-01T00:00:00Z").getEpochSecond()))
                .put("Amount", "10").put("Unit", "USD");
        planned.putObject(String.valueOf(june)).put("Amount", "20").put("Unit", "USD");

        assertEquals("10", spend.describe(budget, mapper.createObjectNode(), Instant.parse("2026-06-20T00:00:00Z"))
                .path("BudgetLimit").path("Amount").asString());
    }

    private void create(String name, String members) {
        service.createBudget(json("{'AccountId':'" + ACCOUNT + "','Budget':{'BudgetName':'" + name
                + "','BudgetType':'COST','TimeUnit':'MONTHLY','Metrics':['PublicOnDemandCost'],"
                + "'BudgetLimit':{'Amount':'100','Unit':'USD'}" + (members.isEmpty() ? "" : "," + members) + "}}"));
    }

    private ObjectNode describe(String name, String members) {
        return service.describeBudgetSpend(named(name, members));
    }

    private PaginatedResult<JsonNode> forPrincipal(String type, String id, String members) {
        return service.describeBudgetSpendForPrincipal(json("{'AccountId':'" + ACCOUNT + "','Principal':{'Type':'"
                + type + "','Id':'" + id + "'}" + members + "}"));
    }

    private ObjectNode named(String name, String members) {
        return json("{'AccountId':'" + ACCOUNT + "','BudgetName':'" + name + "'" + members + "}");
    }

    private ObjectNode json(String text) {
        return (ObjectNode) mapper.readTree(text.replace((char) 39, '"'));
    }

    private static void assertError(String code, Runnable operation) {
        assertEquals(code, assertThrows(AwsException.class, operation::run).getErrorCode());
    }
}
