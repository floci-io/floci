package io.floci.aws.services.rds.telemetry;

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
        for (String dimension : List.of("db.sql.statement", "statement")) {
            pi(ROOT, resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId,
                    "RequestedDimensions", List.of(dimension))).statusCode(200)
                    .body("Dimensions[0].Dimension", equalTo("db.sql.statement"))
                    .body("Dimensions[0].Value", equalTo(LOCK_SQL));
        }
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
                   "Resource":"%s","Condition":{"ForAnyValue:StringEquals":{"pi:Dimensions":"db.sql.statement"}}}
                ]}
                """.formatted(arn, arn));

        Map<String, Object> describe = new LinkedHashMap<>();
        describe.put("StartTime", from.getEpochSecond());
        describe.put("EndTime", Instant.now().getEpochSecond());
        describe.put("Metric", "db.load.avg");
        List<Map<String, Object>> sqlTextGroups = List.of(Map.of("Group", "db.sql"),
                Map.of("Group", "db.sql", "Dimensions", List.of("db.sql.statement")));
        for (Map<String, Object> group : sqlTextGroups) {
            describe.put("GroupBy", group);
            pi(reader, resource, "DescribeDimensionKeys", describe)
                    .statusCode(400).body("__type", equalTo("AccessDeniedException"));
            pi(reader, resource, "GetResourceMetrics", Map.of("StartTime", from.getEpochSecond(),
                    "EndTime", Instant.now().getEpochSecond(), "MetricQueries", List.of(Map.of("Metric", "db.load.avg",
                            "GroupBy", group))))
                    .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        }
        describe.put("GroupBy", Map.of("Group", "db.sql", "Dimensions", List.of("db.sql.id")));
        String sqlId = pi(reader, resource, "DescribeDimensionKeys", describe)
                .statusCode(200).extract().path("Keys[0].Dimensions.'db.sql.id'");
        pi(reader, resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId))
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        for (String dimension : List.of("db.sql.statement", "statement")) {
            pi(reader, resource, "GetDimensionKeyDetails", Map.of("Group", "db.sql", "GroupIdentifier", sqlId,
                    "RequestedDimensions", List.of(dimension)))
                    .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        }
        for (Map<String, Object> group : sqlTextGroups) {
            describe.put("PartitionBy", group);
            pi(reader, resource, "DescribeDimensionKeys", describe)
                    .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        }
        describe.remove("PartitionBy");
        describe.put("Filter", Map.of("db.sql.statement", LOCK_SQL.substring(0, 500)));
        pi(reader, resource, "DescribeDimensionKeys", describe).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        pi(reader, createInstance(), "GetResourceMetadata", Map.of()).statusCode(400).body("__type", equalTo("AccessDeniedException"));

        List<String> sqlDimensions = pi(reader, resource, "ListAvailableResourceDimensions",
                Map.of("Metrics", List.of("db.load"), "AuthorizedActions", List.of("GetResourceMetrics")))
                .statusCode(200).extract().jsonPath().getList(
                        "MetricDimensions[0].Groups.find { it.Group == 'db.sql' }.Dimensions.Identifier");
        assertEquals(List.of("db.sql.id", "db.sql.db_id"), sqlDimensions);
        pi(ROOT, resource, "ListAvailableResourceDimensions",
                Map.of("Metrics", List.of("db.load"), "AuthorizedActions", List.of("GetDimensionKeyDetails")))
                .statusCode(200).body("MetricDimensions[0].Groups.Group", equalTo(List.of("db.sql")))
                .body("MetricDimensions[0].Groups[0].Dimensions.Identifier", equalTo(List.of("db.sql.statement")));

        // The list action alone can discover all dimensions, including ones the caller cannot query.
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "pi-access", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"pi:ListAvailableResourceDimensions","Resource":"%s"},
                  {"Effect":"Allow","Action":"pi:GetResourceMetrics","Resource":"%s",
                   "Condition":{"ForAllValues:StringEquals":{"pi:Dimensions":["db.sql.id","db.user.name","db.wait_event.name"]}}}
                ]}
                """.formatted(arn, arn));
        pi(reader, resource, "ListAvailableResourceDimensions", Map.of("Metrics", List.of("db.load")))
                .statusCode(200).body("MetricDimensions[0].Groups.find { it.Group == 'db.sql' }.Dimensions.Identifier",
                        equalTo(List.of("db.sql.id", "db.sql.db_id", "db.sql.statement")));
        pi(reader, resource, "ListAvailableResourceDimensions",
                Map.of("Metrics", List.of("db.load"), "AuthorizedActions", List.of("GetResourceMetrics")))
                .statusCode(200).body("MetricDimensions[0].Groups.find { it.Group == 'db.sql' }.Dimensions.Identifier",
                        equalTo(List.of("db.sql.id")));
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("StartTime", from.getEpochSecond());
        metrics.put("EndTime", Instant.now().getEpochSecond());
        // AWS's discovery sample puts db.user.id in db.user, so the whole group asks for more than the policy allows.
        for (Map<String, Object> refused : List.<Map<String, Object>>of(Map.of("Group", "db.user"),
                Map.of("Group", "db.wait_event", "Dimensions", List.of("db.wait_event.type")))) {
            metrics.put("MetricQueries", List.of(Map.of("Metric", "db.load.avg", "GroupBy", refused)));
            pi(reader, resource, "GetResourceMetrics", metrics)
                    .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        }
        for (String group : List.of("db.user", "db.wait_event")) {
            metrics.put("MetricQueries", List.of(Map.of("Metric", "db.load.avg",
                    "GroupBy", Map.of("Group", group, "Dimensions", List.of(group + ".name")))));
            pi(reader, resource, "GetResourceMetrics", metrics).statusCode(200);
        }

        pi(reader, resource, "ListAvailableResourceDimensions", Map.of("Metrics", List.of("db.load"),
                "AuthorizedActions", List.of("GetResourceMetrics", "DescribeDimensionKeys")))
                .statusCode(200).body("MetricDimensions[0].Groups", equalTo(List.of()));

        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "pi-access", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"pi:*","Resource":"%s"}]}
                """.formatted(arn));
        Map<String, String> waitGroup = Map.of("Group", "db.wait_event");
        metrics.put("MetricQueries", List.of(Map.of("Metric", "db.load.avg", "GroupBy", waitGroup)));
        pi(reader, resource, "GetResourceMetrics", metrics).statusCode(200)
                .body("MetricList[0].Key.Dimensions.'db.wait_event.name'", equalTo("Lock:advisory"));
        describe.remove("Filter");
        describe.put("GroupBy", waitGroup);
        pi(reader, resource, "DescribeDimensionKeys", describe).statusCode(200)
                .body("Keys[0].Dimensions.'db.wait_event.name'", equalTo("Lock:advisory"));

        // The guide's example policy: a Deny naming db.application.name leaves a group without that member readable.
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamRoot, name, "pi-access", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["pi:DescribeDimensionKeys","pi:GetResourceMetrics"],"Resource":"%s"},
                  {"Effect":"Deny","Action":["pi:DescribeDimensionKeys","pi:GetResourceMetrics"],"Resource":"%s",
                   "Condition":{"ForAnyValue:StringEquals":{"pi:Dimensions":["db.application.name"]}}}
                ]}
                """.formatted(arn, arn));
        pi(reader, resource, "GetResourceMetrics", metrics).statusCode(200)
                .body("MetricList[0].Key.Dimensions.'db.wait_event.name'", equalTo("Lock:advisory"));
        pi(reader, resource, "DescribeDimensionKeys", describe).statusCode(200)
                .body("Keys[0].Dimensions.'db.wait_event.name'", equalTo("Lock:advisory"));
        metrics.put("MetricQueries", List.of(Map.of("Metric", "db.load.avg",
                "GroupBy", Map.of("Group", "db.application"))));
        pi(reader, resource, "GetResourceMetrics", metrics)
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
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
