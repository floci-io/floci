package io.floci.aws.services.emr;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static io.floci.aws.services.emr.EmrServiceFixture.step;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/** The clusters EMR reports CloudWatch metrics of, and what their primary nodes are asked for them. */
class EmrServiceMetricTargetsTest {

    private static final Instant FROM = Instant.parse("2026-12-06T15:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-06T15:05:00Z");

    /**
     * Running and waiting clusters are targets, each with whether Floci has work of it in hand: a step running, or
     * other work that has not ended, but not what a look at its primary node last found, which the node tells again.
     */
    @Test
    void theRunningAndWaitingClustersAreTargetsWithWhetherFlociHasWorkOfThemInHand() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 120, 0);
        EmrService service = fixture.service;
        String waiting = service.runJobFlow(cluster("waiting", true), REGION).getId();
        String running = service.runJobFlow(cluster("running", true, step("long")), REGION).getId();
        String notebook = service.runJobFlow(cluster("notebook", true), REGION).getId();
        String looked = service.runJobFlow(cluster("looked", true), REGION).getId();
        String ended = service.runJobFlow(cluster("ended", true), REGION).getId();
        Instant later = fixture.clock.instant().plus(Duration.ofMinutes(10));
        service.workUntil(notebook, "ex-1", later);
        service.workUntil(looked, "on-cluster", later);
        service.terminateJobFlows(List.of(ended));

        Map<String, Boolean> targets = service.metricTargets(true).stream()
                .collect(Collectors.toMap(target -> target.cluster().getId(), EmrService.MetricTarget::working));

        assertEquals(Map.of(waiting, false, running, true, notebook, true, looked, false), targets);
        // In use for auto-termination, what the look found counts too; and the notebook execution's kernel.
        Map<String, EmrService.MetricTarget> byId = service.metricTargets(true).stream()
                .collect(Collectors.toMap(target -> target.cluster().getId(), target -> target));
        assertEquals(List.of(false, true, true, true), List.of(byId.get(waiting).inUse(), byId.get(running).inUse(),
                byId.get(notebook).inUse(), byId.get(looked).inUse()));
        assertEquals(1, byId.get(notebook).notebookExecutions());
        assertEquals(0, byId.get(looked).notebookExecutions());
        // Brought up to date: the step has ended and the cluster waits.
        fixture.pass(Duration.ofMinutes(3));
        assertEquals(false, service.metricTargets(true).stream()
                .filter(target -> target.cluster().getId().equals(running)).findFirst().orElseThrow().working());
    }

    /**
     * Between five-minute publications only the clusters with one-minute metrics are targets: those whose
     * AutoTerminationPolicy their release has.
     */
    @Test
    void onlyClustersWithAutoTerminationAreTargetsForTheOneMinuteMetrics() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrCluster withPolicy = cluster("auto", true);
        withPolicy.setAutoTerminationPolicy("{\"IdleTimeout\":3600}");
        String auto = fixture.service.runJobFlow(withPolicy, REGION).getId();
        String plain = fixture.service.runJobFlow(cluster("plain", true), REGION).getId();
        EmrCluster old = cluster("old", true);
        old.setReleaseLabel("emr-6.0.0");
        old.setAutoTerminationPolicy("{\"IdleTimeout\":3600}");
        fixture.service.runJobFlow(old, REGION);

        assertEquals(List.of(auto), fixture.service.metricTargets(false).stream()
                .map(target -> target.cluster().getId()).toList());
        assertEquals(3, fixture.service.metricTargets(true).size());
        assertEquals(false, fixture.service.metricTargets(true).stream()
                .filter(target -> target.cluster().getId().equals(plain)).findFirst().orElseThrow().inUse());
    }

    /**
     * Those managed scaling resizes are targets between five-minute publications too, as their capacity and usage
     * metrics are published each minute; not those with a policy their release does not have.
     */
    @Test
    void clustersManagedScalingResizesAreTargetsForTheOneMinuteMetrics() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String policy = "{\"ComputeLimits\":{\"UnitType\":\"Instances\",\"MinimumCapacityUnits\":1,"
                + "\"MaximumCapacityUnits\":4}}";
        EmrCluster withPolicy = cluster("scaled", true);
        withPolicy.setManagedScalingPolicy(policy);
        String scaled = fixture.service.runJobFlow(withPolicy, REGION).getId();
        String plain = fixture.service.runJobFlow(cluster("plain", true), REGION).getId();
        EmrCluster old = cluster("old", true);
        old.setReleaseLabel("emr-6.0.0");
        old.setManagedScalingPolicy(policy);
        String unscaled = fixture.service.runJobFlow(old, REGION).getId();

        List<EmrService.MetricTarget> eachMinute = fixture.service.metricTargets(false);
        assertEquals(List.of(scaled), eachMinute.stream().map(target -> target.cluster().getId()).toList());
        assertEquals(true, eachMinute.getFirst().managedScaling());
        Map<String, Boolean> all = fixture.service.metricTargets(true).stream()
                .collect(Collectors.toMap(target -> target.cluster().getId(), EmrService.MetricTarget::managedScaling));
        assertEquals(Map.of(scaled, true, plain, false, unscaled, false), all);
    }

    @Test
    void aStartingClusterIsNoTargetUntilItIsUp() {
        EmrServiceFixture fixture = new EmrServiceFixture(60, 0, 0);
        String id = fixture.service.runJobFlow(cluster("starting", true), REGION).getId();

        assertEquals(List.of(), fixture.service.metricTargets(true));
        fixture.pass(Duration.ofSeconds(61));

        EmrService.MetricTarget target = fixture.service.metricTargets(true).getFirst();
        assertEquals(id, target.cluster().getId());
        assertEquals("WAITING", target.cluster().getState());
        assertEquals(EmrServiceFixture.ACCOUNT, target.accountId());
        assertEquals(REGION, target.region());
    }

    @Test
    void theDockerModesPrimaryNodeIsAskedForTheWindowWithoutHoldingTheService() {
        EmrServiceFixture fixture = EmrServiceFixture.docker(mock(SparkJobRunner.class), mock(IamService.class));
        String id = fixture.service.runJobFlow(cluster("docker", true), REGION).getId();
        ClusterStorage.OnClusterMetrics said = new ClusterStorage.OnClusterMetrics(null, List.of(), List.of(),
                List.of(), null);
        fixture.clusterStorage.onClusterMetrics.put(id, said);
        EmrService.MetricTarget target = fixture.service.metricTargets(true).getFirst();

        assertSame(said, fixture.service.onClusterMetrics(target, FROM, TO, true));
        assertSame(said, fixture.service.onClusterMetrics(target, FROM, TO, false));
        assertEquals(List.of(id + " " + FROM + " " + TO + " true", id + " " + FROM + " " + TO + " false"),
                fixture.clusterStorage.metricsAsked);
    }

    @Test
    void theImmediateModeHasNoNodeToAsk() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        fixture.service.runJobFlow(cluster("immediate", true), REGION);

        assertSame(ClusterStorage.OnClusterMetrics.NONE,
                fixture.service.onClusterMetrics(fixture.service.metricTargets(true).getFirst(), FROM, TO, true));
    }

    /** A cluster stored with no Region, as the API finds it in the default one, is published there. */
    @Test
    void aClusterStoredWithNoRegionIsATargetInTheDefaultRegion() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String id = fixture.service.runJobFlow(cluster("regionless", true), REGION).getId();
        AccountAwareStorageBackend<EmrCluster> clusters = fixture.storage.create("emr", "emr-clusters.json",
                new TypeReference<Map<String, EmrCluster>>() {});
        EmrCluster regionless = clusters.get(id).orElseThrow();
        regionless.setRegion(null);
        clusters.put(id, regionless);

        EmrService.MetricTarget target = fixture.service.metricTargets(true).getFirst();

        assertEquals(id, target.cluster().getId());
        assertEquals(REGION, target.region());
    }
}
