package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudWatchDetectorsAndRulesHandlerTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String METRIC = """
            {"Namespace":"App","MetricName":"Latency","Stat":"Average"}""";
    private static final String DEFINITION = """
            {"Schema":{"Name":"CloudWatchLogRule","Version":1},"AggregateOn":"Count","LogFormat":"JSON",
             "Contribution":{"Keys":["$.ip"],"Filters":[]},"LogGroupNames":["/app"]}""";

    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final InsightRuleService rules = new InsightRuleService(new InMemoryStorageFactory(ACCOUNT), regions);
    private final CloudWatchDetectorsAndRulesHandler handler = new CloudWatchDetectorsAndRulesHandler(
            new AnomalyDetectorService(new InMemoryStorageFactory(ACCOUNT), regions), rules, regions, MAPPER);

    @Test
    void aDetectorIsDescribedInBothFormsOfItsMetric() {
        String id = put(METRIC);

        assertTrue(id.matches("[0-9A-F]{32}-Average-60-None"), id);
        assertEquals(MAPPER.readTree("""
                {"AnomalyDetectors":[{"AnomalyDetectorId":"%s","Namespace":"App","MetricName":"Latency",
                  "Dimensions":[],"Stat":"Average","SingleMetricAnomalyDetector":{"AccountId":"111122223333",
                  "Namespace":"App","MetricName":"Latency","Dimensions":[],"Stat":"Average"},
                  "Configuration":{"ExcludedTimeRanges":[]},"StateValue":"PENDING_TRAINING"}]}
                """.formatted(id)), describe("{}"));
    }

    @Test
    void puttingAMetricAgainReplacesItsConfigurationWhateverTheOrderOfItsDimensions() {
        String metric = """
                {"SingleMetricAnomalyDetector":{"Namespace":"App","MetricName":"Latency","Stat":"p90","Dimensions":[%s]},
                 "Configuration":%s}""";
        String a = "{\"Name\":\"A\",\"Value\":\"1\"}";
        String b = "{\"Name\":\"B\",\"Value\":\"2\"}";
        String first = put(metric.formatted(a + "," + b, """
                {"MetricTimezone":"Asia/Tokyo","AdaptationSpeed":"SLOW",
                 "ExcludedTimeRanges":[{"StartTime":1767412800,"EndTime":1767432600}]}"""));
        assertEquals(1767412800, describe("{}").at("/AnomalyDetectors/0/Configuration/ExcludedTimeRanges/0/StartTime")
                .asLong());

        assertEquals(first, put(metric.formatted(b + "," + a, "{\"AdaptationSpeed\":\"FAST\"}")));

        JsonNode detectors = describe("{}").path("AnomalyDetectors");
        assertEquals(1, detectors.size());
        assertEquals(MAPPER.readTree("{\"ExcludedTimeRanges\":[],\"AdaptationSpeed\":\"FAST\"}"),
                detectors.path(0).path("Configuration"));
    }

    @Test
    void theStatisticIsPartOfWhatADetectorWatches() {
        String average = put(METRIC);
        String sum = put(METRIC.replace("Average", "Sum"));

        assertNotEquals(average, sum);
        call("DeleteAnomalyDetector", METRIC);
        assertEquals(List.of(sum), ids(describe("{}")));
    }

    @Test
    void filtersNarrowTheDetectorsOfMetricsAndExpressionsAreListedOnRequest() {
        String plain = put(METRIC);
        String shard = put("""
                {"Namespace":"App","MetricName":"Latency","Stat":"Sum","Dimensions":[{"Name":"Shard","Value":"7"},
                 {"Name":"Fleet","Value":"blue"}]}""");
        String math = put(math("true"));

        assertEquals(sorted(plain, shard), ids(describe("{\"Namespace\":\"App\"}")));
        assertEquals(List.of(shard), ids(describe("{\"Dimensions\":[{\"Name\":\"Shard\",\"Value\":\"7\"}]}")));
        assertEquals(List.of(), ids(describe("{\"MetricName\":\"Other\"}")));
        assertEquals(List.of(math), ids(describe("{\"AnomalyDetectorTypes\":[\"METRIC_MATH\"]}")));
        assertEquals(sorted(plain, shard, math),
                ids(describe("{\"AnomalyDetectorTypes\":[\"METRIC_MATH\",\"SINGLE_METRIC\"]}")));
        assertEquals(List.of(math), ids(describe("{\"AnomalyDetectorIds\":[\"" + math + "\",\"unknown\"]}")));
        assertEquals("m1*2", describe("{\"AnomalyDetectorTypes\":[\"METRIC_MATH\"]}")
                .at("/AnomalyDetectors/0/MetricMathAnomalyDetector/MetricDataQueries/1/Expression").asString());

        // ReturnData is true for a query that leaves it out.
        String withoutReturnData = math("true").replace(",\"ReturnData\":true", "");
        assertEquals(math, put(withoutReturnData));
        call("DeleteAnomalyDetector", withoutReturnData);
        assertEquals(List.of(), ids(describe("{\"AnomalyDetectorTypes\":[\"METRIC_MATH\"]}")));
    }

    @Test
    void detectorsArePagedWithATokenOfTheSameFilter() {
        List<String> all = sorted(put(METRIC), put(METRIC.replace("Average", "Sum")));

        JsonNode first = describe("{\"MaxResults\":1}");
        String token = first.path("NextToken").asString();
        JsonNode second = describe("{\"MaxResults\":1,\"NextToken\":\"" + token + "\"}");

        assertEquals(all, List.of(ids(first).getFirst(), ids(second).getFirst()));
        assertFalse(second.has("NextToken"));
        refused("DescribeAnomalyDetectors", "{\"Namespace\":\"App\",\"NextToken\":\"" + token + "\"}",
                "InvalidNextToken", "Invalid NextToken");
    }

    @Test
    void aRequestNamesWhatToWatchInOneWay() {
        refused("PutAnomalyDetector", "{}", "MissingParameter", "Input missing required parameter.");
        refused("PutAnomalyDetector", "{\"Namespace\":\"App\",\"Stat\":\"Sum\"}", "MissingParameter",
                "Input missing required parameter.");
        refused("PutAnomalyDetector", """
                        {"Namespace":"App","MetricName":"Latency","Stat":"Average","SingleMetricAnomalyDetector":%s}
                        """.formatted(METRIC), "InvalidParameterCombination",
                "Either single metric attributes, SingleMetricAnomalyDetector or MetricMathAnomalyDetector can be "
                        + "set, found single metric attributes, SingleMetricAnomalyDetector.");
        refused("DeleteAnomalyDetector", "{}", "MissingParameter", "Either an AnomalyDetectorId or a metric "
                + "definition must be provided to identify the anomaly detector to delete.");
        refused("DescribeAnomalyDetectors", "{\"AnomalyDetectorIds\":[\"x\"],\"Namespace\":\"App\"}",
                "InvalidParameterCombination", "AnomalyDetectorIds cannot be combined with metric filters (Namespace, "
                        + "MetricName, Dimensions, AnomalyDetectorTypes, or AnomalyDetectorSearchTerms). Provide "
                        + "either AnomalyDetectorIds for a direct lookup, or metric filters to list, but not both.");
        assertEquals(List.of(), ids(describe("{}")));
    }

    @Test
    void detectorRequestsAreHeldToTheModel() {
        String prefix = "1 validation error detected: Value ";
        refused("DescribeAnomalyDetectors", "{\"Namespace\":\":App\"}", "ValidationError", prefix
                + "':App' at 'namespace' failed to satisfy constraint: Member must satisfy regular expression "
                + "pattern: [^:].*");
        refused("DescribeAnomalyDetectors", "{\"MaxResults\":0}", "ValidationError", prefix
                + "'0' at 'maxResults' failed to satisfy constraint: Member must have value greater than or equal "
                + "to 1");
        refused("PutAnomalyDetector", "{\"SingleMetricAnomalyDetector\":" + METRIC
                + ",\"Configuration\":{\"AdaptationSpeed\":\"RAPID\"}}", "ValidationError", prefix
                + "'RAPID' at 'configuration.adaptationSpeed' failed to satisfy constraint: Member must satisfy enum "
                + "value set: [SLOW, NORMAL, FAST]");
        refused("DescribeAnomalyDetectors", "{\"MaxResults\":101}", "InvalidParameterValue",
                "MaxResults must be less than or equal to 100.");
    }

    @Test
    void anUnknownDetectorIsNotFound() {
        AwsException refusal = refused("DeleteAnomalyDetector", "{\"AnomalyDetectorId\":\"unknown\"}",
                "ResourceNotFoundException", "Anomaly detector not found");
        assertEquals(404, refusal.getHttpStatus());
        refused("DeleteAnomalyDetector", METRIC, "ResourceNotFoundException", "Anomaly detector not found");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"StartTime\":1767432600,\"EndTime\":1767412800}",
        "{\"StartTime\":1767432600,\"EndTime\":1767432600}",
        "{\"StartTime\":\"soon\",\"EndTime\":1767432600}"})
    void anExcludedRangeEndsAfterItStarts(String range) {
        AwsException refusal = assertThrows(AwsException.class, () -> put("""
                {"SingleMetricAnomalyDetector":%s,"Configuration":{"ExcludedTimeRanges":[%s]}}"""
                .formatted(METRIC, range)));
        assertEquals("InvalidParameterValue", refusal.getErrorCode());
        assertEquals(List.of(), ids(describe("{}")));
    }

    @Test
    void anExpressionReturnsOneSeries() {
        refused("PutAnomalyDetector", math("false"), "ValidationError",
                "Exactly one element of the metrics list should return data.");
        refused("PutAnomalyDetector", "{\"MetricMathAnomalyDetector\":{\"MetricDataQueries\":[{\"Id\":\"e1\"}]}}",
                "InvalidParameterCombination",
                "Either MetricStat or Expression must be set on the metric data query e1.");
    }

    @Test
    void aRuleIsListedAsWrittenAndReplacedWithoutItsTags() {
        putRule("top-ips", ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"web\"}],\"ApplyOnTransformedLogs\":true");
        putRule("top-ips", ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"other\"}],\"RuleState\":\"DISABLED\"");

        ObjectNode rule = MAPPER.createObjectNode().put("Name", "top-ips").put("State", "DISABLED")
                .put("Schema", "CloudWatchLogRule/1").put("Definition", DEFINITION).put("ManagedRule", false)
                .put("ApplyOnTransformedLogs", false);
        assertEquals(MAPPER.createObjectNode().set("InsightRules", MAPPER.createArrayNode().add(rule)),
                call("DescribeInsightRules", "{}"));
        assertEquals("web", rules.listTagsForResource(
                "arn:aws:cloudwatch:us-east-1:111122223333:insight-rule/top-ips", REGION).get("team"));
    }

    @Test
    void aBatchChangesTheRulesItCanAndNamesTheOthers() {
        putRule("top-ips", "");
        JsonNode disabled = call("DisableInsightRules", "{\"RuleNames\":[\"top-ips\",\"missing\",\"\",\"a b\"]}");

        assertEquals(MAPPER.readTree("""
                {"Failures":[
                 {"FailureResource":"missing","ExceptionType":"ResourceNotFoundException","FailureCode":"RULE_NAME",
                  "FailureDescription":"Rule missing does not exist."},
                 {"FailureResource":"","ExceptionType":"InvalidParameterException","FailureCode":"INVALID_RULE_NAME",
                  "FailureDescription":"RuleName cannot be an empty string."},
                 {"FailureResource":"a b","ExceptionType":"InvalidParameterException",
                  "FailureCode":"INVALID_RULE_NAME","FailureDescription":"RuleName \\"a b\\" does not match the pattern: [A-Za-z0-9][A-Za-z0-9\\\\-\\\\_\\\\.]{0,126}[A-Za-z0-9]"}]}
                """), disabled);
        assertEquals("DISABLED", ruleState());
        call("EnableInsightRules", "{\"RuleNames\":[\"top-ips\"]}");
        assertEquals("ENABLED", ruleState());

        JsonNode deleted = call("DeleteInsightRules", "{\"RuleNames\":[\"top-ips\",\"missing\",\"a b\"]}");
        assertEquals(1, deleted.path("Failures").size());
        assertEquals("a b", deleted.at("/Failures/0/FailureResource").asString());
        assertTrue(call("DescribeInsightRules", "{}").path("InsightRules").isEmpty());
    }

    @Test
    void ruleRequestsAreRefusedInTheWordsOfContributorInsights() {
        refused("EnableInsightRules", "{}", "MissingParameter",
                "MISSING_RULE_STATES: The RuleStates parameter must be present.");
        refused("DeleteInsightRules", "{\"RuleNames\":[]}", "InvalidParameterValue",
                "EMPTY_RULE_NAMES: RuleNames cannot be an empty array.");
        refused("DescribeInsightRules", "{\"MaxResults\":0}", "InvalidParameterValue",
                "INVALID_MAX_RESULTS: MaxResults must be greater than 0.");
        refused("DescribeInsightRules", "{\"MaxResults\":501}", "InvalidParameterValue",
                "INVALID_MAX_RESULTS: MaxResults must be less than or equal to 500.");
        refused("DescribeInsightRules", "{\"NextToken\":\"not-a-valid-next-token\"}", "InvalidNextToken",
                "INVALID_TOKEN: Unsupported token version.");
        refused("PutInsightRule", ruleRequest("top-ips", ",\"RuleState\":\"PAUSED\"", DEFINITION),
                "InvalidParameterValue", "INVALID_STATE: RuleState must be one of (ENABLED|DISABLED).");
        refused("PutInsightRule", ruleRequest("a".repeat(129), "", DEFINITION), "InvalidParameterValue",
                "INVALID_RULE_NAME: RuleName \"" + "a".repeat(129)
                        + "\" does not match the pattern: [A-Za-z0-9][A-Za-z0-9\\-\\_\\.]{0,126}[A-Za-z0-9]");
        refused("PutInsightRule", "{\"RuleName\":12}", "ValidationError", "RuleName: Member must be a string");
        refused("PutInsightRule", "{\"RuleName\":\"top-ips\",\"RuleState\":true}", "ValidationError",
                "RuleState: Member must be a string");
        assertTrue(call("DescribeInsightRules", "{}").path("InsightRules").isEmpty());
    }

    @Test
    void aSumNeedsTheFieldItAddsUp() {
        String sum = DEFINITION.replace("\"Count\"", "\"Sum\"");
        refused("PutInsightRule", ruleRequest("top-ips", "", sum), "InvalidParameterValue",
                "INVALID_RULE_BODY: MissingKey encountered at ValueOf in the RuleBody.");
        String withField = sum.replace("\"Filters\"", "\"ValueOf\":\"$.bytes\",\"Filters\"");
        refused("PutInsightRule", ruleRequest("top-ips", "", withField.replace("$.bytes", "")),
                "InvalidParameterValue", "INVALID_RULE_BODY: InvalidValue encountered at ValueOf in the RuleBody.");

        call("PutInsightRule", ruleRequest("top-ips", "", withField));
        assertEquals("ENABLED", ruleState());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"NotAValid":"Schema"}                                   | The RuleBody could not be parsed.
            [1]                                                      | The RuleBody could not be parsed.
            {"Schema":                                               | The RuleBody could not be parsed.
            {"Schema":{"Name":"CloudWatchLogRule","Version":1}}      | MissingKey encountered at Contribution in the RuleBody.
            {"Schema":{"Name":"CloudWatchLogRule","Version":1},"Contribution":{"Keys":["$.ip"]}} | MissingKey encountered at Filters in the RuleBody.
            """)
    void aDefinitionIsRefusedAsAwsDoes(String definition, String message) {
        refused("PutInsightRule", ruleRequest("top-ips", "", definition), "InvalidParameterValue",
                "INVALID_RULE_BODY: " + message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "Count"          | "Average"                                          | AggregateOn
            "JSON"           | "XML"                                              | LogFormat
            ["$.ip"]         | ["$.a","$.b","$.c","$.d","$.e"]                    | Keys
            "Filters":[]     | "Filters":[{"Match":"$.a","EqualTo":"200"}]        | Filters
            "Filters":[]     | "Filters":[{"Match":"$.a","Like":["b"]}]           | Filters
            ["/app"]         | []                                                 | LogGroupNames
            """)
    void aValueTheRuleSyntaxDoesNotAllowIsNamed(String text, String replacement, String key) {
        refused("PutInsightRule", ruleRequest("top-ips", "", DEFINITION.replace(text, replacement)),
                "InvalidParameterValue", "INVALID_RULE_BODY: InvalidValue encountered at " + key + " in the RuleBody.");
    }

    @Test
    void anAccountHasAHundredRulesInARegion() {
        IntStream.range(0, 100).forEach(i -> putRule("rule-" + i, ""));

        refused("PutInsightRule", ruleRequest("one-more", "", DEFINITION), "LimitExceededException",
                "TOTAL_RULES_EXCEEDED: Put would exceed the total rule limit of 100.");
        putRule("rule-7", ",\"RuleState\":\"DISABLED\"");
        assertEquals(100, call("DescribeInsightRules", "{}").path("InsightRules").size());
    }

    @Test
    void aQueryRequestIsReadAsTheSameJson() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Action", "PutAnomalyDetector");
        params.putSingle("SingleMetricAnomalyDetector.Dimensions.member.2.Name", "B");
        params.putSingle("SingleMetricAnomalyDetector.Dimensions.member.10.Name", "C");
        params.putSingle("SingleMetricAnomalyDetector.Dimensions.member.1.Name", "A");
        params.putSingle("MetricCharacteristics.PeriodicSpikes", "true");
        params.putSingle("MaxResults", "5");
        params.putSingle("NextToken", "5");
        params.putSingle("RuleNames", "");

        assertEquals(MAPPER.readTree("""
                {"Action":"PutAnomalyDetector","MaxResults":5,"NextToken":"5","RuleNames":"",
                 "MetricCharacteristics":{"PeriodicSpikes":true},
                 "SingleMetricAnomalyDetector":{"Dimensions":[{"Name":"A"},{"Name":"B"},{"Name":"C"}]}}
                """), CloudWatchQueryJson.read(params, MAPPER));
    }

    @Test
    void anAnswerIsWrittenInXmlWithItsTimesAsText() {
        ObjectNode answer = (ObjectNode) MAPPER.readTree("""
                {"AnomalyDetectors":[{"Stat":"Sum","Configuration":{"ExcludedTimeRanges":[{"StartTime":1767412800}]}}]}
                """);

        assertEquals("<AnomalyDetectors><member><Stat>Sum</Stat><Configuration><ExcludedTimeRanges><member>"
                        + "<StartTime>2026-01-03T04:00:00Z</StartTime></member></ExcludedTimeRanges></Configuration>"
                        + "</member></AnomalyDetectors>", CloudWatchQueryJson.toXml(answer));
    }

    private static String math(String returnData) {
        return """
                {"MetricMathAnomalyDetector":{"MetricDataQueries":[
                 {"Id":"m1","ReturnData":false,"MetricStat":{"Period":60,"Stat":"Sum",
                  "Metric":{"Namespace":"App","MetricName":"Latency"}}},
                 {"Id":"e1","Expression":"m1*2","ReturnData":%s}]}}""".formatted(returnData);
    }

    private static String ruleRequest(String name, String more, String definition) {
        return "{\"RuleName\":\"" + name + "\",\"RuleDefinition\":" + MAPPER.writeValueAsString(definition) + more + "}";
    }

    private void putRule(String name, String more) {
        assertEquals(MAPPER.createObjectNode(), call("PutInsightRule", ruleRequest(name, more, DEFINITION)));
    }

    private String ruleState() {
        return call("DescribeInsightRules", "{}").at("/InsightRules/0/State").asString();
    }

    private String put(String request) {
        return call("PutAnomalyDetector", request).path("AnomalyDetectorId").asString();
    }

    private JsonNode describe(String request) {
        return call("DescribeAnomalyDetectors", request);
    }

    private JsonNode call(String action, String request) {
        return handler.handle(action, MAPPER.readTree(request), REGION).orElseThrow();
    }

    private AwsException refused(String action, String request, String code, String message) {
        AwsException refusal = assertThrows(AwsException.class, () -> call(action, request));
        assertEquals(code, refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
        return refusal;
    }

    private static List<String> ids(JsonNode answer) {
        return answer.path("AnomalyDetectors").valueStream()
                .map(detector -> detector.path("AnomalyDetectorId").asString()).toList();
    }

    private static List<String> sorted(String... ids) {
        return List.of(ids).stream().sorted().toList();
    }
}
