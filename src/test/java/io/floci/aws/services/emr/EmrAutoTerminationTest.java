package io.floci.aws.services.emr;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emr.model.EmrCluster;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.emr.EmrServiceFixture.ACCOUNT;
import static io.floci.aws.services.emr.EmrServiceFixture.NOTEBOOK_APPS;
import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static io.floci.aws.services.emr.EmrServiceFixture.notebookExecution;
import static io.floci.aws.services.emr.EmrServiceFixture.step;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cluster's AutoTerminationPolicy ends it once it has been idle for the policy's idle timeout: what keeps it busy,
 * when its idle time counts from, and the releases that have no auto-termination.
 */
class EmrAutoTerminationTest {

    private static final String ONE_MINUTE = "{\"IdleTimeout\":60}";

    @Test
    void anIdleClusterEndsOnceIdleForItsIdleTimeoutEvenWhenTerminationProtected() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrCluster spec = cluster("idle", true);
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        spec.setTerminationProtected(true);
        String id = fixture.service.runJobFlow(spec, REGION).getId();
        Instant ready = fixture.service.describeCluster(id).getReadyDateTime();

        fixture.pass(Duration.ofSeconds(59));
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.pass(Duration.ofSeconds(1));

        EmrCluster ended = fixture.service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        assertEquals("USER_REQUEST", ended.getStateChangeReasonCode());
        assertEquals("The cluster was idle for its auto-termination policy's idle timeout.",
                ended.getStateChangeMessage());
        assertEquals(ready.plusSeconds(60), ended.getEndDateTime());
        assertEquals(List.of("STARTING", "WAITING", "TERMINATED"), fixture.states());
        JsonNode terminated = fixture.published.getLast().path("detail");
        assertEquals("INFO", terminated.path("severity").asString());
        assertEquals("{\"code\":\"USER_REQUEST\",\"message\":\"The cluster was idle for its auto-termination"
                + " policy's idle timeout.\"}", terminated.path("stateChangeReason").asString());
    }

    @Test
    void stepsKeepItBusyAndItsIdleTimeCountsFromTheLastStepsEnd() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 30, 0);
        EmrCluster spec = cluster("steps", true, step("first"));
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        String id = fixture.service.runJobFlow(spec, REGION).getId();

        fixture.pass(Duration.ofSeconds(89));
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.service.addJobFlowSteps(id, List.of(step("second")));
        fixture.pass(Duration.ofSeconds(89));
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.pass(Duration.ofSeconds(1));

        EmrCluster ended = fixture.service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        // The second step ran from 89 to 119 seconds, and the cluster was idle for 60 more.
        assertEquals(ended.getSteps().get(1).getEndDateTime().plusSeconds(60), ended.getEndDateTime());
    }

    @Test
    void eachPutCountsTheIdleTimeAgainAndARemoveKeepsTheClusterUp() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String id = fixture.service.runJobFlow(cluster("later", true), REGION).getId();
        fixture.pass(Duration.ofHours(2));

        fixture.service.putAutoTerminationPolicy(id, json("{\"IdleTimeout\":120}"));
        Instant first = fixture.service.describeCluster(id).getAutoTerminationSince();
        fixture.pass(Duration.ofSeconds(100));
        fixture.service.putAutoTerminationPolicy(id, json(ONE_MINUTE));
        Instant second = fixture.service.describeCluster(id).getAutoTerminationSince();
        fixture.pass(Duration.ofSeconds(59));
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.pass(Duration.ofSeconds(1));
        assertTrue(second.isAfter(first.plusSeconds(99)), first + " " + second);
        assertEquals(second.plusSeconds(60), fixture.service.describeCluster(id).getEndDateTime());

        String kept = fixture.service.runJobFlow(cluster("kept", true), REGION).getId();
        fixture.service.putAutoTerminationPolicy(kept, json(ONE_MINUTE));
        fixture.pass(Duration.ofSeconds(30));
        fixture.service.removeAutoTerminationPolicy(kept);
        fixture.pass(Duration.ofHours(1));
        assertEquals("WAITING", fixture.service.describeCluster(kept).getState());
        assertNull(fixture.service.describeCluster(kept).getAutoTerminationSince());
    }

    @Test
    void aPolicyWithNoIdleTimeoutWaitsTheDefaultHour() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String id = fixture.service.runJobFlow(cluster("default", true), REGION).getId();

        fixture.service.putAutoTerminationPolicy(id, null);
        fixture.pass(Duration.ofSeconds(3599));
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.pass(Duration.ofSeconds(1));

        assertEquals("{}", fixture.service.getAutoTerminationPolicy(id));
        assertEquals("TERMINATED", fixture.service.describeCluster(id).getState());
    }

    /**
     * A cluster stored before its Region was has auto-termination as its release has it in the Region it is found in,
     * for its idle timeout as for its metrics.
     */
    @Test
    void aClusterStoredWithoutItsRegionAutoTerminatesAsTheRegionItIsFoundInHasIt() {
        EmrCluster cluster = cluster("regionless", true);
        cluster.setState("WAITING");
        cluster.setReleaseLabel("emr-6.5.0");
        cluster.setAutoTerminationPolicy("{\"IdleTimeout\":3600}");
        Instant ready = Instant.parse("2026-12-06T17:00:00Z");
        cluster.setReadyDateTime(ready);
        EmrClusterLifecycle lifecycle = new EmrClusterLifecycle(0, 0, 0, null, null, null, ended -> null);

        assertTrue(EmrClusterLifecycle.endsWhenIdle(cluster, REGION));
        assertEquals(ready.plusSeconds(3600), lifecycle.nextChange(cluster, REGION));
        // "In the following AWS Regions, Amazon EMR auto-termination is available with Amazon EMR 6.14.0 and higher".
        assertFalse(EmrClusterLifecycle.endsWhenIdle(cluster, "ap-southeast-4"));
        assertNull(lifecycle.nextChange(cluster, "ap-southeast-4"));
    }

    @Test
    void aReleaseWithoutAutoTerminationKeepsItsPolicyAndTheClusterUp() {
        assertFalse(EmrClusterLifecycle.autoTerminates("emr-4.10.0", REGION));
        assertFalse(EmrClusterLifecycle.autoTerminates("emr-5.29.0", REGION));
        assertTrue(EmrClusterLifecycle.autoTerminates("emr-5.30.0", REGION));
        // A cluster kept before its Region was stored.
        assertTrue(EmrClusterLifecycle.autoTerminates("emr-6.1.0", null));
        assertFalse(EmrClusterLifecycle.autoTerminates("emr-6.0.0", REGION));
        assertTrue(EmrClusterLifecycle.autoTerminates("emr-6.1.0", REGION));
        assertTrue(EmrClusterLifecycle.autoTerminates("emr-7.5.0", REGION));
        assertTrue(EmrClusterLifecycle.autoTerminates("emr-spark-8.1.0", REGION));
        assertFalse(EmrClusterLifecycle.autoTerminates("emr-6.13.0", "ap-southeast-4"));
        assertTrue(EmrClusterLifecycle.autoTerminates("emr-6.14.0", "ap-southeast-4"));
        assertFalse(EmrClusterLifecycle.autoTerminates("emr-5.36.0", "mx-central-1"));

        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrCluster spec = cluster("old", true);
        spec.setReleaseLabel("emr-5.29.0");
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        String id = fixture.service.runJobFlow(spec, REGION).getId();
        fixture.pass(Duration.ofHours(1));

        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        assertEquals(ONE_MINUTE, fixture.service.getAutoTerminationPolicy(id));
    }

    @Test
    void aNotebookExecutionKeepsItsClusterBusyUntilItFinishesOrStops() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrNotebookExecutionService executions = new EmrNotebookExecutionService(
                AccountAwareStorageBackend.inMemory(ACCOUNT), fixture.service, new RegionResolver(REGION, ACCOUNT),
                fixture.clock, Duration.ofMinutes(2));
        String finishing = notebookCluster(fixture);
        Instant started = executions.start(notebookExecution(finishing)).getStartTime();

        fixture.pass(Duration.ofSeconds(179));
        assertEquals("WAITING", fixture.service.describeCluster(finishing).getState());
        fixture.pass(Duration.ofSeconds(1));
        // It finished after its two minutes, and the cluster ended after one more.
        assertEquals(started.plusSeconds(180), fixture.service.describeCluster(finishing).getEndDateTime());

        String stopped = notebookCluster(fixture);
        String executionId = executions.start(notebookExecution(stopped)).getId();
        fixture.pass(Duration.ofSeconds(30));
        executions.stop(executionId);
        Instant stop = executions.describe(executionId).getEndTime();
        fixture.pass(Duration.ofSeconds(60));

        assertEquals(stop.plusSeconds(60), fixture.service.describeCluster(stopped).getEndDateTime());
        assertEquals(Map.of(), fixture.service.describeCluster(stopped).getWorkUntil());
    }

    @Test
    void aSessionKeepsItsClusterBusyUntilItEnds() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String idling = sessionCluster(fixture);
        Instant started = fixture.service.startSession(idling, sessionRequest()).getCreatedAt();

        fixture.pass(Duration.ofSeconds(179));
        assertEquals("WAITING", fixture.service.describeCluster(idling).getState());
        fixture.pass(Duration.ofSeconds(1));
        // The session ended once idle for its two minutes, and the cluster after one more.
        assertEquals(started.plusSeconds(180), fixture.service.describeCluster(idling).getEndDateTime());

        String terminated = sessionCluster(fixture);
        String sessionId = fixture.service.startSession(terminated, sessionRequest()).getId();
        fixture.pass(Duration.ofSeconds(30));
        Instant ended = fixture.service.terminateSession(terminated, sessionId).getEndedAt();
        fixture.pass(Duration.ofSeconds(60));

        assertEquals(ended.plusSeconds(60), fixture.service.describeCluster(terminated).getEndDateTime());
    }

    @Test
    void aRestartedServiceStillEndsAnIdleCluster() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrCluster spec = cluster("restarted", true);
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        String id = fixture.service.runJobFlow(spec, REGION).getId();
        Instant ready = fixture.service.describeCluster(id).getReadyDateTime();
        fixture.pass(Duration.ofSeconds(30));

        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ofSeconds(29));
        assertEquals("WAITING", restarted.service.describeCluster(id).getState());
        restarted.pass(Duration.ofSeconds(1));

        assertEquals(ready.plusSeconds(60), restarted.service.describeCluster(id).getEndDateTime());
    }

    @Test
    void anOutOfRangeIdleTimeoutAFractionAndAnUnknownClusterAreRefused() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String id = fixture.service.runJobFlow(cluster("refused", true), REGION).getId();

        AwsException tooShort = assertThrows(AwsException.class,
                () -> fixture.service.putAutoTerminationPolicy(id, json("{\"IdleTimeout\":10}")));
        AwsException tooLong = assertThrows(AwsException.class,
                () -> fixture.service.putAutoTerminationPolicy(id, json("{\"IdleTimeout\":604801}")));

        for (AwsException refused : List.of(tooShort, tooLong)) {
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("Auto-termination policy IdleTimeout must be within a minimum of 60 seconds, and a maximum"
                    + " of 604800 seconds.", refused.getMessage());
        }
        // IdleTimeout is a Long member, so a fraction is the wrong JSON type for it.
        AwsException fraction = assertThrows(AwsException.class,
                () -> fixture.service.putAutoTerminationPolicy(id, json("{\"IdleTimeout\":60.9}")));
        assertEquals("SerializationException", fraction.getErrorCode());
        assertEquals("IdleTimeout must be an integer", fraction.getMessage());
        assertNull(fixture.service.getAutoTerminationPolicy(id));
        // A policy kept before a fraction was refused counts it rounded up.
        assertEquals(61L, EmrClusterLifecycle.idleTimeoutSeconds("{\"IdleTimeout\":60.1}"));
        String unknown = "j-ZZZZZZZZZZZZZ";
        List<Executable> calls = List.of(
                () -> fixture.service.getAutoTerminationPolicy(unknown),
                () -> fixture.service.putAutoTerminationPolicy(unknown, json("{\"IdleTimeout\":600}")),
                () -> fixture.service.removeAutoTerminationPolicy(unknown));
        for (Executable call : calls) {
            AwsException refused = assertThrows(AwsException.class, call);
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("Cluster id 'j-ZZZZZZZZZZZZZ' is not valid.", refused.getMessage());
        }
    }

    private static String notebookCluster(EmrServiceFixture fixture) {
        EmrCluster spec = cluster("notebooks", true);
        spec.setReleaseLabel("emr-6.15.0");
        spec.setApplications(NOTEBOOK_APPS);
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        return fixture.service.runJobFlow(spec, REGION).getId();
    }

    private static String sessionCluster(EmrServiceFixture fixture) {
        EmrCluster spec = cluster("sessions", true);
        spec.setReleaseLabel("emr-spark-8.1.0");
        spec.setApplications("[{\"Name\":\"Spark\"}]");
        spec.setSessionEnabled(true);
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        return fixture.service.runJobFlow(spec, REGION).getId();
    }

    private static EmrSessions.Request sessionRequest() {
        return new EmrSessions.Request("notebook", null, null, null, 2L, null, Map.of());
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
