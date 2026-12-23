package io.floci.aws.services.rds.telemetry;

import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.JsonConfig;
import io.restassured.parsing.Parser;
import io.restassured.path.json.config.JsonPathConfig.NumberReturnType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static io.restassured.RestAssured.registerParser;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(PiReadIntegrationTest.Profile.class)
class PiReadIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String JSON_1_1 = "application/x-amz-json-1.1";
    private static final String REGION = "us-east-1";
    private static final String LOCK_SQL = "SELECT pg_advisory_xact_lock(54321) /* " + "x".repeat(530) + " */";
    private static final Session WAITING = new Session(12, "postgres", "testadmin", "127.0.0.1", "Lock",
            "advisory", null, LOCK_SQL, false);
    private static final Session RUNNING = new Session(13, "postgres", "testadmin", "127.0.0.1", null,
            null, null, "SELECT 1", false);
    private static final UserCredentials ROOT = new UserCredentials(ACCOUNT, "test");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    PostgresLoadHistory history;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void registerPiResponseParser() {
        registerParser(JSON_1_1, Parser.JSON);
    }

    @Test
    void queriesLoadAndSqlWithinTheResourceTimeRange() {
        String resource = createInstance();
        Instant from = Instant.ofEpochSecond(Instant.now().getEpochSecond() - 10);
        Instant to = from.plusSeconds(3);
        record(resource, from, 33, WAITING, RUNNING);
        record(resource, from.plusSeconds(1), WAITING);
        record(resource, from.plusSeconds(2));
        record(resource, to, RUNNING);
        Map<String, Object> time = Map.of("StartTime", from.getEpochSecond(), "EndTime", to.getEpochSecond());

        Map<String, Object> query = new LinkedHashMap<>(time);
        query.put("GroupBy", Map.of("Group", "db.sql"));
        query.put("PartitionBy", Map.of("Group", "db.wait_event", "Dimensions", List.of("db.wait_event.name")));
        query.put("Metric", "db.load.avg");
        query.put("MaxResults", 1);
        String token = pi(ROOT, resource, "DescribeDimensionKeys", query)
                .statusCode(200)
                .body("Keys", hasSize(1))
                .body("Keys[0].Total", closeTo(2.0 / 3, 0.00001))
                .body("Keys[0].Partitions", contains(closeTo(2.0 / 3, 0.00001), closeTo(0, 0.00001)))
                .extract().path("NextToken");

        String sqlId = pi(ROOT, resource, "DescribeDimensionKeys", query)
                .statusCode(200)
                .body("Keys[0].Dimensions.'db.sql.statement'", equalTo(LOCK_SQL.substring(0, 500)))
                .extract().path("Keys[0].Dimensions.'db.sql.id'");
        query.put("NextToken", token);
        pi(ROOT, resource, "DescribeDimensionKeys", query).statusCode(200)
                .body("Keys[0].Dimensions.'db.sql.statement'", equalTo("SELECT 1"));

        pi(ROOT, resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId))
                .statusCode(200).body("Dimensions[0].Value", equalTo(LOCK_SQL));
        pi(ROOT, createInstance(), "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId))
                .statusCode(200).body("Dimensions[0].Status", equalTo("UNAVAILABLE"));

        Map<String, Object> metrics = new LinkedHashMap<>(time);
        metrics.put("PeriodAlignment", "START_TIME");
        metrics.put("MetricQueries", List.of(Map.of("Metric", "db.load.avg"), Map.of(
                "Metric", "db.load.avg", "GroupBy", Map.of("Group", "db.wait_event"),
                "Filter", Map.of("db.sql.id", sqlId))));
        pi(ROOT, resource, "GetResourceMetrics", metrics)
                .statusCode(200)
                .body("MetricList[0].DataPoints.Value", contains(33.0, 1.0, 0.0))
                .body("MetricList[1].DataPoints[0].Timestamp", equalTo((int) from.getEpochSecond()))
                .body("MetricList[1].Key.Dimensions.'db.wait_event.name'", equalTo("Lock:advisory"))
                .body("MetricList[1].DataPoints.Value", contains(1.0, 1.0, 0.0));
        metrics.put("PeriodInSeconds", 2);
        pi(ROOT, resource, "GetResourceMetrics", metrics)
                .statusCode(400).body("__type", is("InvalidArgumentException"));
    }

    @Test
    void metadataReportsEnabledForAStandaloneInstanceWithABlankClusterId() {
        String resource = createInstance(" ", true);
        pi(ROOT, resource, "GetResourceMetadata", Map.of()).statusCode(200)
                .body("Features.PERFORMANCE_INSIGHTS.Status", equalTo("ENABLED"));
    }

    @Test
    void paginationAcceptsReorderedRequestFields() {
        String resource = createInstance();
        Instant start = Instant.ofEpochSecond(Instant.now().getEpochSecond() - 10);
        record(resource, start, WAITING, WAITING);
        record(resource, start.plusSeconds(1), RUNNING);
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("Group", "db.sql");
        group.put("Dimensions", List.of("db.sql.statement"));
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("StartTime", start.getEpochSecond());
        first.put("EndTime", start.plusSeconds(2).getEpochSecond());
        first.put("Metric", "db.load.avg");
        first.put("GroupBy", group);
        first.put("MaxResults", 1);
        String token = pi(ROOT, resource, "DescribeDimensionKeys", first).statusCode(200)
                .body("Keys[0].Dimensions.'db.sql.statement'", equalTo(LOCK_SQL.substring(0, 500)))
                .extract().path("NextToken");

        Map<String, Object> reorderedGroup = new LinkedHashMap<>();
        reorderedGroup.put("Dimensions", group.get("Dimensions"));
        reorderedGroup.put("Group", group.get("Group"));
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("GroupBy", reorderedGroup);
        next.put("Metric", first.get("Metric"));
        next.put("EndTime", first.get("EndTime"));
        next.put("StartTime", first.get("StartTime"));
        next.put("NextToken", token);
        pi(ROOT, resource, "DescribeDimensionKeys", next).statusCode(200)
                .body("Keys.Dimensions.'db.sql.statement'", contains("SELECT 1"));
    }

    @Test
    void invalidRequestsLeaveRetainedSamplesIntact() {
        String resource = createInstance();
        Instant start = Instant.ofEpochSecond(Instant.now().getEpochSecond() - 10);
        Instant end = start.plusSeconds(2);
        record(resource, start, WAITING);
        List<PostgresLoadSample> before = history.read(ACCOUNT, REGION, resource, start, end);
        Map<String, Object> metrics = Map.of("StartTime", start.getEpochSecond(), "EndTime", end.getEpochSecond(),
                "MetricQueries", List.of(Map.of("Metric", "db.load.avg")));
        for (Map<String, ?> invalid : List.<Map<String, ?>>of(
                Map.of("PeriodAlignment", "MIDDLE"),
                Map.of("MetricQueries", List.of()),
                Map.of("MetricQueries", Collections.nCopies(16, Map.of("Metric", "db.load.avg"))),
                Map.of("MetricQueries", List.of(Map.of("Metric", "db.unknown.avg"))),
                Map.of("MetricQueries", List.of(Map.of("Metric", "db.load.avg", "Filter", Map.of("unknown", "x")))),
                Map.of("StartTime", end.getEpochSecond()),
                Map.of("NextToken", "invalid"),
                Map.of("ServiceType", "EC2"),
                Map.of("Identifier", "^invalid^"))) {
            Map<String, Object> request = new LinkedHashMap<>(metrics);
            request.putAll(invalid);
            assertInvalid(resource, "GetResourceMetrics", request);
        }
        assertInvalid(resource, "ListAvailableResourceDimensions",
                Map.of("Metrics", List.of("db.load"), "AuthorizedActions", List.of("WriteResourceMetrics")));
        assertInvalid(resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", "unknown",
                "RequestedDimensions", List.of("db.sql.id")));
        String token = pi(ROOT, resource, "ListAvailableResourceMetrics", Map.of("MetricTypes", List.of("db"),
                "MaxResults", 1)).statusCode(200).extract().path("NextToken");
        assertInvalid(resource, "ListAvailableResourceMetrics", Map.of("MetricTypes", List.of("os"),
                "NextToken", token));
        assertInvalid(resource, "ListAvailableResourceMetrics", Map.of("MetricTypes", List.of("db"),
                "NextToken", token + ":invalid"));
        assertEquals(1, before.size());
        assertEquals(before, history.read(ACCOUNT, REGION, resource, start, end));
    }

    @Test
    void retrievesLockEdgesAndPlansCapturedAfterTheQueryWindow() {
        String resource = createInstance();
        Instant start = Instant.now().minusSeconds(15);
        Session waiting = new Session(12, "postgres", "testadmin", null, "Lock", "advisory",
                456L, LOCK_SQL, false, List.of(11, 13));
        record(resource, start, waiting);
        String rawPlan = "{\"Plan\":{\"Node Type\":\"Result\"}}";
        history.record(ACCOUNT, REGION, resource, 7, new PostgresLoadSample(start.plusSeconds(2), 0, List.of(),
                List.of(new Plan(start.plusSeconds(1), waiting.pid(), waiting.database(), waiting.user(),
                        waiting.queryId(), waiting.sql(), rawPlan))));
        Map<String, Object> query = new LinkedHashMap<>(Map.of(
                "StartTime", start.minusSeconds(1).getEpochSecond(), "EndTime", start.plusSeconds(2).getEpochSecond(),
                "Metric", "db.load.avg", "GroupBy", Map.of("Group", "db.lock_snapshot")));
        String lockId = pi(ROOT, resource, "DescribeDimensionKeys", query).statusCode(200)
                .extract().path("Keys[0].Dimensions.'db.lock_snapshot.id'");
        assertEquals(Long.toString(start.getEpochSecond()), lockId);
        String snapshot = pi(ROOT, resource, "GetDimensionKeyDetails", Map.of("Group", "db.lock_snapshot",
                        "GroupIdentifier", lockId, "RequestedDimensions", List.of("lock_trees")))
                .statusCode(200).body("Dimensions[0].Status", equalTo("AVAILABLE"))
                .extract().path("Dimensions[0].Value");
        assertEquals(2, mapper.readTree(snapshot).path("edges").size());
        assertEquals(11, mapper.readTree(snapshot).path("edges").get(0).path("blockingPid").asInt());
        assertEquals(12, mapper.readTree(snapshot).path("edges").get(0).path("blockedPid").asInt());

        query.put("GroupBy", Map.of("Group", "db.execution_plan"));
        String sqlId = mapper.readTree(snapshot).path("edges").get(0).path("sqlId").asString();
        query.put("Filter", Map.of("db.sql.id", sqlId));
        String planId = pi(ROOT, resource, "DescribeDimensionKeys", query).statusCode(200)
                .extract().path("Keys[0].Dimensions.'db.execution_plan.id'");
        pi(ROOT, resource, "GetDimensionKeyDetails", Map.of("Group", "db.execution_plan", "GroupIdentifier", planId))
                .statusCode(200).body("Dimensions[0].Value", equalTo(rawPlan));
        query.put("EndTime", start.plusSeconds(1).getEpochSecond());
        pi(ROOT, resource, "DescribeDimensionKeys", query).statusCode(200).body("Keys", hasSize(0));
        pi(ROOT, createInstance(), "GetDimensionKeyDetails",
                Map.of("Group", "db.execution_plan", "GroupIdentifier", planId))
                .statusCode(200).body("Dimensions[0].Status", equalTo("UNAVAILABLE"));
    }

    @Test
    void createsListsAndRetrievesTimeBoundedAnalysisReports() {
        String resource = createInstance();
        Instant start = Instant.now().minusSeconds(20);
        record(resource, start.plusSeconds(1), WAITING);
        record(resource, start.plusSeconds(11), RUNNING);
        Map<String, Object> time = Map.of("StartTime", start.getEpochSecond(), "EndTime", start.plusSeconds(5).getEpochSecond());
        String reportId = pi(ROOT, resource, "CreatePerformanceAnalysisReport", time)
                .statusCode(200).extract().path("AnalysisReportId");
        pi(ROOT, resource, "CreatePerformanceAnalysisReport", time).statusCode(200);
        String next = pi(ROOT, resource, "ListPerformanceAnalysisReports", Map.of("MaxResults", 1))
                .statusCode(200).body("AnalysisReports", hasSize(1)).extract().path("NextToken");
        pi(ROOT, resource, "ListPerformanceAnalysisReports", Map.of("MaxResults", 1, "NextToken", next))
                .statusCode(200).body("AnalysisReports", hasSize(1));
        Map<String, String> report = Map.of("AnalysisReportId", reportId);
        pi(ROOT, resource, "GetPerformanceAnalysisReport", report).statusCode(200)
                .body("AnalysisReport.Status", equalTo("SUCCEEDED"))
                .body("AnalysisReport.Insights[0].Description", containsString("across 1 samples"))
                .body("AnalysisReport.Insights[1].InsightType", equalTo("LOCK_CONTENTION"));
        pi(ROOT, resource, "ListPerformanceAnalysisReportRecommendations", report).statusCode(200)
                .body("Recommendations[0].RecommendationDescription", containsString("blocking transactions"));
        pi(ROOT, createInstance(), "GetPerformanceAnalysisReport", report).statusCode(400);
        pi(ROOT, resource, "DeletePerformanceAnalysisReport", report).statusCode(200);
        pi(ROOT, resource, "GetPerformanceAnalysisReport", report).statusCode(400);
    }

    @Test
    void createsAndUpdatesReportTags() {
        String resource = createInstance();
        String id = pi(ROOT, resource, "CreatePerformanceAnalysisReport", taggedReportRequest())
                .statusCode(200).extract().path("AnalysisReportId");
        String arn = reportArn(resource, id);
        pi(ROOT, resource, "ListPerformanceAnalysisReports", Map.of()).statusCode(200)
                .body("AnalysisReports[0].Tags", equalTo(null));
        pi(ROOT, resource, "ListPerformanceAnalysisReports", Map.of("ListTags", true)).statusCode(200)
                .body("AnalysisReports[0].Tags[0].Key", equalTo("team"))
                .body("AnalysisReports[0].Tags[0].Value", equalTo("analytics"));
        pi(ROOT, resource, "TagResource", Map.of("ResourceARN", arn.replace("/rds/", "/RDS/"),
                "Tags", List.of(Map.of("Key", "team", "Value", "database"),
                        Map.of("Key", "env", "Value", "test")))).statusCode(200);
        pi(ROOT, resource, "ListTagsForResource", Map.of("ResourceARN", arn)).statusCode(200)
                .body("Tags.find { it.Key == 'team' }.Value", equalTo("database"))
                .body("Tags.find { it.Key == 'env' }.Value", equalTo("test"));
        pi(ROOT, resource, "UntagResource", Map.of("ResourceARN", arn, "TagKeys", List.of("team"))).statusCode(200);
        pi(ROOT, resource, "ListTagsForResource", Map.of("ResourceARN", arn)).statusCode(200)
                .body("Tags.Key", contains("env"));
        pi(ROOT, resource, "ListTagsForResource",
                Map.of("ResourceARN", arn.replace(ACCOUNT, "111111111111"))).statusCode(400)
                .body("__type", equalTo("InvalidArgumentException"));
        String metricArn = "arn:aws:pi:" + REGION + ":" + ACCOUNT + ":metrics/rds/" + resource;
        pi(ROOT, resource, "ListTagsForResource", Map.of("ResourceARN", metricArn)).statusCode(200)
                .body("Tags", hasSize(0));
        for (String invalidArn : List.of(arn.replace("perf-reports/", "perf-reports:"), arn + "/extra",
                metricArn.replace("metrics/", "metrics:"))) {
            pi(ROOT, resource, "ListTagsForResource", Map.of("ResourceARN", invalidArn)).statusCode(400)
                    .body("__type", equalTo("InvalidArgumentException"));
        }
    }

    @Test
    void checksTagOnCreateAndAuthorizesReadsAndUpdatesOnTheReportArn() {
        String resource = createInstance();
        String name = "pi-tags-" + UUID.randomUUID();
        String iamRoot = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                + "/20260101/us-east-1/iam/aws4_request, SignedHeaders=host, Signature=test";
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iamRoot, name);
        String wildcard = reportArn(resource, "*");
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "create-report", """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Action":["pi:CreatePerformanceAnalysisReport","pi:ListPerformanceAnalysisReports"],
                  "Resource":"%s"
                }]}
                """.formatted(wildcard));
        pi(user, resource, "CreatePerformanceAnalysisReport", taggedReportRequest())
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "create-report-tags", """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Action":"pi:TagResource","Resource":"%s",
                  "Condition":{"StringEquals":{"aws:RequestTag/team":"analytics"}}
                }]}
                """.formatted(wildcard));
        String id = pi(user, resource, "CreatePerformanceAnalysisReport", taggedReportRequest())
                .statusCode(200).extract().path("AnalysisReportId");
        String arn = reportArn(resource, id);
        pi(user, resource, "ListPerformanceAnalysisReports", Map.of("ListTags", true)).statusCode(200)
                .body("AnalysisReports[0].Tags", equalTo(null));
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "report-tags", """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Action":["pi:ListTagsForResource","pi:TagResource","pi:UntagResource"],
                  "Resource":"%s",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"analytics"}}
                }]}
                """.formatted(arn));
        pi(user, resource, "ListPerformanceAnalysisReports", Map.of("ListTags", true)).statusCode(200)
                .body("AnalysisReports[0].Tags[0].Key", equalTo("team"));
        pi(user, resource, "TagResource", Map.of("ResourceARN", arn,
                "Tags", List.of(Map.of("Key", "env", "Value", "test")))).statusCode(200);
        pi(user, resource, "UntagResource", Map.of("ResourceARN", arn, "TagKeys", List.of("team"))).statusCode(200);
        pi(user, resource, "ListTagsForResource", Map.of("ResourceARN", arn))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    private static Map<String, Object> taggedReportRequest() {
        Instant start = Instant.now().minusSeconds(20);
        return Map.of("StartTime", start.getEpochSecond(), "EndTime", start.plusSeconds(1).getEpochSecond(),
                "Tags", List.of(Map.of("Key", "team", "Value", "analytics")));
    }

    private static String reportArn(String resource, String report) {
        return "arn:aws:pi:" + REGION + ":" + ACCOUNT + ":perf-reports/rds/" + resource + "/" + report;
    }

    @Test
    void resumesReportPaginationAfterDeletingTheCursorReport() {
        String resource = createInstance();
        Instant start = Instant.now().minusSeconds(20);
        String older = pi(ROOT, resource, "CreatePerformanceAnalysisReport",
                Map.of("StartTime", start.getEpochSecond(), "EndTime", start.plusSeconds(1).getEpochSecond()))
                .statusCode(200).extract().path("AnalysisReportId");
        String newer = pi(ROOT, resource, "CreatePerformanceAnalysisReport",
                Map.of("StartTime", start.plusSeconds(1).getEpochSecond(), "EndTime", start.plusSeconds(2).getEpochSecond()))
                .statusCode(200).extract().path("AnalysisReportId");
        String next = pi(ROOT, resource, "ListPerformanceAnalysisReports", Map.of("MaxResults", 1))
                .statusCode(200).body("AnalysisReports[0].AnalysisReportId", equalTo(newer))
                .extract().path("NextToken");
        pi(ROOT, resource, "DeletePerformanceAnalysisReport", Map.of("AnalysisReportId", newer)).statusCode(200);
        pi(ROOT, resource, "ListPerformanceAnalysisReports", Map.of("MaxResults", 1, "NextToken", next))
                .statusCode(200).body("AnalysisReports.AnalysisReportId", contains(older));
    }

    @Test
    void reportsModeledBoundsAsSmithyValidationErrors() {
        String resource = createInstance();
        Instant start = Instant.now().minusSeconds(20);
        pi(ROOT, resource, "ListAvailableResourceMetrics", Map.of("MetricTypes", List.of("db"), "MaxResults", 26))
                .statusCode(400).body("__type", equalTo("InvalidArgumentException"))
                .body("message", containsString("Value '26' at 'maxResults' failed to satisfy constraint"));
        pi(ROOT, resource, "ListAvailableResourceMetrics", Map.of("MetricTypes", List.of("db"), "MaxResults", 0))
                .statusCode(200).body("Metrics", hasSize(2));
        pi(ROOT, resource, "GetResourceMetrics", Map.of(
                "StartTime", start.getEpochSecond(), "EndTime", start.plusSeconds(2).getEpochSecond(),
                "MetricQueries", List.of()))
                .statusCode(400).body("__type", equalTo("InvalidArgumentException"))
                .body("message", containsString("Value at 'metricQueries' failed to satisfy constraint"));
    }

    @Test
    void authorizesTheResourceAndEveryPathToSqlText() {
        String resource = createInstance();
        Instant from = Instant.now().minusSeconds(5);
        record(resource, from, WAITING);
        String name = "pi-" + UUID.randomUUID();
        String iamRoot = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                + "/20260101/us-east-1/iam/aws4_request, SignedHeaders=host, Signature=test";
        UserCredentials reader = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iamRoot, name);
        String arn = "arn:aws:pi:us-east-1:" + ACCOUNT + ":metrics/rds/" + resource;
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "pi-access", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"pi:*","Resource":"%s"},
                  {"Effect":"Deny","Action":["pi:DescribeDimensionKeys","pi:GetResourceMetrics","pi:GetDimensionKeyDetails"],
                   "Resource":"%s","Condition":{"ForAnyValue:StringEquals":{"pi:Dimensions":["db.sql.statement","db.execution_plan.raw_plan","db.lock_snapshot.lock_trees"]}}}
                ]}
                """.formatted(arn, arn));

        Map<String, Object> describe = new LinkedHashMap<>();
        describe.put("StartTime", from.getEpochSecond());
        describe.put("EndTime", Instant.now().getEpochSecond());
        describe.put("Metric", "db.load.avg");
        describe.put("GroupBy", Map.of("Group", "db.sql"));
        pi(reader, resource, "DescribeDimensionKeys", describe).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        describe.put("GroupBy", Map.of("Group", "db.sql", "Dimensions", List.of("db.sql.id")));
        String sqlId = pi(reader, resource, "DescribeDimensionKeys", describe)
                .statusCode(200).extract().path("Keys[0].Dimensions.'db.sql.id'");
        pi(reader, resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        pi(reader, resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId,
                "RequestedDimensions", List.of("db.sql.statement")))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        describe.put("PartitionBy", Map.of("Group", "db.sql", "Dimensions", List.of("db.sql.statement")));
        pi(reader, resource, "DescribeDimensionKeys", describe).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        describe.remove("PartitionBy");
        pi(reader, resource, "GetDimensionKeyDetails",
                Map.of("Group", "db.execution_plan", "GroupIdentifier", sqlId, "RequestedDimensions", List.of("raw_plan")))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        pi(reader, resource, "GetDimensionKeyDetails", Map.of("Group", "db.lock_snapshot", "GroupIdentifier", "1"))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        pi(reader, resource, "ListPerformanceAnalysisReports", Map.of())
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        describe.put("Filter", Map.of("db.sql.statement", LOCK_SQL.substring(0, 500)));
        pi(reader, resource, "DescribeDimensionKeys", describe).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        pi(reader, createInstance(), "GetResourceMetadata", Map.of()).statusCode(400).body("__type", equalTo("AccessDeniedException"));

        List<String> sqlDimensions = pi(reader, resource, "ListAvailableResourceDimensions",
                Map.of("Metrics", List.of("db.load"), "AuthorizedActions", List.of("GetResourceMetrics")))
                .statusCode(200).extract().jsonPath().getList(
                        "MetricDimensions[0].Groups.find { it.Group == 'db.sql' }.Dimensions.Identifier");
        assertEquals(List.of("db.sql.id", "db.sql.db_id"), sqlDimensions);
        Map<String, Object> detailDiscovery = Map.of("Metrics", List.of("db.load"),
                "AuthorizedActions", List.of("GetDimensionKeyDetails"));
        pi(ROOT, resource, "ListAvailableResourceDimensions", detailDiscovery).statusCode(200)
                .body("MetricDimensions[0].Groups.Dimensions.Identifier.flatten()", containsInAnyOrder(
                        "db.sql.statement", "db.lock_snapshot.lock_trees", "db.execution_plan.raw_plan"));
        pi(reader, resource, "ListAvailableResourceDimensions", detailDiscovery)
                .statusCode(200).body("MetricDimensions[0].Groups", equalTo(List.of()));
        pi(reader, resource, "GetResourceMetrics", Map.of("StartTime", from.getEpochSecond(),
                "EndTime", Instant.now().getEpochSecond(), "MetricQueries", List.of(Map.of("Metric", "db.load.avg",
                        "GroupBy", Map.of("Group", "db.sql")))))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));

        // The list action alone can discover all dimensions, including ones the caller cannot query.
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "pi-access", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"pi:ListAvailableResourceDimensions","Resource":"%s"},
                  {"Effect":"Allow","Action":"pi:GetResourceMetrics","Resource":"%s",
                   "Condition":{"ForAllValues:StringEquals":{"pi:Dimensions":"db.sql.id"}}}
                ]}
                """.formatted(arn, arn));
        pi(reader, resource, "ListAvailableResourceDimensions", Map.of("Metrics", List.of("db.load")))
                .statusCode(200).body("MetricDimensions[0].Groups.find { it.Group == 'db.sql' }.Dimensions.Identifier",
                        equalTo(List.of("db.sql.id", "db.sql.db_id", "db.sql.statement")));
        pi(reader, resource, "ListAvailableResourceDimensions",
                Map.of("Metrics", List.of("db.load"), "AuthorizedActions", List.of("GetResourceMetrics")))
                .statusCode(200).body("MetricDimensions[0].Groups.find { it.Group == 'db.sql' }.Dimensions.Identifier",
                        equalTo(List.of("db.sql.id")));
        pi(reader, resource, "ListAvailableResourceDimensions", Map.of("Metrics", List.of("db.load"),
                "AuthorizedActions", List.of("GetResourceMetrics", "DescribeDimensionKeys")))
                .statusCode(200).body("MetricDimensions[0].Groups", equalTo(List.of()));
    }

    private String createInstance() {
        return createInstance(null, false);
    }

    private String createInstance(String clusterId, boolean insightsEnabled) {
        String name = "pi-" + UUID.randomUUID();
        String id;
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            id = rds.createDBInstance(b -> b.dbInstanceIdentifier(name).engine("postgres")
                    .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("testadmin")
                    .masterUserPassword("SyntheticPassword123").dbClusterIdentifier(clusterId)
                    .enablePerformanceInsights(insightsEnabled)).dbInstance().dbiResourceId();
        }
        cleanup.register(() -> {
            try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
                rds.deleteDBInstance(b -> b.dbInstanceIdentifier(name).skipFinalSnapshot(true));
            }
        });
        return id;
    }

    private void record(String resource, Instant time, Session... sessions) {
        record(resource, time, sessions.length, sessions);
    }

    private void record(String resource, Instant time, long activeSessions, Session... sessions) {
        history.record(ACCOUNT, REGION, resource, 7, new PostgresLoadSample(time, activeSessions, List.of(sessions)));
    }

    private ValidatableResponse pi(UserCredentials credentials, String resource, String action, Map<String, ?> params) {
        Map<String, Object> request = new LinkedHashMap<>(params);
        request.putIfAbsent("ServiceType", "RDS");
        request.putIfAbsent("Identifier", resource);
        return given().port(endpoint.getPort())
                .config(config().jsonConfig(JsonConfig.jsonConfig().numberReturnType(NumberReturnType.DOUBLE)))
                .filter(AwsRequestSigner.signedAs(credentials.accessKeyId(), credentials.secretAccessKey(), "pi"))
                .header("X-Amz-Target", "PerformanceInsightsv20180227." + action)
                .contentType(JSON_1_1).body(mapper.writeValueAsBytes(request))
                .when().post("/").then();
    }

    private void assertInvalid(String resource, String action, Map<String, ?> request) {
        pi(ROOT, resource, action, request).statusCode(400).body("__type", equalTo("InvalidArgumentException"));
    }

    public static class Profile extends RdsMockProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new LinkedHashMap<>(super.getConfigOverrides());
            overrides.putAll(IamEnforcementProfile.enforcementOverrides());
            return overrides;
        }
    }
}
