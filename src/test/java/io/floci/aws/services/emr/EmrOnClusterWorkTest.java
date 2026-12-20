package io.floci.aws.services.emr;

import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

import static io.floci.aws.services.emr.EmrServiceFixture.ACCOUNT;
import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * What keeps a waiting cluster busy on its primary node, in the docker runner mode, for its AutoTerminationPolicy:
 * looked at once a minute while it waits, and counted by the guide's criteria for its release.
 */
class EmrOnClusterWorkTest {

    private static final String ONE_MINUTE = "{\"IdleTimeout\":60}";
    private static final ClusterStorage.OnClusterWork ONE_APPLICATION = new ClusterStorage.OnClusterWork(1, 0, null);
    private static final ClusterStorage.OnClusterWork NONE = ClusterStorage.OnClusterWork.NONE;

    private final EmrServiceFixture fixture = EmrServiceFixture.docker(mock(SparkJobRunner.class),
            mock(IamService.class));

    /**
     * A YARN application a waiting cluster runs keeps it busy, on every release with auto-termination, until the
     * minute it is found gone: its idle time counts from then.
     */
    @Test
    void aYarnApplicationKeepsAWaitingClusterBusyUntilTheLookThatFindsItGone() {
        String id = waitingCluster("emr-5.30.0");
        fixture.clusterStorage.onClusterWork.put(id, ONE_APPLICATION);

        for (int minute = 0; minute < 5; minute++) {
            fixture.pass(Duration.ofMinutes(1));
        }
        fixture.pass(Duration.ofSeconds(30));
        EmrCluster busy = fixture.service.describeCluster(id);
        assertEquals("WAITING", busy.getState());
        Instant busyUntil = Collections.max(busy.getWorkUntil().values());
        fixture.clusterStorage.onClusterWork.remove(id);
        fixture.pass(Duration.ofMinutes(1));
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.pass(Duration.ofMinutes(1));

        EmrCluster ended = fixture.service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        assertEquals("USER_REQUEST", ended.getStateChangeReasonCode());
        assertEquals(busyUntil.plusSeconds(60), ended.getEndDateTime());
        assertTrue(fixture.clusterStorage.workAsked.size() >= 6, fixture.clusterStorage.workAsked.toString());
    }

    /**
     * An on-cluster application UI in use counts from 5.34.0 and 6.4.0, the releases whose criteria name it; on an
     * earlier one, the cluster ends all the same.
     */
    @Test
    void anOnClusterUiInUseKeepsItBusyOnlyOnTheReleasesWhoseCriteriaNameIt() {
        String later = waitingCluster("emr-6.4.0");
        String earlier = waitingCluster("emr-6.3.0");

        for (int minute = 0; minute < 5; minute++) {
            fixture.service.interfaceUsed(ACCOUNT, later);
            fixture.service.interfaceUsed(ACCOUNT, earlier);
            fixture.pass(Duration.ofMinutes(1));
        }

        assertEquals("WAITING", fixture.service.describeCluster(later).getState());
        assertEquals("TERMINATED", fixture.service.describeCluster(earlier).getState());
    }

    /**
     * The end of a waiting cluster's idle timeout waits for a look at its work then: a UI used in the minute before it
     * keeps the cluster up.
     */
    @Test
    void theEndOfItsIdleTimeoutWaitsForALookAtItsWork() {
        String id = waitingCluster("emr-7.5.0");
        fixture.pass(Duration.ofSeconds(30));
        fixture.service.interfaceUsed(ACCOUNT, id);
        fixture.pass(Duration.ofSeconds(30));

        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.pass(Duration.ofMinutes(2));
        assertEquals("TERMINATED", fixture.service.describeCluster(id).getState());
    }

    /**
     * Its primary node is asked only while it waits with a policy its release has: not without one, not on a release
     * without auto-termination, not once the policy is removed, and not once the cluster has ended.
     */
    @Test
    void itIsLookedAtOnlyWhileItWaitsWithAPolicyItsReleaseHas() {
        String withoutPolicy = fixture.service.runJobFlow(release(cluster("none", true), "emr-7.5.0"), REGION).getId();
        String tooEarly = waitingCluster("emr-5.29.0");
        String removed = waitingCluster("emr-7.5.0");
        fixture.clusterStorage.onClusterWork.put(removed, ONE_APPLICATION);
        String ended = waitingCluster("emr-7.5.0");

        fixture.pass(Duration.ofMinutes(2));
        fixture.service.removeAutoTerminationPolicy(removed);
        int asked = fixture.clusterStorage.workAsked.size();
        fixture.pass(Duration.ofMinutes(5));

        List<String> workAsked = fixture.clusterStorage.workAsked;
        assertFalse(workAsked.contains(withoutPolicy), workAsked.toString());
        assertFalse(workAsked.contains(tooEarly), workAsked.toString());
        assertTrue(workAsked.contains(removed), workAsked.toString());
        assertEquals(asked, workAsked.size(), workAsked.toString());
        assertEquals("WAITING", fixture.service.describeCluster(removed).getState());
        assertEquals("TERMINATED", fixture.service.describeCluster(ended).getState());
    }

