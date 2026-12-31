package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CortexLogShipperTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "/aws/vendedlogs/amp";
    private static final String GROUP_ARN = "arn:aws:logs:eu-west-1:000000000000:log-group:" + GROUP + ":*";
    private static final String TS = "2026-12-19T21:23:17.580433312Z";

    // Lines as Cortex v1.22.0 logs them with CortexSidecarManager's flags, shortened to the fields read and a few
    // others.
    private static final String RULE_FAILED = "{\"caller\":\"group.go:544\",\"err\":\"vector contains metrics with the"
            + " same labelset after applying rule labels\","
            + "\"file\":\"/data/ruler/000000000000_ws-1/n%20s%2541%2Fx+y\",\"group\":\"g1\",\"index\":\"0\","
            + "\"level\":\"warn\",\"msg\":\"Evaluating rule failed\",\"name\":\"p:dup\","
            + "\"ts\":\"" + TS + "\",\"user\":\"000000000000_ws-1\"}";
    private static final String NOTIFY_FAILED = "{\"aggrGroup\":\"{}:{}\",\"component\":\"dispatcher\",\"err\":"
            + "\"hook/webhook[0]: notify retry canceled after 6 attempts: connection refused\",\"level\":\"error\","
            + "\"msg\":\"Notify for alerts failed\",\"num_alerts\":\"1\",\"ts\":\"" + TS + "\","
            + "\"user\":\"000000000000_ws-1\"}";
    private static final String NOTIFY_RETRY = "{\"attempts\":\"1\",\"component\":\"dispatcher\",\"err\":\"connection"
            + " refused\",\"integration\":\"webhook[0]\",\"level\":\"warn\",\"msg\":\"Notify attempt failed, will retry"
            + " later\",\"receiver\":\"hook\",\"ts\":\"" + TS + "\",\"user\":\"000000000000_ws-1\"}";
    private static final String BUCKET_INDEX = "{\"level\":\"warn\",\"msg\":\"bucket index not found\",\"ts\":\"" + TS
            + "\",\"user\":\"000000000000_ws-1\"}";

    private final ContainerLogStreamer streamer = mock(ContainerLogStreamer.class);
    private final ContainerLogSink sink = mock(ContainerLogSink.class);
    private ApsLoggingStore store;
    private CortexLogShipper shipper;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        store = new ApsLoggingStore(storageFactory);
        shipper = new CortexLogShipper(streamer, sink, store);
    }

    @Test
    void theShipperFollowsTheContainersLog() {
        shipper.follow("cortex-1");

        verify(streamer).observePolled(eq("cortex-1"), any());
    }

    @Test
    void aFailedRuleEvaluationIsTheRulersEventInAmpsShapeInTheWorkspacesStream() {
        logTo("ACTIVE");

        shipper.ship(RULE_FAILED);

        ContainerLogSink.Event event = sent("ws-1");
        assertEquals(Instant.parse(TS).toEpochMilli(), event.timestamp());
        assertEquals(json("{\"workspaceId\":\"ws-1\",\"message\":{\"log\":\"Evaluating rule failed, name=p:dup,"
                + " group=g1, namespace=n s%41/x+y, err=vector contains metrics with the same labelset after applying"
                + " rule labels\",\"level\":\"ERROR\",\"name\":\"p:dup\",\"group\":\"g1\","
                + "\"namespace\":\"n s%41/x+y\"},"
                + "\"component\":\"ruler\"}"), json(event.message()));
    }

    @Test
    void theDispatchersErrorsAndWarningsAreAlertmanagerEvents() {
        logTo("ACTIVE");

        shipper.ship(NOTIFY_FAILED);
        assertEquals(json("{\"workspaceId\":\"ws-1\",\"message\":{\"log\":\"Notify for alerts failed, hook/webhook[0]:"
                + " notify retry canceled after 6 attempts: connection refused\",\"level\":\"ERROR\"},"
                + "\"component\":\"alertmanager\"}"), json(sent("ws-1").message()));

        shipper.ship(NOTIFY_RETRY);
        ArgumentCaptor<List<ContainerLogSink.Event>> events = eventsCaptor();
        verify(sink, times(2)).putEvents(eq(ACCOUNT), eq(GROUP), eq("ws-1"), events.capture(),
                eq("eu-west-1"));
        assertEquals(json("{\"workspaceId\":\"ws-1\",\"message\":{\"log\":\"Notify attempt failed, will retry later,"
                + " connection refused\",\"level\":\"WARN\"},\"component\":\"alertmanager\"}"),
                json(events.getAllValues().get(1).getFirst().message()));
    }

    @Test
    void cortexsOtherLinesAreNoWorkspaceEvent() {
        logTo("ACTIVE");

        shipper.ship(BUCKET_INDEX);
        shipper.ship(NOTIFY_RETRY.replace("\"level\":\"warn\"", "\"level\":\"info\""));
        shipper.ship("2026/12/19 21:21:00 maxprocs: Leaving GOMAXPROCS=16: CPU quota undefined");
        shipper.ship("[1,2]");

        verifyNoInteractions(sink);
    }

    @Test
    void onlyAnActiveConfigurationOfTheTenantsOwnAccountAndWorkspaceSends() {
        shipper.ship(RULE_FAILED);
        logTo("CREATION_FAILED");
        shipper.ship(RULE_FAILED);
        logTo("UPDATE_FAILED");
        shipper.ship(RULE_FAILED);
        logTo("ACTIVE");
        shipper.ship(RULE_FAILED.replace("000000000000_ws-1", "111111111111_ws-1"));
        shipper.ship(RULE_FAILED.replace("000000000000_ws-1", "000000000000_ws-2"));
        shipper.ship(RULE_FAILED.replace("000000000000_ws-1", "000000000000"));

        verifyNoInteractions(sink);
    }

    @Test
    void anApiRangeQueryOverTheThresholdIsLoggedWithItsTimesInMilliseconds() {
        queryLogTo("ACTIVE", 4);

        shipper.ship(frontendQueryStats("/prometheus/api/v1/query_range", 5,
                "\"param_start\":\"1766170000\",\"param_end\":\"2025-12-19T20:00:00.5Z\",\"param_step\":\"1m\","));

        ContainerLogSink.Event event = sent("ws-1/queries");
        assertEquals(json("{\"workspaceId\":\"ws-1\",\"message\":{\"query\":\"sum(up)\",\"queryType\":\"range\","
                + "\"start\":\"1766170000000\",\"end\":\"1766174400500\",\"step\":\"60000\",\"samples\":\"5\","
                + "\"userAgent\":\"AWSPrometheusDPJavaClient/2.0.436.0\",\"dashboardUid\":\"dash-11\","
                + "\"panelId\":\"12\"},\"component\":\"query-frontend\"}"), json(event.message()));
    }

    @Test
    void anInstantQueryHasNoRangeAndAQueryAtTheThresholdIsNotLogged() {
        queryLogTo("ACTIVE", 4);

        shipper.ship(frontendQueryStats("/prometheus/api/v1/query", 4, "\"param_time\":\"1766178000\","));
        verifyNoInteractions(sink);

        shipper.ship(frontendQueryStats("/prometheus/api/v1/query", 5, "\"param_time\":\"1766178000\","));
        assertEquals(json("{\"workspaceId\":\"ws-1\",\"message\":{\"query\":\"sum(up)\",\"queryType\":\"instant\","
                + "\"samples\":\"5\",\"userAgent\":\"AWSPrometheusDPJavaClient/2.0.436.0\","
                + "\"dashboardUid\":\"dash-11\","
                + "\"panelId\":\"12\"},\"component\":\"query-frontend\"}"), json(sent("ws-1/queries").message()));
    }

    @Test
    void aRangeTimeCortexLoggedButFlociCannotReadIsGivenAsLogged() {
        queryLogTo("ACTIVE", 0);

        shipper.ship(frontendQueryStats("/prometheus/api/v1/query_range", 1,
                "\"param_start\":\"yesterday\",\"param_end\":\"1766170000\",\"param_step\":\"0x10\","));

        JsonNode message = json(sent("ws-1/queries").message()).path("message");
        assertEquals("yesterday", message.path("start").asString());
        assertEquals("0x10", message.path("step").asString());
    }

    @Test
    void theFrontendsOtherRequestsAreNoQueries() {
        queryLogTo("ACTIVE", 0);

        shipper.ship(frontendQueryStats("/prometheus/api/v1/labels", 9, ""));

        verifyNoInteractions(sink);
    }

    @Test
    void aRuleQueryCountsTheSamplesTheRulerFetched() {
        queryLogTo("ACTIVE", 0);

        shipper.ship("{\"component\":\"ruler\",\"fetched_samples_count\":10,\"level\":\"info\",\"msg\":\"query stats\","
                + "\"namespace\":\"/data/ruler/000000000000_ws-1/ns\",\"org_id\":\"000000000000_ws-1\",\"query\":"
                + "\"vector(1)\",\"rule\":\"ProbeFiring\",\"rule_group\":\"g1\",\"rule_kind\":\"alerting\",\"ts\":\""
                + TS + "\"}");

        assertEquals(json("{\"workspaceId\":\"ws-1\",\"message\":{\"query\":\"vector(1)\",\"name\":\"ProbeFiring\","
                + "\"kind\":\"alerting\",\"group\":\"g1\",\"namespace\":\"ns\",\"samples\":\"10\"},\"component\":"
                + "\"ruler\"}"), json(sent("ws-1/queries").message()));
    }

    @Test
    void aStreamThatIsNotThereYetIsCreatedAndTheEventSentAgain() {
        logTo("ACTIVE");
        doThrow(new AwsException("ResourceNotFoundException", "The specified log stream does not exist.", 400))
                .doNothing()
                .when(sink).putEvents(anyString(), anyString(), anyString(), anyList(), anyString());

        shipper.ship(RULE_FAILED);

        verify(sink).ensureStream(ACCOUNT, GROUP, "ws-1", "eu-west-1");
        verify(sink, times(2)).putEvents(eq(ACCOUNT), eq(GROUP), eq("ws-1"), anyList(),
                eq("eu-west-1"));
    }

    @Test
    void aLogGroupThatIsGoneTakesNothingAndTheShipperGoesOn() {
        logTo("ACTIVE");
        doThrow(new AwsException("ResourceNotFoundException", "The specified log group does not exist.", 400))
                .when(sink).putEvents(anyString(), anyString(), anyString(), anyList(), anyString());
        doNothing().when(sink).ensureStream(anyString(), anyString(), anyString(), anyString());

        shipper.ship(RULE_FAILED);
        shipper.ship(RULE_FAILED);

        verify(sink, times(4)).putEvents(anyString(), anyString(), anyString(), anyList(),
                anyString());
    }

    private void logTo(String status) {
        LoggingConfiguration configuration = new LoggingConfiguration();
        configuration.setWorkspaceId("ws-1");
        configuration.setLogGroupArn(GROUP_ARN);
        configuration.setStatus(status);
        store.logging().put("eu-west-1::ws-1", configuration);
    }

    private void queryLogTo(String status, long qspThreshold) {
        QueryLoggingConfiguration configuration = new QueryLoggingConfiguration();
        configuration.setWorkspaceId("ws-1");
        configuration.setLogGroupArn(GROUP_ARN);
        configuration.setQspThreshold(qspThreshold);
        configuration.setStatus(status);
        store.queryLogging().put("eu-west-1::ws-1", configuration);
    }

    private static String frontendQueryStats(String path, long samplesScanned, String params) {
        return "{\"X-Dashboard-Uid\":\"dash-11\",\"X-Panel-Id\":\"12\",\"component\":\"query-frontend\","
                + "\"fetched_samples_count\":0,\"level\":\"info\",\"method\":\"GET\",\"msg\":\"query stats\","
                + "\"org_id\":\"000000000000_ws-1\"," + params + "\"param_query\":\"sum(up)\","
                + "\"path\":\"" + path + "\","
                + "\"samples_scanned\":" + samplesScanned + ",\"status_code\":200,\"ts\":\"" + TS + "\","
                + "\"user_agent\":\"AWSPrometheusDPJavaClient/2.0.436.0\"}";
    }

    /** The one event sent to {@code logStream} of the configured log group, in its account and Region. */
    private ContainerLogSink.Event sent(String logStream) {
        ArgumentCaptor<List<ContainerLogSink.Event>> events = eventsCaptor();
        verify(sink).putEvents(eq(ACCOUNT), eq(GROUP), eq(logStream), events.capture(), eq("eu-west-1"));
        assertEquals(1, events.getValue().size());
        return events.getValue().getFirst();
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<ContainerLogSink.Event>> eventsCaptor() {
        return ArgumentCaptor.forClass(List.class);
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }
}
