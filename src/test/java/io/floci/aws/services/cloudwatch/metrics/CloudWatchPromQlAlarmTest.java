package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmHistoryItem;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.CompositeAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.sns.SnsService;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** A PromQL alarm as PutMetricAlarm, DescribeAlarms, DescribeAlarmContributors and its evaluations see it. */
class CloudWatchPromQlAlarmTest {

    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:alarms";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** Within the 30 days DescribeAlarmHistory keeps, on a whole second. */
    private static final long T0 = Instant.now().truncatedTo(ChronoUnit.SECONDS).toEpochMilli();

    private SnsService sns;
    private CloudWatchMetricsService service;
    private CloudWatchMetricsJsonHandler json;
    private CloudWatchMetricsQueryHandler query;

    @BeforeEach
    void setUp() {
        sns = mock(SnsService.class);
        RegionResolver regions = new RegionResolver(REGION, "000000000000");
        service = new CloudWatchMetricsService(new InMemoryStorage<>(), new InMemoryStorage<>(), regions,
                new AlarmSnsNotifier(sns, MAPPER));
        json = new CloudWatchMetricsJsonHandler(service, new CloudWatchDashboardsService(new InMemoryStorage<>(),
                regions), new CloudWatchMetricStreamsService(new InMemoryStorage<>(), regions), MAPPER,
                        null, null, null, null, null);
        query = new CloudWatchMetricsQueryHandler(service, null, null, null, null, null, null, null);
    }

    @Test
    void aNewPromQlAlarmIsInOkAndDescribedAsAwsAnswersIt() {
        json.handle("PutMetricAlarm", promQlRequest("promql", 30), REGION);

        JsonNode alarm = ((JsonNode) json.handle("DescribeAlarms", MAPPER.createObjectNode()
                .set("AlarmNames", MAPPER.createArrayNode().add("promql")), REGION).getEntity())
                .path("MetricAlarms").get(0);

        assertEquals("up > 1", alarm.path("EvaluationCriteria").path("PromQLCriteria").path("Query").asString());
        assertEquals(1, alarm.path("EvaluationCriteria").path("PromQLCriteria").size());
        assertEquals(30, alarm.path("EvaluationInterval").asInt());
        assertEquals("OK", alarm.path("StateValue").asString());
        assertEquals("No time series evaluated to ALARM", alarm.path("StateReason").asString());
        assertEquals(alarm.path("StateUpdatedTimestamp"), alarm.path("StateTransitionedTimestamp"));
        for (String absent : List.of("Dimensions", "EvaluationPeriods", "Threshold", "Period", "MetricName",
                "ComparisonOperator", "TreatMissingData", "EvaluationState", "StateReasonData")) {
            assertFalse(alarm.has(absent), absent);
        }
    }

    @Test
    void theQueryProtocolTakesAndEchoesTheCriteriaFlattened() {
        MultivaluedMap<String, String> put = new MultivaluedHashMap<>();
        put.putSingle("AlarmName", "promql");
        put.putSingle("EvaluationCriteria.PromQLCriteria.Query", "up > 1");
        put.putSingle("EvaluationCriteria.PromQLCriteria.PendingPeriod", "60");
        put.putSingle("EvaluationInterval", "60");
        query.handle("PutMetricAlarm", put, REGION);

        MultivaluedMap<String, String> describe = new MultivaluedHashMap<>();
        describe.putSingle("AlarmNames.member.1", "promql");
        String xml = (String) query.handle("DescribeAlarms", describe, REGION).getEntity();

        assertTrue(xml.contains("<EvaluationCriteria><PromQLCriteria><Query>up &gt; 1</Query>"
                + "<PendingPeriod>60</PendingPeriod></PromQLCriteria></EvaluationCriteria>"
                + "<EvaluationInterval>60</EvaluationInterval></member>"), xml);
        assertFalse(xml.contains("<Threshold>"), xml);
        assertFalse(xml.contains("<EvaluationPeriods>"), xml);
        assertFalse(xml.contains("<Dimensions>"), xml);
    }