    /** A restarted service looks at a waiting cluster's work again, so what it runs still keeps it up. */
    @Test
    void aRestartedServiceLooksAtTheWorkAgain() {
        String id = waitingCluster("emr-7.5.0");
        fixture.clusterStorage.onClusterWork.put(id, ONE_APPLICATION);
        fixture.pass(Duration.ofMinutes(2));

        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ZERO);
        int asked = fixture.clusterStorage.workAsked.size();
        for (int minute = 0; minute < 5; minute++) {
            restarted.pass(Duration.ofMinutes(1));
        }

        assertEquals("WAITING", restarted.service.describeCluster(id).getState());
        assertTrue(fixture.clusterStorage.workAsked.size() >= asked + 5, fixture.clusterStorage.workAsked.toString());
        fixture.clusterStorage.onClusterWork.remove(id);
        restarted.pass(Duration.ofMinutes(3));
        assertEquals("TERMINATED", restarted.service.describeCluster(id).getState());
    }

    /** A look that cannot tell what runs on the node keeps the cluster up, and is taken again a minute on. */
    @Test
    void aLookThatCannotTellKeepsTheClusterUpAndIsTakenAgain() {
        String id = waitingCluster("emr-7.5.0");
        fixture.clusterStorage.workFailure = new IllegalStateException("Docker went away");

        for (int minute = 0; minute < 4; minute++) {
            fixture.pass(Duration.ofMinutes(1));
        }
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        assertTrue(fixture.clusterStorage.workAsked.size() >= 4, fixture.clusterStorage.workAsked.toString());
        fixture.clusterStorage.workFailure = null;
        fixture.pass(Duration.ofMinutes(1));

        assertEquals("TERMINATED", fixture.service.describeCluster(id).getState());
    }

    /**
     * Whether such a cluster is in use, for its AutoTerminationIsClusterIdle, is known only from a look its node
     * answered: not before the first, nor once a look goes unanswered, until one is answered again.
     */
    @Test
    void whetherItIsIdleIsNotKnownWhileItsNodeHasNotAnsweredTheLook() {
        EmrCluster spec = release(cluster("on-cluster", true), "emr-7.5.0");
        spec.setAutoTerminationPolicy("{\"IdleTimeout\":3600}");
        String id = fixture.service.runJobFlow(spec, REGION).getId();

        assertNull(inUse(id));
        fixture.pass(Duration.ofSeconds(30));
        assertEquals(false, inUse(id));
        fixture.clusterStorage.workFailure = new IllegalStateException("Docker went away");
        fixture.pass(Duration.ofMinutes(1));
        assertNull(inUse(id));
        fixture.clusterStorage.workFailure = null;
        fixture.clusterStorage.onClusterWork.put(id, ONE_APPLICATION);
        fixture.pass(Duration.ofMinutes(1));
        assertEquals(true, inUse(id));
    }

    /** A call that reads a cluster once its idle timeout has ended, before the look then, does not end it. */
    @Test
    void aReadBeforeTheLookAtTheEndOfItsIdleTimeoutDoesNotEndIt() {
        String id = waitingCluster("emr-7.5.0");
        fixture.pass(Duration.ZERO);
        fixture.clock.advance(Duration.ofSeconds(90));
        Instant readAt = fixture.clock.instant();
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());

        fixture.pass(Duration.ZERO);
        EmrCluster ended = fixture.service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        assertTrue(ended.getEndDateTime().isBefore(readAt), ended.getEndDateTime() + " " + readAt);
    }

    /** What a look finds is dropped where its cluster stopped waiting with a policy while the node was asked. */
    @Test
    void aLookWhoseClusterStoppedWaitingWithAPolicyWhileItAskedIsDropped() {
        String id = waitingCluster("emr-7.5.0");
        fixture.clusterStorage.onClusterWork.put(id, ONE_APPLICATION);
        fixture.clusterStorage.whileAsked = () -> fixture.service.removeAutoTerminationPolicy(id);

        fixture.pass(Duration.ofMinutes(3));

        EmrCluster cluster = fixture.service.describeCluster(id);
        assertEquals("WAITING", cluster.getState());
        assertTrue(cluster.getWorkUntil().isEmpty(), cluster.getWorkUntil().toString());
        assertEquals(List.of(id), fixture.clusterStorage.workAsked);
    }

    /** Work a look finds keeps the cluster busy until a minute after the look ends, however long the node took. */
    @Test
    void workALongLookFindsKeepsTheClusterBusyAMinutePastItsAnswer() {
        String id = waitingCluster("emr-7.5.0");
        fixture.clusterStorage.onClusterWork.put(id, ONE_APPLICATION);
        fixture.clusterStorage.whileAsked = () -> fixture.clock.advance(Duration.ofSeconds(90));

        fixture.pass(Duration.ZERO);
        Instant answered = fixture.clock.instant();

        EmrCluster busy = fixture.service.describeCluster(id);
        assertEquals("WAITING", busy.getState());
        Instant until = busy.getWorkUntil().get("on-cluster");
        assertTrue(until != null && until.isAfter(answered.plusSeconds(59)), busy.getWorkUntil() + " " + answered);
    }

    /**
     * What counts besides YARN applications, by release: HDFS used at 10% or more and a UI used since the look before,
     * from 5.34.0 and 6.4.0; the isbusy file touched since then by the node's clock, from 6.4.0, in whole seconds.
     */
    @Test
    void whatKeepsAClusterBusyBesidesItsYarnApplicationsDependsOnItsRelease() {
        Instant before = Instant.parse("2026-01-01T00:09:00.400Z");
        Instant at = Instant.parse("2026-01-01T00:10:00.500Z");
        ClusterStorage.OnClusterWork hdfs = new ClusterStorage.OnClusterWork(0, 0.10, null);
        ClusterStorage.OnClusterWork lessHdfs = new ClusterStorage.OnClusterWork(0, 0.099, null);
        // 60.1 seconds since the look before, and a second for the node's whole seconds.
        ClusterStorage.OnClusterWork touched = new ClusterStorage.OnClusterWork(0, 0, Duration.ofSeconds(61));
        ClusterStorage.OnClusterWork touchedBefore = new ClusterStorage.OnClusterWork(0, 0, Duration.ofSeconds(62));
        Instant usedBefore = before.minusMillis(1);
        List<String> earlier = List.of("emr-5.30.0", "emr-5.33.1", "emr-6.1.0", "emr-6.3.1");
        List<String> later = List.of("emr-5.34.0", "emr-5.36.2", "emr-6.4.0", "emr-7.5.0", "emr-spark-8.0.0");

        for (String release : earlier) {
            assertTrue(EmrClusterLifecycle.busyOnCluster(release, ONE_APPLICATION, null, before, at), release);
            assertFalse(EmrClusterLifecycle.busyOnCluster(release, hdfs, before, before, at), release);
            assertFalse(EmrClusterLifecycle.busyOnCluster(release, touched, null, before, at), release);
        }
        for (String release : later) {
            assertTrue(EmrClusterLifecycle.busyOnCluster(release, ONE_APPLICATION, null, before, at), release);
            assertTrue(EmrClusterLifecycle.busyOnCluster(release, hdfs, null, before, at), release);
            assertTrue(EmrClusterLifecycle.busyOnCluster(release, NONE, before, before, at), release);
            assertFalse(EmrClusterLifecycle.busyOnCluster(release, lessHdfs, usedBefore, before, at), release);
            assertFalse(EmrClusterLifecycle.busyOnCluster(release, touchedBefore, null, before, at), release);
        }
        assertFalse(EmrClusterLifecycle.busyOnCluster("emr-5.36.2", touched, null, before, at));
        assertTrue(EmrClusterLifecycle.busyOnCluster("emr-6.4.0", touched, null, before, at));
        assertTrue(EmrClusterLifecycle.busyOnCluster("emr-7.5.0", touched, null, before, at));
    }

    private Boolean inUse(String id) {
        return fixture.service.metricTargets(false).stream().filter(target -> target.cluster().getId().equals(id))
                .findFirst().orElseThrow().inUse();
    }

    private String waitingCluster(String releaseLabel) {
        EmrCluster spec = release(cluster("on-cluster", true), releaseLabel);
        spec.setAutoTerminationPolicy(ONE_MINUTE);
        return fixture.service.runJobFlow(spec, REGION).getId();
    }

    private static EmrCluster release(EmrCluster spec, String releaseLabel) {
        spec.setReleaseLabel(releaseLabel);
        return spec;
    }
}
