package io.floci.aws.services.aps;

import com.google.protobuf.CodedOutputStream;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LogsRequests;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.xerial.snappy.Snappy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.Metric;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.services.aps.ApsSignedRequests.APS;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs AMP's Prometheus-compatible APIs on a real Cortex, started by {@link CortexSidecarManager}
 * exactly as in production: a remote write a Prometheus server would send (a snappy-compressed
 * protobuf {@code WriteRequest}), then the queries, series, labels and rules a Grafana data source
 * reads, and a second workspace that sees none of the first one's series. Then the workspace's
 * contents, each checked by Cortex as it is written: a rule group or an alert manager definition
 * Cortex refuses is refused with Cortex's reason, and one it takes, the definition once Floci has
 * pointed its SNS receiver at Floci, is active. When Cortex evaluates the rules and sends the
 * alerts is Cortex's own schedule, so it is not waited for here. Last, the workspace's logs: a query
 * over the query logging threshold, and a rule that fails each evaluation of a group evaluated every
 * second, each reach the log group in AMP's shape, as Floci reads them from Cortex's log; that group's
 * evaluations and failures, and the workspace's query samples, reach CloudWatch's {@code AWS/Prometheus}
 * as Floci reads them from Cortex's own metrics. Then, AMP's records kept in persistent mode, the
 * sample outlives the container on its volume: stopped as a restart stops it, Cortex is replaced by
 * the next request, and the replacement answers it. Last, a query and a remote write over AMP's
 * request size quota, 1 MB "for ingestion or query", are each refused by Cortex with its own answer.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class ApsCortexDockerNightlyIntegrationTest {

    private static final String METRIC = "floci_amp_nightly_total";
    private static final long SAMPLE_MILLIS = System.currentTimeMillis();
    private static final String ALERT = "FlociAmpNightlyAlert";
    private static final Duration LOG_TIMEOUT = Duration.ofSeconds(60);
    /** Just over the 1 MB request size quota, which Floci starts Cortex with. */
    private static final int OVER_REQUEST_SIZE = 1_100_000;

    private static String workspace;
    private static String otherWorkspace;

    @Inject
    EmulatorConfig config;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    ApsVendedMetrics vendedMetrics;

    @Inject
    KmsService kms;

    @BeforeAll
    static void requireCortex() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.cortex-image");
    }

    @Test
    @Order(0)
    void createTwoWorkspaces() {
        workspace = createWorkspace("cortex-nightly");
        otherWorkspace = createWorkspace("cortex-nightly-other");
    }

    @Test
    @Order(1)
    void aRemoteWriteIsAccepted() throws IOException {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("__name__", METRIC);
        labels.put("instance", "floci");
        labels.put("job", "nightly");

        given().header("Authorization", APS)
                .header("Content-Encoding", "snappy")
                .header("X-Prometheus-Remote-Write-Version", "0.1.0")
                .contentType("application/x-protobuf")
                .body(Snappy.compress(writeRequest(labels, 42, SAMPLE_MILLIS)))
                .when().post("/workspaces/" + workspace + "/api/v1/remote_write")
                .then().statusCode(200);
    }

    @Test
    @Order(2)
    void theSampleCanBeQueriedByGetAndByPost() {
        String time = Double.toString(SAMPLE_MILLIS / 1000.0);
        given().header("Authorization", APS)
                .queryParam("query", METRIC + "{job=\"nightly\"}")
                .queryParam("time", time)
                .when().get("/workspaces/" + workspace + "/api/v1/query")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.result", hasSize(1))
                .body("data.result[0].metric.instance", equalTo("floci"))
                .body("data.result[0].value[1]", equalTo("42"));
        given().header("Authorization", APS)
                .formParam("query", "sum(" + METRIC + ")")
                .formParam("time", time)
                .when().post("/workspaces/" + workspace + "/api/v1/query")
                .then().statusCode(200)
                .body("data.result[0].value[1]", equalTo("42"));
    }

    @Test
    @Order(3)
    void theSeriesAndItsLabelsAreListed() {
        long start = SAMPLE_MILLIS / 1000 - 60;
        long end = SAMPLE_MILLIS / 1000 + 60;
        given().header("Authorization", APS)
                .queryParam("match[]", METRIC)
                .queryParam("start", start).queryParam("end", end)
                .when().get("/workspaces/" + workspace + "/api/v1/series")
                .then().statusCode(200)
                .body("data", hasSize(1))
                .body("data[0].job", equalTo("nightly"));
        given().header("Authorization", APS)
                .queryParam("start", start).queryParam("end", end)
                .when().get("/workspaces/" + workspace + "/api/v1/labels")
                .then().statusCode(200)
                .body("data", hasItems("__name__", "instance", "job"));
        given().header("Authorization", APS)
                .queryParam("start", start).queryParam("end", end)
                .when().get("/workspaces/" + workspace + "/api/v1/label/job/values")
                .then().statusCode(200)
                .body("data", hasItem("nightly"));
    }

    @Test
    @Order(4)
    void anotherWorkspaceSeesNoneOfIt() {
        given().header("Authorization", APS)
                .queryParam("query", METRIC)
                .queryParam("time", Double.toString(SAMPLE_MILLIS / 1000.0))
                .when().get("/workspaces/" + otherWorkspace + "/api/v1/query")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.result", empty());
    }

    @Test
    @Order(5)
    void aWorkspaceWithoutRulesListsNone() {
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspace + "/api/v1/rules")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.groups", empty());
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspace + "/api/v1/alerts")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.alerts", empty());
    }

    @Test
    @Order(6)
    void aRuleGroupCortexRefusesIsRefusedWithItsReason() {
        given().header("Authorization", APS).contentType("application/json")
                .body(namespace("refused", "groups:\n  - name: g\n    rules:\n      - record: bad name\n"
                        + "        expr: up\n"))
                .when().post("/workspaces/" + workspace + "/rulegroupsnamespaces")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ValidationException"))
                .body("message", containsString("invalid recording rule name"));
    }

    @Test
    @Order(7)
    void aRuleGroupCortexTakesIsActiveAsTheWorkspaceConfigurationSetsIt() {
        given().header("Authorization", APS).contentType("application/json")
                .body("{\"ruleQueryOffsetInSeconds\": 0, \"retentionPeriodInDays\": 30}")
                .when().patch("/workspaces/" + workspace + "/configuration")
                .then().statusCode(202);
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspace + "/configuration")
                .then().statusCode(200)
                .body("workspaceConfiguration.ruleQueryOffsetInSeconds", equalTo(0))
                .body("workspaceConfiguration.retentionPeriodInDays", equalTo(30));
        given().header("Authorization", APS).contentType("application/json")
                .body(namespace("records", "groups:\n  - name: records\n    rules:\n"
                        + "      - record: floci_amp_nightly:sum\n        expr: sum(" + METRIC + ")\n"
                        + "      - alert: " + ALERT + "\n        expr: vector(1)\n"))
                .when().post("/workspaces/" + workspace + "/rulegroupsnamespaces")
                .then().statusCode(202)
                .body("status.statusCode", equalTo("ACTIVE"));
    }

    @Test
    @Order(8)
    void anAlertManagerDefinitionIsCheckedByCortexAfterFlociPointsItsReceiverAtSns() {
        String definition = """
                alertmanager_config: |
                  route:
                    receiver: %s
                  receivers:
                    - name: sns
                      sns_configs:
                        - topic_arn: arn:aws:sns:us-east-1:000000000000:amp-nightly-alerts
                          sigv4:
                            region: us-east-1
                """;
        given().header("Authorization", APS).contentType("application/json")
                .body("{\"data\": \"" + encoded(definition.formatted("nope")) + "\"}")
                .when().post("/workspaces/" + workspace + "/alertmanager/definition")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ValidationException"))
                .body("message", containsString("undefined receiver"));
        given().header("Authorization", APS).contentType("application/json")
                .body("{\"data\": \"" + encoded(definition.formatted("sns")) + "\"}")
                .when().post("/workspaces/" + workspace + "/alertmanager/definition")
                .then().statusCode(202)
                .body("status.statusCode", equalTo("ACTIVE"));
    }

    @Test
    @Order(9)
    void aQueryOverTheThresholdIsSentToTheQueryLoggingGroup() {
        String logGroup = "/aws/vendedlogs/amp-nightly-queries-" + workspace;
        given().header("Authorization", APS).contentType("application/json")
                .body("{\"destinations\": [{\"cloudWatchLogs\": {\"logGroupArn\": \"" + createLogGroup(logGroup)
                        + "\"}, \"filters\": {\"qspThreshold\": 0}}]}")
                .when().post("/workspaces/" + workspace + "/logging/query")
                .then().statusCode(202)
                .body("status.statusCode", equalTo("ACTIVE"));

        given().header("Authorization", APS)
                .header("User-Agent", "floci-amp-nightly")
                .header("X-Dashboard-Uid", "nightly-dashboard")
                .header("X-Panel-Id", "7")
                .queryParam("query", "count_over_time(" + METRIC + "[10m])")
                .queryParam("time", Double.toString(SAMPLE_MILLIS / 1000.0 + 60))
                .when().get("/workspaces/" + workspace + "/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1));

        // Floci reads Cortex's log as Cortex writes it, so the event follows the answer.
        await("the query's event").atMost(LOG_TIMEOUT).untilAsserted(() ->
                assertThat(logEvents(logGroup, workspace + "/queries"), hasItem(allOf(
                        containsString("\"component\":\"query-frontend\""),
                        containsString("\"queryType\":\"instant\""),
                        containsString("\"userAgent\":\"floci-amp-nightly\""),
                        containsString("\"dashboardUid\":\"nightly-dashboard\""),
                        containsString("\"panelId\":\"7\"")))));
    }

    @Test
    @Order(10)
    void aRuleThatFailsToEvaluateIsSentToTheLoggingGroup() {
        String logGroup = "/aws/vendedlogs/amp-nightly-" + workspace;
        given().header("Authorization", APS).contentType("application/json")
                .body("{\"logGroupArn\": \"" + createLogGroup(logGroup) + "\"}")
                .when().post("/workspaces/" + workspace + "/logging")
                .then().statusCode(202)
                .body("status.statusCode", equalTo("ACTIVE"));

        // Two series that the rule's label makes one: Cortex fails the group each time it evaluates it, every 30
        // seconds, the least AMP's rule evaluation interval quota allows, so the first comes within the log timeout.
        given().header("Authorization", APS).contentType("application/json")
                .body(namespace("failing", "groups:\n  - name: duplicates\n    interval: 30s\n    rules:\n"
                        + "      - record: floci_amp_nightly:duplicate\n"
                        + "        expr: label_replace(vector(1), \"a\", \"1\", \"\", \"\")"
                        + " or label_replace(vector(2), \"a\", \"2\", \"\", \"\")\n"
                        + "        labels:\n          a: same\n"))
                .when().post("/workspaces/" + workspace + "/rulegroupsnamespaces")
                .then().statusCode(202);

        await("the failed evaluation's event").atMost(LOG_TIMEOUT).untilAsserted(() ->
                assertThat(logEvents(logGroup, workspace), hasItem(allOf(
                        containsString("\"component\":\"ruler\""),
                        containsString("Evaluating rule failed, name=floci_amp_nightly:duplicate, group=duplicates,"
                                + " namespace=failing, err="),
                        containsString("\"level\":\"ERROR\"")))));
    }

    @Test
    @Order(11)
    void theRuleGroupsEvaluationsAndFailuresAndTheQuerySamplesAreSentToCloudWatch() {
        Map<String, String> group = Map.of("RuleGroup", "failing;duplicates", "Workspace", workspace);
        Map<String, String> own = Map.of("Workspace", workspace);
        Map<String, String> other = Map.of("Workspace", otherWorkspace);
        try (CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "000000000000",
                Region.US_EAST_1)) {
            // Floci started this Cortex, so what it counted since is sent with the first minute read.
            await("the workspace's AWS/Prometheus metrics").atMost(Duration.ofSeconds(150))
                    .pollInterval(Duration.ofSeconds(5)).untilAsserted(() -> {
                        vendedMetrics.publish(Instant.now());
                        assertThat(metrics(cloudWatch, "RuleEvaluations"), hasItem(group));
                        assertThat(metrics(cloudWatch, "RuleEvaluationFailures"), hasItem(group));
                        assertThat(metrics(cloudWatch, "QuerySamplesProcessed"), hasItem(own));
                    });
            assertThat(metrics(cloudWatch, "QuerySamplesProcessed"), not(hasItem(other)));
        }
    }

    @Test
    @Order(12)
    void theSampleOutlivesTheCortexContainerOnItsVolume() {
        assertTrue(lifecycleManager.volumeExists(
                ContainerStorageHelper.dockerName(config, CortexSidecarManager.DATA_VOLUME)));
        // As a restart stops it: Cortex closes what it holds before it exits.
        lifecycleManager.getDockerClient()
                .stopContainerCmd(ContainerStorageHelper.dockerName(config, CortexSidecarManager.CONTAINER_NAME))
                .withTimeout(30)
                .exec();

        // The next request finds the container stopped and starts another on the same volume.
        given().header("Authorization", APS)
                .queryParam("query", METRIC + "{job=\"nightly\"}")
                .queryParam("time", Double.toString(SAMPLE_MILLIS / 1000.0))
                .when().get("/workspaces/" + workspace + "/api/v1/query")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.result", hasSize(1))
                .body("data.result[0].value[1]", equalTo("42"));
    }

    private static String createLogGroup(String name) {
        LogsRequests.logs("CreateLogGroup", "{\"logGroupName\": \"" + name + "\"}").then().statusCode(200);
        return "arn:aws:logs:us-east-1:000000000000:log-group:" + name + ":*";
    }

    /** The messages of the events in {@code logStream}; a stream that does not exist yet fails the assertion. */
    private static List<String> logEvents(String logGroup, String logStream) {
        return LogsRequests.logs("GetLogEvents", "{\"logGroupName\": \"" + logGroup + "\", \"logStreamName\": \""
                + logStream + "\", \"startFromHead\": true}")
                .then().statusCode(200)
                .extract().path("events.message");
    }

    /** The dimensions of each {@code AWS/Prometheus} metric named {@code name}, as ListMetrics gives them. */
    private static List<Map<String, String>> metrics(CloudWatchClient cloudWatch, String name) {
        return cloudWatch.listMetrics(request -> request.namespace(ApsCloudWatchMetrics.NAMESPACE).metricName(name))
                .metrics().stream()
                .map(Metric::dimensions)
                .map(dimensions -> dimensions.stream().collect(Collectors.toMap(Dimension::name, Dimension::value)))
                .toList();
    }

    private static String namespace(String name, String rules) {
        return "{\"name\": \"" + name + "\", \"data\": \"" + encoded(rules) + "\"}";
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String createWorkspace(String alias) {
        return ApsSignedRequests.createWorkspace(APS, "{\"alias\":\"" + alias + "\"}");
    }

    /**
     * A remote write {@code WriteRequest} holding one series with one sample, in Prometheus's
     * protobuf encoding: {@code timeseries} (1) holds {@code labels} (1), each a {@code name} (1)
     * and {@code value} (2), and {@code samples} (2), each a {@code value} (1, double) and a
     * {@code timestamp} (2, milliseconds). Labels go in name order, as the protocol requires.
     */
    private static byte[] writeRequest(Map<String, String> labels, double value, long timestampMillis)
            throws IOException {
        ByteArrayOutputStream series = new ByteArrayOutputStream();
        CodedOutputStream seriesOut = CodedOutputStream.newInstance(series);
        for (Map.Entry<String, String> label : labels.entrySet()) {
            seriesOut.writeByteArray(1, message(out -> {
                out.writeString(1, label.getKey());
                out.writeString(2, label.getValue());
            }));
        }
        seriesOut.writeByteArray(2, message(out -> {
            out.writeDouble(1, value);
            out.writeInt64(2, timestampMillis);
        }));
        seriesOut.flush();
        byte[] timeSeries = series.toByteArray();
        return message(out -> out.writeByteArray(1, timeSeries));
    }

    // Catches: the request size quota held only for a remote write, or a flag Cortex does not take, which the
    // flag list's own test cannot tell from one it does.
    @Test
    @Order(13)
    void aQueryOrARemoteWriteOverTheRequestSizeQuotaIsRefusedByCortex() throws IOException {
        given().header("Authorization", APS)
                .formParam("query", "sum(" + METRIC + ")" + " ".repeat(OVER_REQUEST_SIZE))
                .when().post("/workspaces/" + workspace + "/api/v1/query")
                .then().statusCode(413)
                .body(containsString("http: request body too large"));

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("__name__", METRIC);
        labels.put("padding", "a".repeat(OVER_REQUEST_SIZE));
        given().header("Authorization", APS)
                .header("Content-Encoding", "snappy")
                .header("X-Prometheus-Remote-Write-Version", "0.1.0")
                .contentType("application/x-protobuf")
                .body(Snappy.compress(writeRequest(labels, 1, System.currentTimeMillis())))
                .when().post("/workspaces/" + workspace + "/api/v1/remote_write")
                .then().statusCode(400)
                .body(containsString("received message larger than max"));
    }

    // Catches: a workspace whose key AMP cannot use still storing what is written to it or giving its samples; its
    // samples not back once the key is enabled again; or back after AMP's grant on the key is revoked, which the AMP
    // user guide says loses the workspace's data for good.
    @Test
    @Order(14)
    void aWorkspaceGivesNoSamplesWhileItsKeyIsDisabledThenItsOwnAgainUntilAmpsGrantIsRevoked() throws IOException {
        String key = kms.createKey("AMP nightly key", "us-east-1").getArn();
        String encrypted = null;
        try {
            encrypted = ApsSignedRequests.createWorkspace(APS,
                    "{\"alias\":\"cortex-nightly-key\",\"kmsKeyArn\":\"" + key + "\"}");
            write(encrypted, 7, SAMPLE_MILLIS);
            assertEquals(List.of("7"), keyedValues(encrypted, SAMPLE_MILLIS));

            kms.disableKey(key, "us-east-1");
            write(encrypted, 8, SAMPLE_MILLIS + 1000);
            assertEquals(List.of(), keyedValues(encrypted, SAMPLE_MILLIS + 1000));

            // What was written while the key was disabled was never stored.
            kms.enableKey(key, "us-east-1");
            assertEquals(List.of("7"), keyedValues(encrypted, SAMPLE_MILLIS + 1000));

            for (KmsGrant grant : kms.findKeyGrants(key)) {
                kms.revokeGrant(key, grant.getGrantId(), "us-east-1");
            }
            write(encrypted, 9, SAMPLE_MILLIS + 2000);
            assertEquals(List.of(), keyedValues(encrypted, SAMPLE_MILLIS + 2000));
        } finally {
            if (encrypted != null) {
                ApsSignedRequests.deleteWorkspace(APS, encrypted);
            }
            kms.scheduleKeyDeletion(key, 7, "us-east-1");
        }
    }

    /** Writes one sample of the keyed series to {@code workspaceId}, which a workspace answers 200 to either way. */
    private static void write(String workspaceId, double value, long timestampMillis) throws IOException {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("__name__", METRIC);
        labels.put("job", "nightly-key");
        given().header("Authorization", APS)
                .header("Content-Encoding", "snappy")
                .header("X-Prometheus-Remote-Write-Version", "0.1.0")
                .contentType("application/x-protobuf")
                .body(Snappy.compress(writeRequest(labels, value, timestampMillis)))
                .when().post("/workspaces/" + workspaceId + "/api/v1/remote_write")
                .then().statusCode(200);
    }

    /** The keyed series' values an instant query of {@code workspaceId} at {@code timeMillis} gives. */
    private static List<String> keyedValues(String workspaceId, long timeMillis) {
        return given().header("Authorization", APS)
                .queryParam("query", METRIC + "{job=\"nightly-key\"}")
                .queryParam("time", Double.toString(timeMillis / 1000.0))
                .when().get("/workspaces/" + workspaceId + "/api/v1/query")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .extract().path("data.result.collect { it.value[1] }");
    }

    @FunctionalInterface
    private interface Fields {
        void write(CodedOutputStream out) throws IOException;
    }

    private static byte[] message(Fields fields) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        fields.write(out);
        out.flush();
        return bytes.toByteArray();
    }
}