    @Test
    void theMembersOfAMetricAlarmAreRefusedByTheirNamesInTheModelsOrder() {
        ObjectNode request = promQlRequest("promql", 60).put("Threshold", 1).put("MetricName", "Requests")
                .put("Namespace", "MyApp").put("ComparisonOperator", "GreaterThanThreshold").put("Period", 60);
        request.putArray("Dimensions").addObject().put("Name", "host").put("Value", "a");

        AwsException refused = assertThrows(AwsException.class, () -> json.handle("PutMetricAlarm", request, REGION));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("Unnecessary parameters provided for Alarm configured on PromQL Criteria: [metricName, "
                + "namespace, dimensions, period, threshold, comparisonOperator]", refused.getMessage());
        assertTrue(service.describeAlarms(List.of("promql"), null, REGION).isEmpty());
    }

    @Test
    void criteriaNeedAnInterval() {
        ObjectNode request = promQlRequest("promql", 60);
        request.remove("EvaluationInterval");

        AwsException refused = assertThrows(AwsException.class, () -> json.handle("PutMetricAlarm", request, REGION));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("EvaluationInterval is required when EvaluationCriteria is specified", refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 20, 30, 60, 120, 3600})
    void anIntervalOfTenTwentyThirtyOrAMultipleOfSixtyIsTaken(int interval) {
        json.handle("PutMetricAlarm", promQlRequest("promql", interval), REGION);

        assertEquals(interval, service.describeAlarms(List.of("promql"), null, REGION).getFirst()
                .getEvaluationInterval());
    }

    @Test
    void theModelsConstraintsOnTheCriteriaAreCheckedTogether() {
        AwsException refused = assertThrows(AwsException.class, () -> service.putMetricAlarm(alarm("promql"), REGION,
                new CloudWatchMetricsService.AlarmEvaluation(BigInteger.valueOf(5),
                        new CloudWatchMetricsService.PromQlCriteria("", BigInteger.valueOf(86401),
                                BigInteger.valueOf(-1)), Set.of())));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("4 validation errors detected: "
                + "Value '' at 'evaluationCriteria.promQLCriteria.query' failed to satisfy constraint: Member must "
                + "have length greater than or equal to 1; "
                + "Value '86401' at 'evaluationCriteria.promQLCriteria.pendingPeriod' failed to satisfy constraint: "
                + "Member must have value less than or equal to 86400; "
                + "Value '-1' at 'evaluationCriteria.promQLCriteria.recoveryPeriod' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0; "
                + "Value '5' at 'evaluationInterval' failed to satisfy constraint: Member must have value greater "
                + "than or equal to 10", refused.getMessage());
    }

    @Test
    void contributorsMoveTheAlarmNotifyAtContributorLevelAndAreRecordedInItsHistory() throws Exception {
        putPromQl("promql");

        List<AlarmContributor> inAlarm = service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0,
                run("a", "b"));

