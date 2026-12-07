package io.floci.aws.services.emr;

import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static io.floci.aws.services.emr.EmrServiceFixture.group;
import static io.floci.aws.services.emr.EmrServiceFixture.step;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Managed scaling's evaluation each minute: which clusters it resizes, and what for, in the {@code immediate} runner
 * mode, where only Floci's own work is load, and in the {@code docker} mode, where the cluster's YARN is asked.
 */
class EmrManagedScalerTest {

    private static final String POLICY = "{\"ComputeLimits\":{\"UnitType\":\"Instances\","
            + "\"MinimumCapacityUnits\":2,\"MaximumCapacityUnits\":10}}";
    // A NodeManager's memory, as the ResourceManager's cluster metrics give it, in MB.
    private static final long NODE_MB = 8192;

    @Test
    void aWaitingClusterWithNoLoadShrinksToItsMinimumTaskNodesFirst() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String id = scaled(fixture, waiting("emr-7.5.0", 4, 2), REGION);

        scaler(fixture).evaluate();

        assertEquals(List.of(2, 0), requested(fixture, id));
    }

    @Test
    void aClusterRunningAStepKeepsItsNodes() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 600, 0);
        EmrCluster spec = waiting("emr-7.5.0", 4, 2);
        spec.setSteps(new ArrayList<>(List.of(step("work"))));
        String id = scaled(fixture, spec, REGION);
        assertEquals("RUNNING", fixture.service.describeCluster(id).getState());

        scaler(fixture).evaluate();

        assertEquals(List.of(4, 2), requested(fixture, id));
    }

    /** "With Amazon EMR versions 5.30.0 and higher (except for Amazon EMR 6.0.0)." */
    @Test
    void onlyAReleaseWithManagedScalingIsResized() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String before = scaled(fixture, waiting("emr-5.29.0", 4, 2), REGION);
        String sixZero = scaled(fixture, waiting("emr-6.0.0", 4, 2), REGION);
        String first = scaled(fixture, waiting("emr-5.30.0", 4, 2), REGION);
        String sixOne = scaled(fixture, waiting("emr-6.1.0", 4, 2), REGION);

        scaler(fixture).evaluate();

        assertEquals(List.of(4, 2), requested(fixture, before));
        assertEquals(List.of(4, 2), requested(fixture, sixZero));
        assertEquals(List.of(2, 0), requested(fixture, first));
        assertEquals(List.of(2, 0), requested(fixture, sixOne));
    }

    @Test
    void aClusterWithoutAPolicyOrThatEndedIsNotResized() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        String unscaled = fixture.service.runJobFlow(waiting("emr-7.5.0", 4, 2), REGION).getId();
        String ended = scaled(fixture, waiting("emr-7.5.0", 4, 2), REGION);
        fixture.service.terminateJobFlows(List.of(ended));

        assertTrue(fixture.service.scalingTargets().isEmpty());
        scaler(fixture).evaluate();

        assertEquals(List.of(4, 2), requested(fixture, unscaled));
    }

    /**
     * In the docker mode, once a step has started its nodes, the containers YARN's ResourceManager has waiting want as
     * many nodes as their memory fills, asked without holding the service, and the resize reaches the nodes.
     */
    @Test
    void containersWaitingInYarnGrowTheClusterAndTheResizeReachesItsNodes() {
        EmrServiceFixture fixture = docker();
        String id = started(fixture);
        // Its two core nodes active, and containers waiting for the memory of two more.
        fixture.clusterStorage.yarnDemand.put(id, new ClusterStorage.YarnDemand(0, 1, 4, NODE_MB * 2,
                NODE_MB * 2, 2));

        scaler(fixture).evaluate();

        assertEquals(List.of(id), fixture.clusterStorage.yarnAsked);
        assertEquals(List.of(4), requested(fixture, id));
        // "events on every resize initiation and completion controlled by managed scaling": its core group resizes
        // until its nodes have followed.
        EmrInstanceGroup core = fixture.service.describeCluster(id).getInstanceGroups().getLast();
        assertEquals("RESIZING", core.getState());
        assertEquals(2, core.getRunningInstanceCount());
        fixture.runStepThread();
        assertEquals(4, fixture.clusterStorage.resizes.getLast().nodes().size());
        core = fixture.service.describeCluster(id).getInstanceGroups().getLast();
        assertEquals("RUNNING", core.getState());
        assertEquals(4, core.getRunningInstanceCount());
        assertEquals(List.of("RESIZING", "RUNNING"), fixture.groupStates());
    }

    @Test
    void nodesYarnDoesNotHaveYetAreCountedAgainstWhatIsWaiting() {
        EmrServiceFixture fixture = docker();
        String id = started(fixture);
        // Of its two core nodes, one active.
        fixture.clusterStorage.yarnDemand.put(id, new ClusterStorage.YarnDemand(0, 1, 2, NODE_MB * 2, NODE_MB, 1));

        scaler(fixture).evaluate();

        assertEquals(List.of(3), requested(fixture, id));
    }

    /**
     * Nodes past yarn-max-worker-nodes never start, so the containers waiting for them ask for no more: the cluster
     * grows once, by what they want, and then holds.
     */
    @Test
    void nodesPastTheWorkerCapCountAsStartingSoWaitingContainersDoNotGrowTheClusterEachMinute() {
        EmrServiceFixture fixture = docker();
        String id = started(fixture, 4);
        // Its four core nodes, the cap, active, and containers waiting for the memory of two more.
        fixture.clusterStorage.yarnDemand.put(id, new ClusterStorage.YarnDemand(0, 1, 4, NODE_MB * 2, NODE_MB * 4,
                4));

        scaler(fixture).evaluate();
        assertEquals(List.of(6), requested(fixture, id));
        scaler(fixture).evaluate();

        assertEquals(List.of(6), requested(fixture, id));
    }

    /**
     * "If there is no Spot Instance in the task instance group, Amazon EMR managed scaling creates a task group using
     * Spot Instances when needed": with the On-Demand limit at 0 and its Spot core nodes at their limit, what YARN
     * waits for goes to a new task group of Spot Instances, added as AddInstanceGroups adds one, and its nodes start.
     */
    @Test
    void aClusterOfSpotCoreNodesGetsATaskGroupOfSpotInstancesForWhatTheyCannotTake() {
        EmrServiceFixture fixture = docker();
        EmrCluster spec = waiting("emr-7.5.0", 2, 0);
        spec.getInstanceGroups().getLast().setMarket("SPOT");
        String id = started(fixture, spec, "{\"ComputeLimits\":{\"UnitType\":\"Instances\","
                + "\"MinimumCapacityUnits\":2,\"MaximumCapacityUnits\":10,\"MaximumOnDemandCapacityUnits\":0,"
                + "\"MaximumCoreCapacityUnits\":2}}");
        // Its two core nodes active, and containers waiting for the memory of two more.
        fixture.clusterStorage.yarnDemand.put(id, new ClusterStorage.YarnDemand(0, 1, 4, NODE_MB * 2,
                NODE_MB * 2, 2));

        scaler(fixture).evaluate();

        assertEquals(List.of(2, 2), requested(fixture, id));
        EmrInstanceGroup created = fixture.service.describeCluster(id).getInstanceGroups().getLast();
        assertEquals("TASK", created.getInstanceGroupType());
        assertEquals("SPOT", created.getMarket());
        assertEquals("m5.xlarge", created.getInstanceType());
        assertTrue(created.getId().startsWith("ig-"), created.getId());
        assertEquals("RUNNING", created.getState());
        assertEquals(2, created.getRunningInstanceCount());
        fixture.runStepThread();
        assertEquals(4, fixture.clusterStorage.resizes.getLast().nodes().size());
    }

    @Test
    void aClusterWhoseNodeDoesNotAnswerIsNotResizedAndTheOthersStillAre() {
        EmrServiceFixture fixture = docker();
        String silent = started(fixture);
        String answering = started(fixture);
        fixture.clusterStorage.yarnFailures.put(silent, new IllegalStateException("no answer"));
        fixture.clusterStorage.yarnDemand.put(answering, new ClusterStorage.YarnDemand(0, 1, 1, NODE_MB, NODE_MB * 2,
                2));
        // A node not up says nothing either.
        String down = started(fixture);

        scaler(fixture).evaluate();

        assertEquals(Set.of(silent, answering, down), Set.copyOf(fixture.clusterStorage.yarnAsked));
        assertEquals(List.of(2), requested(fixture, silent));
        assertEquals(List.of(3), requested(fixture, answering));
        assertEquals(List.of(2), requested(fixture, down));
    }

    @Test
    void inTheDockerModeAClusterWhoseNodesHaveNotStartedHasOnlyFlocisWorkAsLoad() {
        EmrServiceFixture fixture = docker();
        String id = scaled(fixture, waiting("emr-7.5.0", 4, 2), REGION);

        scaler(fixture).evaluate();

        assertTrue(fixture.clusterStorage.yarnAsked.isEmpty());
        assertEquals(List.of(2, 0), requested(fixture, id));
    }

    private static EmrManagedScaler scaler(EmrServiceFixture fixture) {
        return new EmrManagedScaler(fixture.service, type -> Optional.of(4), true);
    }

    // The cluster run in that Region with the policy put on it once it waits, or runs.
    private static String scaled(EmrServiceFixture fixture, EmrCluster spec, String region) {
        String id = fixture.service.runJobFlow(spec, region).getId();
        fixture.service.putManagedScalingPolicy(id, EmrService.SNAPSHOT_MAPPER.readTree(POLICY));
        return id;
    }

    // A cluster kept alive with no steps, of that many core and task nodes.
    private static EmrCluster waiting(String releaseLabel, int core, int task) {
        EmrCluster spec = cluster("scaled", true);
        spec.setReleaseLabel(releaseLabel);
        List<EmrInstanceGroup> groups = new ArrayList<>(List.of(group("MASTER", 1), group("CORE", core)));
        if (task > 0) {
            groups.add(group("TASK", task));
        }
        spec.setInstanceGroups(groups);
        return spec;
    }

    // The docker runner mode, its network Floci's own, so its clusters run YARN, and each step's driver ending at once.
    private static EmrServiceFixture docker() {
        SparkJobRunner runner = mock(SparkJobRunner.class);
        when(runner.run(any(), any())).thenAnswer(invocation -> {
            invocation.<SparkJobRunner.Progress>getArgument(1).started();
            return SparkJobRunner.Outcome.exitedWith(0);
        });
        EmrServiceFixture fixture = EmrServiceFixture.docker(runner, mock(IamService.class));
        fixture.clusterStorage.ownNetwork = true;
        return fixture;
    }

    // A cluster of two core nodes with the policy, waiting once its one step has started its nodes and ended.
    private static String started(EmrServiceFixture fixture) {
        return started(fixture, 2);
    }

    // A cluster of that many core nodes with the policy, waiting once its one step has started its nodes and ended.
    private static String started(EmrServiceFixture fixture, int coreNodes) {
        return started(fixture, waiting("emr-7.5.0", coreNodes, 0), POLICY);
    }

    // That cluster, with Hadoop and Spark, and that policy once it waits, its one step having started its nodes and
    // ended.
    private static String started(EmrServiceFixture fixture, EmrCluster spec, String policy) {
        spec.setApplications("[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"}]");
        spec.setSteps(new ArrayList<>(List.of(sparkStep())));
        String id = fixture.service.runJobFlow(spec, REGION).getId();
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        assertEquals("WAITING", fixture.service.describeCluster(id).getState());
        fixture.service.putManagedScalingPolicy(id, EmrService.SNAPSHOT_MAPPER.readTree(policy));
        return id;
    }

    private static EmrStep sparkStep() {
        EmrStep step = step("report");
        step.setJar("command-runner.jar");
        step.setArgs(new ArrayList<>(List.of("spark-submit", "--deploy-mode", "cluster", "s3://bucket/report.py")));
        return step;
    }

    // The core and task groups' requested nodes, in the order the cluster lists them.
    private static List<Integer> requested(EmrServiceFixture fixture, String id) {
        return fixture.service.describeCluster(id).getInstanceGroups().stream()
                .filter(group -> !"MASTER".equals(group.getInstanceGroupType()))
                .map(EmrInstanceGroup::getRequestedInstanceCount).toList();
    }
}
