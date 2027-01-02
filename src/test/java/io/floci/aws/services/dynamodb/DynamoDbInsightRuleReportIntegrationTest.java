package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CborTestUtils;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.cbor.CBORMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.createIndexedTable;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.enableInsights;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.ruleName;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.send;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reads the counts of DynamoDB's Contributor Insights rules with CloudWatch's GetInsightRuleReport. */
@QuarkusTest
class DynamoDbInsightRuleReportIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = new CBORMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static void createCountedTable(String table) {
        createIndexedTable(table);
        enableInsights(table);
    }

    private static void insights(String table, String members) {
        send("UpdateContributorInsights", "{'TableName':'" + table + "'," + members + "}");
    }

    private static void put(String table, String pk, String g) {
        send("PutItem", "{'TableName':'%s','Item':{'pk':{'S':'%s'},'sk':{'N':'1'},'g':{'S':'%s'}}}"
                .formatted(table, pk, g));
    }

    private static String rule(String table, String index, String kind) {
        return ruleName(send("DescribeContributorInsights", "{'TableName':'" + table + "'"
                + (index == null ? "" : ",'IndexName':'" + index + "'") + "}"), kind);
    }

    private static Response json(String rule, String region) {
        long now = Instant.now().getEpochSecond();
        return given().contentType("application/x-amz-json-1.0").header("Authorization", PartitionMatrix.sigV4Auth(region, "monitoring"))
                .header("X-Amz-Target", "GraniteServiceVersion20100801.GetInsightRuleReport")
                .body(JSON.writeValueAsString(Map.of("RuleName", rule, "StartTime", now - 600, "EndTime", now + 60,
                        "Period", 60, "Metrics", List.of("Maximum", "MaxContributorValue"), "OrderBy", "Sum")))
                .post("/");
    }

    private static Response query(String... params) {
        return QueryRequests.request("test", "monitoring", "GetInsightRuleReport", params).post("/");
    }

    private static JsonNode report(String rule) {
        return JSON.readTree(json(rule, "us-east-1").then().statusCode(200).extract().asString());
    }

    private static void assertUnknown(String rule, String region) {
        Response response = json(rule, region);
        assertEquals(400, response.statusCode());
        assertEquals("InvalidParameterValueException", response.jsonPath().getString("__type"));
        assertEquals("RULE_NAME: " + rule, response.jsonPath().getString("message"));
    }

    @Test
    void theHotKeysOfATableAndOfAnIndexAreReported() {
        createCountedTable("Report-Hot");
        put("Report-Hot", "p1", "g1");
        put("Report-Hot", "p2", "g1");
        send("GetItem", "{'TableName':'Report-Hot','Key':{'pk':{'S':'p2'},'sk':{'N':'1'}}}");

        JsonNode table = report(rule("Report-Hot", null, "PKC"));
        assertEquals("[\"PartitionKey\"]", table.path("KeyLabels").toString());
        assertEquals("Sum", table.path("AggregationStatistic").asString());
        assertEquals(6.5, table.path("AggregateValue").asDouble());
        assertEquals(2, table.path("ApproximateUniqueCount").asInt());
        assertEquals("[\"p2\"]", table.at("/Contributors/0/Keys").toString());
        assertEquals(3.5, table.at("/Contributors/0/ApproximateAggregateValue").asDouble());
        assertEquals("[\"p1\"]", table.at("/Contributors/1/Keys").toString());
        assertFalse(table.path("MetricDatapoints").isEmpty());

        JsonNode index = report(rule("Report-Hot", "byG", "PKC"));
        assertEquals(1, index.path("Contributors").size());
        assertEquals("[\"g1\"]", index.at("/Contributors/0/Keys").toString());
        assertEquals(6, index.at("/Contributors/0/ApproximateAggregateValue").asDouble());
    }

    @Test
    void everyProtocolGivesTheSameReport() throws Exception {
        createCountedTable("Report-Protocols");
        put("Report-Protocols", "p1", "g1");
        String rule = rule("Report-Protocols", null, "PKC");
        JsonNode json = report(rule);
        long start = json.at("/Contributors/0/Datapoints/0/Timestamp").asLong();
        assertEquals(0, start % 60);

        // The reference shows the time of a Query request without a zone.
        String end = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString().replace("Z", "");
        XmlPath xml = query("RuleName", rule, "Period", "60", "MaxContributorCount", "25", "StartTime",
                Instant.now().minusSeconds(600).toString(), "EndTime", end, "Metrics.member.1", "Maximum")
                .then().statusCode(200).extract().xmlPath();
        String result = "GetInsightRuleReportResponse.GetInsightRuleReportResult.";
        assertEquals("PartitionKey", xml.getString(result + "KeyLabels.member"));
        assertEquals("p1", xml.getString(result + "Contributors.member.Keys.member"));
        assertEquals("3.0", xml.getString(result + "Contributors.member.ApproximateAggregateValue"));
        assertEquals(Instant.ofEpochSecond(start).toString(),
                xml.getString(result + "Contributors.member.Datapoints.member.Timestamp"));
        assertTrue(xml.getList(result + "MetricDatapoints.member.Maximum").contains("3.0"));
        assertEquals("", xml.getString(result + "MetricDatapoints.member.MaxContributorValue"));

        long cborEnd = Instant.now().getEpochSecond() + 60;
        byte[] bytes = given().contentType("application/cbor").accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor").header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", "monitoring"))
                .body(CBOR.writeValueAsBytes(Map.of("RuleName", rule, "StartTime", cborEnd - 660, "EndTime", cborEnd,
                        "Period", 60)))
                .post("/service/GraniteServiceVersion20100801/operation/GetInsightRuleReport")
                .then().statusCode(200).extract().asByteArray();
        assertEquals(1, CborTestUtils.tagOf(bytes, "Timestamp"), "epoch seconds");
        JsonNode cbor = CBOR.readTree(bytes);
        assertEquals("p1", cbor.at("/Contributors/0/Keys/0").asString());
        assertEquals(3, cbor.at("/Contributors/0/ApproximateAggregateValue").asDouble());
        assertEquals(start, cbor.at("/Contributors/0/Datapoints/0/Timestamp").asLong());
        assertTrue(cbor.path("MetricDatapoints").isMissingNode());
    }

    @Test
    void aControlCharacterInAKeyIsReplacedInXmlOnly() {
        createCountedTable("Report-Control");
        put("Report-Control", "a\\u0001b", "g1");
        String rule = rule("Report-Control", null, "PKC");

        assertEquals("a\u0001b", report(rule).at("/Contributors/0/Keys/0").asString());
        Instant now = Instant.now();
        XmlPath xml = query("RuleName", rule, "Period", "60", "StartTime", now.minusSeconds(600).toString(),
                "EndTime", now.plusSeconds(60).toString()).then().statusCode(200).extract().xmlPath();
        assertEquals("a\uFFFDb", xml.getString("**.find { it.name() == 'Keys' }.member"));
    }

    @Test
    void aTimeThatCannotBeReadIsMissing() {
        XmlPath error = query("RuleName", "nope", "Period", "60", "StartTime", "yesterday",
                "EndTime", "2026-01-01T00:00:00Z").then().statusCode(400).extract().xmlPath();

        assertEquals("MissingParameter", error.getString("ErrorResponse.Error.Code"));
        assertTrue(error.getString("ErrorResponse.Error.Message").startsWith("MISSING_START_TIME: "));
    }

    @Test
    void aRuleIsKnownOnlyWhileItsTableHasIt() {
        createCountedTable("Report-Rules");
        String accessed = rule("Report-Rules", null, "PKC");
        String throttled = rule("Report-Rules", null, "PKT");
        assertUnknown(accessed, "eu-west-1");
        assertUnknown("nope", "us-east-1");

        insights("Report-Rules", "'ContributorInsightsAction':'ENABLE','ContributorInsightsMode':'THROTTLED_KEYS'");
        assertUnknown(accessed, "us-east-1");
        assertEquals("[]", report(throttled).path("Contributors").toString());

        insights("Report-Rules", "'ContributorInsightsAction':'DISABLE'");
        assertUnknown(throttled, "us-east-1");
    }

    @Test
    void aRuleThatCountedNothingReportsNoContributors() {
        createCountedTable("Report-Empty");
        put("Report-Empty", "p1", "g1");

        for (String kind : List.of("SKC", "PKT", "SKT")) {
            JsonNode report = report(rule("Report-Empty", null, kind));
            assertEquals(0, report.path("AggregateValue").asDouble());
            assertEquals("[]", report.path("Contributors").toString());
            assertEquals(0, report.path("ApproximateUniqueCount").asInt(-1));
        }
    }

    @Test
    void theLabelsAndKeysFollowTheKeySchema() {
        send("CreateTable", """
                {'TableName':'Report-Keys','BillingMode':'PAY_PER_REQUEST',
                 'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'}],
                 'AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'B'},
                     {'AttributeName':'tenant','AttributeType':'S'},{'AttributeName':'area','AttributeType':'N'},
                     {'AttributeName':'rank','AttributeType':'N'}],
                 'GlobalSecondaryIndexes':[{'IndexName':'byArea','KeySchema':[
                     {'AttributeName':'tenant','KeyType':'HASH'},{'AttributeName':'area','KeyType':'HASH'},
                     {'AttributeName':'rank','KeyType':'RANGE'}],'Projection':{'ProjectionType':'KEYS_ONLY'}}]}
                """);
        insights("Report-Keys", "'ContributorInsightsAction':'ENABLE'");
        insights("Report-Keys", "'IndexName':'byArea','ContributorInsightsAction':'ENABLE'");
        send("PutItem", "{'TableName':'Report-Keys','Item':{'pk':{'B':'3q2+7w=='},'tenant':{'S':'acme'},"
                + "'area':{'N':'7.0'},'rank':{'N':'3'}}}");

        assertEquals("[\"[3q2+7w==]\"]", report(rule("Report-Keys", null, "PKC")).at("/Contributors/0/Keys").toString());
        JsonNode index = report(rule("Report-Keys", "byArea", "PKC"));
        assertEquals("[\"PartitionKey0\",\"PartitionKey1\"]", index.path("KeyLabels").toString());
        assertEquals("[\"acme\",\"7\"]", index.at("/Contributors/0/Keys").toString());
        assertEquals("[\"PartitionKey0\",\"PartitionKey1\",\"SortKey\"]",
                report(rule("Report-Keys", "byArea", "SKC")).path("KeyLabels").toString());
    }

    @Test
    void aTableWithALongNameHasAReport() {
        String table = "Report-" + "long".repeat(40);
        createCountedTable(table);
        put(table, "p1", "g1");

        assertEquals(3, report(rule(table, null, "PKC")).path("AggregateValue").asDouble());
    }
}