        assertEquals(2, inAlarm.size());
        MetricAlarm alarm = stored("promql");
        assertEquals("ALARM", alarm.getStateValue());
        assertEquals("2 time series evaluated to ALARM", alarm.getStateReason());
        assertEquals(T0, alarm.getLastEvaluatedAt());
        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        verify(sns, times(2)).publish(eq(TOPIC), isNull(), messages.capture(), eq("ALARM: \"promql\""), eq(REGION));
        JsonNode first = MAPPER.readTree(messages.getAllValues().getFirst());
        assertEquals("ALARM", first.path("NewStateValue").asString());
        assertEquals("OK", first.path("OldStateValue").asString());
        assertFalse(first.has("NewStateReason"), "PromQL notifications carry no state reason");
        assertFalse(first.has("Trigger"));
        assertEquals(inAlarm.getFirst().id(), first.path("AlarmContributorId").asString());
        assertEquals("a", first.path("AlarmContributorAttributes").path("host").asString());
        assertEquals(AlarmSnsNotifier.TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(T0)),
                first.path("StateChangeTime").asString());

        List<AlarmHistoryItem> history = service.describeAlarmHistory("promql", null, null, null, null, null, null,
                null, REGION).items();
        assertEquals(List.of("StateUpdate", "AlarmContributorStateUpdate", "AlarmContributorStateUpdate",
                "ConfigurationUpdate"), history.stream().map(AlarmHistoryItem::historyItemType).toList());
        List<AlarmHistoryItem> ofA = service.describeAlarmHistory("promql", inAlarm.getFirst().id(), null, null, null,
                null, null, null, null, REGION).items();
        assertEquals(1, ofA.size());
        assertEquals(Map.of("host", "a"), ofA.getFirst().alarmContributorAttributes());
        assertEquals("Contributor updated from OK to ALARM", ofA.getFirst().historySummary());
        assertEquals("{\"version\":\"1.0\",\"oldState\":{\"stateValue\":\"OK\"},\"newState\":{\"stateValue\":"
                + "\"ALARM\"}}", ofA.getFirst().historyData());

        service.applyPromQlRun("promql", REGION, revision("promql"), T0, T0 + 10_000, run("b"));

        assertEquals("1 time series evaluated to ALARM", stored("promql").getStateReason());
        verify(sns).publish(eq(TOPIC), isNull(), anyString(), eq("OK: \"promql\""), eq(REGION));

        service.applyPromQlRun("promql", REGION, revision("promql"), T0 + 10_000, T0 + 20_000, run());

        assertEquals("OK", stored("promql").getStateValue());
        assertEquals(PromQlAlarmContributors.NONE_IN_ALARM, stored("promql").getStateReason());
        assertTrue(service.describeAlarmContributors("promql", null, REGION).isEmpty());
    }

    @Test
    void aRunIsDroppedWhileAClientsSetAlarmStateHolds() {
        putPromQl("promql");
        String first = revision("promql");
        service.forceAlarmState("promql", "ALARM", "forced", null, REGION);

        assertNull(service.applyPromQlRun("promql", REGION, first, 0, Instant.now().toEpochMilli(), run()));
        assertEquals("ALARM", stored("promql").getStateValue());
    }

    @Test
    void aRunIsDroppedWhenAnotherWasAppliedOrTheAlarmWasStoredAgainSinceItsRead() {
        putPromQl("promql");
        String first = revision("promql");
        service.applyPromQlRun("promql", REGION, first, 0, T0, run());

        assertNull(service.applyPromQlRun("promql", REGION, first, 0, T0 + 10_000, run("a")), "another run applied");
        assertNull(service.applyPromQlRun("missing", REGION, first, 0, T0, run("a")));
        putPromQl("promql");
        assertNull(service.applyPromQlRun("promql", REGION, first, T0, T0 + 10_000, run("a")),
                "an update with the same criteria, made while the query ran");
        String updated = revision("promql");
        service.deleteAlarms(List.of("promql"), REGION);
        putPromQl("promql");
        assertNull(service.applyPromQlRun("promql", REGION, updated, 0, T0 + 10_000, run("a")),
                "the alarm deleted and created again while its first query ran");

        assertEquals("OK", stored("promql").getStateValue());
        assertEquals(0, stored("promql").getLastEvaluatedAt());
        assertTrue(stored("promql").getContributors().isEmpty());
    }

    @Test
    void anAlarmKeepsItsNewestContributorItemsWhenItsContributorsKeepChanging() {
        putPromQl("promql");
        String[] hosts = new String[100];
        for (int i = 0; i < hosts.length; i++) {
            hosts[i] = "h" + i;
        }
        long base = T0 - Duration.ofDays(1).toMillis();
        long previous = 0;
        int runs = 112;
        for (int i = 0; i < runs; i++) {
            long now = base + i * 10_000L;
            service.applyPromQlRun("promql", REGION, revision("promql"), previous, now, i % 2 == 0 ? run(hosts) : run());
            previous = now;
        }

        // 11,200 items written; the 11,001st took the alarm back to its newest 10,000, and 199 came after it.
        List<AlarmHistoryItem> oldest = service.describeAlarmHistory("promql", null, null,
                "AlarmContributorStateUpdate", null, null, 1, null, "TimestampAscending", REGION).items();
        assertEquals(base + 10 * 10_000L, oldest.getFirst().timestamp());
        int kept = 0;
        String token = null;
        do {
            PaginatedResult<AlarmHistoryItem> page = service.describeAlarmHistory("promql",
                    null, null, "AlarmContributorStateUpdate", null, null, 100, token, null, REGION);
            kept += page.items().size();
            token = page.nextToken();
        } while (token != null);
        assertEquals(CloudWatchMetricsService.MAX_CONTRIBUTOR_HISTORY + 199, kept);
    }

    @Test
    void aFailedRunIsAnEvaluationErrorThatKeepsTheStateAndAPartialOneIsPartialData() {
        putPromQl("promql");
        service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0, run("a"));

        service.applyPromQlRun("promql", REGION, revision("promql"), T0, T0 + 10_000,
                CloudWatchMetricsService.PromQlRun.failed("The query must return a result of vector type."));

        MetricAlarm failed = stored("promql");
        assertEquals("EVALUATION_ERROR", failed.getEvaluationState());
        assertEquals("ALARM", failed.getStateValue());
        assertEquals("The query must return a result of vector type.", failed.getStateReason());
        assertEquals(1, failed.getContributors().size());

        service.applyPromQlRun("promql", REGION, revision("promql"), T0 + 10_000, T0 + 20_000,
                new CloudWatchMetricsService.PromQlRun(returned("a"), true, null));

        assertEquals("PARTIAL_DATA", stored("promql").getEvaluationState());
        assertEquals("1 time series evaluated to ALARM", stored("promql").getStateReason());
        JsonNode described = ((JsonNode) json.handle("DescribeAlarms", MAPPER.createObjectNode(), REGION)
                .getEntity()).path("MetricAlarms").get(0);
        assertEquals("PARTIAL_DATA", described.path("EvaluationState").asString());
    }

    @Test
    void aFailureQuotingWhatXmlCannotCarryIsStoredCleaned() {
        putPromQl("promql");

        service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0,
                CloudWatchMetricsService.PromQlRun.failed("1:5: parse error: unexpected character: '\u0001'"));

        assertEquals("1:5: parse error: unexpected character: '\uFFFD'", stored("promql").getStateReason());
    }

    @Test
    void anAlarmsContributorCountIsForgottenWhenItIsDeletedOrFlociIsReset() {
        putPromQl("promql");
        putPromQl("other");
        service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0, run("a"));
        service.applyPromQlRun("other", REGION, revision("other"), 0, T0, run("a"));
        assertEquals(2, service.countedContributorHistories());

        service.deleteAlarms(List.of("promql"), REGION);
        assertEquals(1, service.countedContributorHistories());
        service.clear();
        assertEquals(0, service.countedContributorHistories());
    }

    @Test
    void anUpdateKeepsTheStateAndTheContributorsAndItsHistoryShowsNeither() {
        putPromQl("promql");
        service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0, run("a"));

        json.handle("PutMetricAlarm", promQlRequest("promql", 60).put("AlarmDescription", "updated"), REGION);

        MetricAlarm updated = stored("promql");
        assertEquals("ALARM", updated.getStateValue());
        assertEquals(1, updated.getContributors().size());
        AlarmHistoryItem update = service.describeAlarmHistory("promql", null, "ConfigurationUpdate", null, null, null,
                null, null, REGION).items().getFirst();
        assertFalse(update.historyData().contains("contributors"), update.historyData());
        assertFalse(update.historyData().contains("lastEvaluatedAt"), update.historyData());
        assertTrue(update.historyData().contains("\"evaluationCriteria\":{\"promQLCriteria\":{\"query\":\"up > 1\"}}"),
                update.historyData());
    }

    @Test
    void describeAlarmContributorsRefusesAsAwsAnswers() {
        MetricAlarm plain = alarm("plain");
        plain.setMetricName("Errors");
        service.putMetricAlarm(plain, REGION);
        CompositeAlarm composite = new CompositeAlarm();
        composite.setAlarmName("composite");
        composite.setAlarmRule("ALARM(plain)");
        service.putCompositeAlarm(composite, REGION);
        putPromQl("promql");

        AwsException missing = assertThrows(AwsException.class,
                () -> service.describeAlarmContributors("nope", null, REGION));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        assertEquals("No alarm for name nope was found", missing.getMessage());
        for (String name : List.of("plain", "composite")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.describeAlarmContributors(name, null, REGION));
            assertEquals("ValidationError", refused.getErrorCode());
            assertEquals("Alarm " + name + " is not a multi time series alarm", refused.getMessage());
        }
        AwsException token = assertThrows(AwsException.class,
                () -> service.describeAlarmContributors("promql", "sim2real-not-a-real-token-###", REGION));
        assertEquals("InvalidNextToken", token.getErrorCode());
        assertEquals("Invalid NextToken : sim2real-not-a-real-token-###", token.getMessage());
    }

    @Test
    void aMetricsInsightsAlarmThatGroupsItsSeriesIsAMultiTimeSeriesAlarm() {
        MetricAlarm insights = alarm("insights");
        insights.setMetrics(List.of(new AlarmMetricDataQuery("q1", "SELECT AVG(Latency) FROM SCHEMA(\"App\", Host) "
                + "GROUP BY Host ORDER BY AVG() DESC LIMIT 10", null, true, 60, null, null)));
        service.putMetricAlarm(insights, REGION);

        assertTrue(service.describeAlarmContributors("insights", null, REGION).isEmpty());
    }

    @Test
    void contributorHistoryNeedsTheAlarmName() {
        AwsException refused = assertThrows(AwsException.class, () -> service.describeAlarmHistory(null,
                "1d502278dcd546a1", null, null, null, null, null, null, null, REGION));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("Alarm name must be provided to query history for alarm contributors.", refused.getMessage());
    }

    @Test
    void bothProtocolsWriteTheContributorsAndTheirHistory() {
        putPromQl("promql");
        String id = service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0, run("a")).getFirst().id();

        JsonNode contributors = (JsonNode) json.handle("DescribeAlarmContributors",
                MAPPER.createObjectNode().put("AlarmName", "promql"), REGION).getEntity();
        JsonNode contributor = contributors.path("AlarmContributors").get(0);
        assertEquals(1, contributors.path("AlarmContributors").size());
        assertEquals(id, contributor.path("ContributorId").asString());
        assertEquals(MAPPER.readTree("{\"host\":\"a\"}"), contributor.path("ContributorAttributes"));
        assertEquals("", contributor.path("StateReason").asString());
        assertEquals(T0 / 1000.0, contributor.path("StateTransitionedTimestamp").asDouble());
        JsonNode item = ((JsonNode) json.handle("DescribeAlarmHistory", MAPPER.createObjectNode()
                .put("AlarmName", "promql").put("AlarmContributorId", id), REGION).getEntity())
                .path("AlarmHistoryItems").get(0);
        assertEquals(id, item.path("AlarmContributorId").asString());
        assertEquals("a", item.path("AlarmContributorAttributes").path("host").asString());

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "promql");
        String xml = (String) query.handle("DescribeAlarmContributors", params, REGION).getEntity();
        assertTrue(xml.contains("<DescribeAlarmContributorsResult><AlarmContributors><member><ContributorId>" + id
                + "</ContributorId><ContributorAttributes><entry><key>host</key><value>a</value></entry>"
                + "</ContributorAttributes><StateReason></StateReason><StateTransitionedTimestamp>"
                + Instant.ofEpochMilli(T0) + "</StateTransitionedTimestamp></member></AlarmContributors>"), xml);
        params.putSingle("AlarmContributorId", id);
        String history = (String) query.handle("DescribeAlarmHistory", params, REGION).getEntity();
        assertTrue(history.contains("<AlarmContributorId>" + id + "</AlarmContributorId>"), history);
        assertTrue(history.contains("<AlarmContributorAttributes><entry><key>host</key><value>a</value></entry>"
                + "</AlarmContributorAttributes>"), history);
    }

    @Test
    void theQueryProtocolWritesALabelXmlCannotCarryCleaned() {
        putPromQl("promql");
        SortedMap<String, String> attributes = new TreeMap<>(Map.of("host", "a\u0001b"));
        service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0, new CloudWatchMetricsService.PromQlRun(
                Map.of(PromQlAlarmContributors.contributorId(attributes), attributes), false, null));

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "promql");
        String xml = (String) query.handle("DescribeAlarmContributors", params, REGION).getEntity();

        assertTrue(xml.contains("<value>a\uFFFDb</value>"), xml);
        assertEquals("a\u0001b", service.describeAlarmContributors("promql", null, REGION).getFirst().attributes()
                .get("host"), "only the XML is cleaned");
    }

    @Test
    void actionsDisabledSendNoContributorNotification() {
        MetricAlarm alarm = promQlAlarm("promql");
        alarm.setActionsEnabled(false);
        service.putMetricAlarm(alarm, REGION, promQlEvaluation());

        service.applyPromQlRun("promql", REGION, revision("promql"), 0, T0, run("a"));

        verify(sns, never()).publish(anyString(), isNull(), anyString(), anyString(), anyString());
    }

    private void putPromQl(String name) {
        service.putMetricAlarm(promQlAlarm(name), REGION, promQlEvaluation());
    }

    private static MetricAlarm promQlAlarm(String name) {
        MetricAlarm alarm = alarm(name);
        alarm.setAlarmActions(List.of(TOPIC));
        alarm.setOkActions(List.of(TOPIC));
        return alarm;
    }

    private static CloudWatchMetricsService.AlarmEvaluation promQlEvaluation() {
        return new CloudWatchMetricsService.AlarmEvaluation(BigInteger.valueOf(60),
                new CloudWatchMetricsService.PromQlCriteria("up > 1", null, null), Set.of());
    }

    private static MetricAlarm alarm(String name) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(name);
        alarm.setActionsEnabled(true);
        return alarm;
    }

    private String revision(String name) {
        return stored(name).getRevision();
    }

    private MetricAlarm stored(String name) {
        return service.describeAlarms(List.of(name), null, REGION).getFirst();
    }

    private static ObjectNode promQlRequest(String name, int interval) {
        ObjectNode request = MAPPER.createObjectNode().put("AlarmName", name).put("EvaluationInterval", interval);
        request.putObject("EvaluationCriteria").putObject("PromQLCriteria").put("Query", "up > 1");
        return request;
    }

    private static CloudWatchMetricsService.PromQlRun run(String... hosts) {
        return new CloudWatchMetricsService.PromQlRun(returned(hosts), false, null);
    }

    private static Map<String, SortedMap<String, String>> returned(String... hosts) {
        Map<String, SortedMap<String, String>> returned = new LinkedHashMap<>();
        for (String host : hosts) {
            SortedMap<String, String> attributes = new TreeMap<>(Map.of("host", host));
            returned.put(PromQlAlarmContributors.contributorId(attributes), attributes);
        }
        return returned;
    }
}
