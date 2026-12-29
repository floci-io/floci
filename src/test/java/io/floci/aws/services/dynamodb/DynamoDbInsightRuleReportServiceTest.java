package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsJsonHandler;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService;
import io.floci.aws.services.dynamodb.model.ConditionalCheckFailedException;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.handle;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.json;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.ruleName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Sends the requests of a run on AWS (2026-12-27), adapted to a test table and an invented binary value, in the same
 * three minutes and compares the reports. The expected numbers are the ones AWS answered.
 */
class DynamoDbInsightRuleReportServiceTest {

    private static final String REGION = "us-east-1";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String ALL_METRICS = "'Metrics':['UniqueContributors','MaxContributorValue','SampleCount',"
            + "'Sum','Minimum','Maximum','Average']";
    private static final Map<String, Double> NO_TRAFFIC = Map.of("UniqueContributors", 0.0, "SampleCount", 0.0);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ManualClock clock = new ManualClock(START);
    private NativeDynamoDbJsonHandler dynamoDb;
    private CloudWatchMetricsJsonHandler cloudWatch;

    /** The minutes 3, 4 and 5 have requests. */
    @BeforeEach
    void sendTheRequests() {
        DynamoDbService service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), null, null, null, mapper, 0, 0, 0, clock);
        dynamoDb = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        cloudWatch = new CloudWatchMetricsJsonHandler(null, null, null, mapper, null, null,
                new InsightRuleReportService(List.of(new DynamoDbInsightRules(service))), null, null);
        createTable();

        clock.advance(Duration.ofMinutes(3));
        put("put", "");
        put("lsi", ",'Name':{'S':'n'}");
        put("mv", ",'Status':{'S':'OPEN'},'Rank':{'N':'1'}");
        put("n1", ",'Num':{'N':'1'}");
        put("n2", ",'Num':{'N':'1.0'}");
        put("n3", ",'Num':{'N':'12.50'}");
        put("bin", ",'Bin':{'B':'3q2+7w=='}");
        put("multi", ",'Tenant':{'S':'acme'},'Area':{'N':'7'},'Rank':{'N':'3'}");
        for (String sk : List.of("a", "b", "c")) {
            send("PutItem", "'Item':{'PK':{'S':'q'},'SK':{'S':'" + sk + "'}}");
        }
        for (String pk : List.of("get", "txg", "ps", "bg")) {
            put(pk, "");
        }
        put("big", ",'Blob':{'S':'" + "x".repeat(2_500) + "'}");
        put("a,b \\\"c\\\"", "");

        clock.advance(Duration.ofMinutes(1));
        get("get");
        get("miss");
        query("", "PK", "q");
        query("", "PK", "qempty");
        query("'IndexName':'byStatus',", "Status", "QGSI");
        send("UpdateItem", key("mv") + ",'UpdateExpression':'SET #s = :v','ExpressionAttributeNames':{'#s':'Status'},"
                + "'ExpressionAttributeValues':{':v':{'S':'DONE'}}");
        assertThrows(ConditionalCheckFailedException.class, () -> send("PutItem",
                "'Item':{'PK':{'S':'cond'},'SK':{'S':'a'}},'ConditionExpression':'attribute_exists(PK)'"));
        transactWrite();
        call("TransactGetItems", "'TransactItems':[{'Get':{'TableName':'Probe'," + key("txg") + "}}]");
        call("ExecuteStatement", "'Statement':'SELECT * FROM Probe WHERE PK = ? AND SK = ?',"
                + "'Parameters':[{'S':'ps'},{'S':'a'}]");
        call("BatchGetItem", "'RequestItems':{'Probe':{'Keys':[{'PK':{'S':'bg'},'SK':{'S':'a'}},"
                + "{'PK':{'S':'bgmiss'},'SK':{'S':'a'}}]}}");
        call("BatchWriteItem", "'RequestItems':{'Probe':[{'PutRequest':{'Item':{'PK':{'S':'bw'},'SK':{'S':'a'}}}}]}");
        send("DeleteItem", key("dm"));
        send("UpdateItem", key("big") + ",'UpdateExpression':'SET C = :v',"
                + "'ExpressionAttributeValues':{':v':{'N':'1'}}");
        for (int i = 0; i < 3; i++) {
            get("max");
        }

        clock.advance(Duration.ofMinutes(1));
        transactWrite();
        for (int i = 0; i < 10; i++) {
            get("max");
        }

        clock.advance(Duration.ofMinutes(1));
        send("Scan", "'Limit':100");
        send("Scan", "'IndexName':'byNumber'");
    }

    private void createTable() {
        String keysOnly = "'Projection':{'ProjectionType':'KEYS_ONLY'}}";
        send("CreateTable", "'BillingMode':'PAY_PER_REQUEST','KeySchema':[" + hash("PK") + "," + range("SK") + "],"
                + "'AttributeDefinitions':[" + Map.of("PK", "S", "SK", "S", "Name", "S", "Status", "S", "Rank", "N",
                        "Num", "N", "Bin", "B", "Tenant", "S", "Area", "N").entrySet().stream()
                .map(type -> "{'AttributeName':'" + type.getKey() + "','AttributeType':'" + type.getValue() + "'}")
                .collect(Collectors.joining(",")) + "],"
                + "'LocalSecondaryIndexes':[{'IndexName':'byName','KeySchema':[" + hash("PK") + "," + range("Name")
                + "]," + keysOnly + "],'GlobalSecondaryIndexes':["
                + "{'IndexName':'byStatus','KeySchema':[" + hash("Status") + "," + range("Rank") + "]," + keysOnly
                + ",{'IndexName':'byNumber','KeySchema':[" + hash("Num") + "]," + keysOnly
                + ",{'IndexName':'byBinary','KeySchema':[" + hash("Bin") + "]," + keysOnly
                + ",{'IndexName':'byMulti','KeySchema':[" + hash("Tenant") + "," + hash("Area") + "," + range("Rank")
                + "]," + keysOnly + "]");
        send("UpdateContributorInsights", "'ContributorInsightsAction':'ENABLE'");
        for (String index : List.of("byStatus", "byNumber", "byBinary", "byMulti")) {
            send("UpdateContributorInsights", "'IndexName':'" + index + "','ContributorInsightsAction':'ENABLE'");
        }
    }

    private static String hash(String name) {
        return "{'AttributeName':'" + name + "','KeyType':'HASH'}";
    }

    private static String range(String name) {
        return "{'AttributeName':'" + name + "','KeyType':'RANGE'}";
    }

    private static String key(String pk) {
        return "'Key':{'PK':{'S':'" + pk + "'},'SK':{'S':'a'}}";
    }

    private void put(String pk, String attributes) {
        send("PutItem", "'Item':{'PK':{'S':'" + pk + "'},'SK':{'S':'a'}" + attributes + "}");
    }

    private void get(String pk) {
        send("GetItem", key(pk));
    }

    private void query(String index, String attribute, String value) {
        send("Query", index + "'KeyConditionExpression':'#k = :k','ExpressionAttributeNames':{'#k':'" + attribute
                + "'},'ExpressionAttributeValues':{':k':{'S':'" + value + "'}}");
    }

    private void transactWrite() {
        call("TransactWriteItems", "'ClientRequestToken':'probe-1','TransactItems':[{'Put':{'TableName':'Probe',"
                + "'Item':{'PK':{'S':'tx'},'SK':{'S':'a'}}}}]");
    }

    private JsonNode send(String action, String members) {
        return call(action, "'TableName':'Probe'," + members);
    }

    private JsonNode call(String action, String members) {
        return handle(dynamoDb, action, "{" + members + "}");
    }

    /** The report over the minutes from {@code start} to {@code end}. */
    private JsonNode report(String index, String kind, int start, int end, int period, String more) {
        String rule = ruleName(call("DescribeContributorInsights", "'TableName':'Probe'"
                + (index == null ? "" : ",'IndexName':'" + index + "'")), kind);
        return mapper.valueToTree(cloudWatch.handle("GetInsightRuleReport", json("{'RuleName':'" + rule
                + "','StartTime':" + seconds(start) + ",'EndTime':" + seconds(end) + ",'Period':" + period
                + ",'MaxContributorCount':25" + more + "}"), REGION).getEntity());
    }

    private static long seconds(int minute) {
        return START.plus(Duration.ofMinutes(minute)).getEpochSecond();
    }

    private static Map<String, Double> values(JsonNode report) {
        return report.path("Contributors").valueStream().collect(Collectors.toMap(
                contributor -> contributor.path("Keys").valueStream().map(JsonNode::asString)
                        .collect(Collectors.joining("|")),
                contributor -> contributor.path("ApproximateAggregateValue").asDouble()));
    }

    /** The data points of a contributor, by minute. */
    private static Map<Integer, Double> datapoints(JsonNode report, String key) {
        JsonNode datapoints = report.path("Contributors").valueStream()
                .filter(contributor -> contributor.at("/Keys/0").asString().equals(key)).findFirst().orElseThrow()
                .path("Datapoints");
        Map<Integer, Double> values = new TreeMap<>();
        datapoints.forEach(point -> values.put(minute(point), point.path("ApproximateValue").asDouble()));
        return values;
    }

    private static int minute(JsonNode datapoint) {
        return (int) (datapoint.path("Timestamp").asLong() - START.getEpochSecond()) / 60;
    }

    private static Map<Integer, Map<String, Double>> metrics(JsonNode report) {
        Map<Integer, Map<String, Double>> metrics = new TreeMap<>();
        report.path("MetricDatapoints").forEach(point -> metrics.put(minute(point), point.properties().stream()
                .filter(metric -> !metric.getKey().equals("Timestamp"))
                .collect(Collectors.toMap(Map.Entry::getKey, metric -> metric.getValue().asDouble()))));
        return metrics;
    }

    private static Map<String, Double> metrics(double unique, double max, double samples, double sum, double minimum,
                                               double maximum) {
        return Map.of("UniqueContributors", unique, "MaxContributorValue", max, "SampleCount", samples, "Sum", sum,
                "Minimum", minimum, "Maximum", maximum, "Average", sum / samples);
    }

    @Test
    void theDefaultReportOfTheTableHasTheNumbersOfAws() {
        JsonNode report = report(null, "PKC", 3, 9, 60, "," + ALL_METRICS);

        assertEquals("[\"PartitionKey\"]", report.path("KeyLabels").toString());
        assertEquals("Sum", report.path("AggregationStatistic").asString());
        assertEquals(100.5, report.path("AggregateValue").asDouble());
        assertEquals(23, report.path("ApproximateUniqueCount").asInt());
        Map<String, Double> expected = new TreeMap<>(Map.of("q", 9.0, "big", 9.0, "lsi", 6.0, "tx", 6.0, "max", 5.0,
                "miss", 0.5, "qempty", 0.5, "bgmiss", 0.5));
        List.of("put", "ps", "n1", "n2", "n3", "txg", "get", "bin", "bg", "a,b \"c\"", "dm", "cond", "bw", "mv", "multi")
                .forEach(key -> expected.put(key, 3.0));
        assertEquals(expected, values(report));
        assertEquals(Map.of(3, 9.0, 4, 0.5), datapoints(report, "q"));
        assertEquals(Map.of(4, 6.0, 5, 2.0), datapoints(report, "tx"));
        assertEquals(Map.of(3, 3.0, 4, 2.0), datapoints(report, "txg"));
        assertEquals(Map.of(3, metrics(15, 9, 17, 60, 3, 9), 4, metrics(14, 9, 16, 33.5, 0.5, 9),
                5, metrics(2, 5, 11, 7, 0.5, 2), 6, NO_TRAFFIC, 7, NO_TRAFFIC, 8, NO_TRAFFIC), metrics(report));
    }

    @Test
    void longPeriodsHaveTheNumbersOfAws() {
        JsonNode report = report(null, "PKC", 1, 11, 300, "," + ALL_METRICS);
        assertEquals(Map.of(1, metrics(23, 9, 44, 100.5, 0.5, 9), 6, NO_TRAFFIC), metrics(report));
        assertEquals(Map.of(1, 5.0), datapoints(report, "max"));

        report = report(null, "PKC", 0, 10, 300, ",'Metrics':['MaxContributorValue','Maximum']");
        assertEquals(Map.of(0, Map.of("MaxContributorValue", 9.0, "Maximum", 9.0),
                5, Map.of("MaxContributorValue", 5.0, "Maximum", 2.0)), metrics(report));
        assertEquals(Map.of(0, 1.5, 5, 5.0), datapoints(report, "max"));

        report = report(null, "PKC", 1, 6, 300, ",'OrderBy':'Sum','Metrics':['MaxContributorValue','Maximum','Sum']");
        assertEquals(Map.of(1, Map.of("MaxContributorValue", 18.0, "Maximum", 9.0, "Sum", 100.5)), metrics(report));
        assertEquals(List.of("big", "q", "tx", "max"), report.path("Contributors").valueStream().limit(4)
                .map(contributor -> contributor.at("/Keys/0").asString()).toList());
        assertEquals(Map.of(1, 18.0), datapoints(report, "big"));
        assertEquals(Map.of(1, 9.5), datapoints(report, "q"));
        assertEquals(Map.of(1, 8.0), datapoints(report, "tx"));
        assertEquals(Map.of(1, 6.5), datapoints(report, "max"));
    }

    @Test
    void theIndexReportsHaveTheNumbersOfAws() {
        JsonNode status = report("byStatus", "PKC", 3, 6, 60, "");
        assertEquals(9.5, status.path("AggregateValue").asDouble());
        assertEquals(Map.of("OPEN", 3.0, "DONE", 3.0, "QGSI", 0.5), values(status));
        assertEquals(Map.of(3, 3.0, 4, 3.0), datapoints(status, "OPEN"));
        assertEquals(Map.of("1", 6.0, "12.5", 3.0), values(report("byNumber", "PKC", 3, 6, 60, "")));
        assertEquals(Map.of("[3q2+7w==]", 3.0), values(report("byBinary", "PKC", 3, 6, 60, "")));
        JsonNode multi = report("byMulti", "PKC", 3, 6, 60, "");
        assertEquals("[\"PartitionKey0\",\"PartitionKey1\"]", multi.path("KeyLabels").toString());
        assertEquals(Map.of("acme|7", 3.0), values(multi));
    }

    /** Not as on AWS, which also counts the pairs of partition and sort key. */
    @Test
    void theSortKeyRuleHasItsLabelsButNoContributors() {
        JsonNode table = report(null, "SKC", 3, 6, 60, "");
        assertEquals("[\"PartitionKey\",\"SortKey\"]", table.path("KeyLabels").toString());
        assertEquals(0, table.path("ApproximateUniqueCount").asInt(-1));
        assertEquals("[]", table.path("Contributors").toString());
        assertEquals("[\"PartitionKey0\",\"PartitionKey1\",\"SortKey\"]",
                report("byMulti", "SKC", 3, 6, 60, "").path("KeyLabels").toString());
    }
}
