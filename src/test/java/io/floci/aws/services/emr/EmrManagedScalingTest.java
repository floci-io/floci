package io.floci.aws.services.emr;

import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static io.floci.aws.services.emr.EmrServiceFixture.group;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How managed scaling resizes a cluster's core and task nodes for its load, within its policy's ComputeLimits, as the
 * Management Guide's node allocation strategy has it.
 */
class EmrManagedScalingTest {

    private static final Function<String, Optional<Integer>> VCPUS =
            type -> Optional.ofNullable(Map.of("m5.xlarge", 4, "m5.2xlarge", 8).get(type));
    // A NodeManager's memory, as the ResourceManager's cluster metrics give it, in MB.
    private static final long NODE_MB = 8192;

    private static final EmrManagedScaling.Demand IDLE = new EmrManagedScaling.Demand(false, 0);
    private static final EmrManagedScaling.Demand BUSY = new EmrManagedScaling.Demand(true, 0);

    /**
     * "With Amazon EMR versions 5.30.0 and higher (except for Amazon EMR 6.0.0)", and in the Regions where
     * auto-termination comes with 6.14.0, "Amazon EMR managed scaling is available with Amazon EMR 6.14.0 and higher".
     */
    @Test
    void managedScalingComesWithTheReleasesAndRegionsAutoTerminationDoes() {
        assertFalse(EmrClusterLifecycle.scalesManaged("emr-5.29.0", "us-east-1"));
        assertTrue(EmrClusterLifecycle.scalesManaged("emr-5.30.0", "us-east-1"));
        assertFalse(EmrClusterLifecycle.scalesManaged("emr-6.0.0", "us-east-1"));
        assertTrue(EmrClusterLifecycle.scalesManaged("emr-6.1.0", "us-east-1"));
        for (String region : List.of("ap-east-2", "ap-southeast-4", "ap-southeast-5", "ap-southeast-6",
                "ap-southeast-7", "ca-west-1", "eu-south-2", "mx-central-1")) {
            assertFalse(EmrClusterLifecycle.scalesManaged("emr-6.13.0", region), region);
            assertTrue(EmrClusterLifecycle.scalesManaged("emr-6.14.0", region), region);
        }
    }

    @Test
    void theNodesTheLoadWantsAreAsManyAsThePendingMemoryFillsAtANodesMemory() {
        EmrManagedScaling.Demand demand = EmrManagedScaling.Demand.of(false, pending(2, NODE_MB * 2 + 1), 0);

        assertTrue(demand.load());
        assertEquals(3, demand.nodesWanted());
    }

    @Test
    void nodesAlreadyStartingTakeSomeOfThePendingMemory() {
        assertEquals(1, EmrManagedScaling.Demand.of(false, pending(2, NODE_MB * 3), 2).nodesWanted());
        EmrManagedScaling.Demand covered = EmrManagedScaling.Demand.of(false, pending(2, NODE_MB * 3), 3);
        assertTrue(covered.load());
        assertEquals(0, covered.nodesWanted());
    }

    @Test
    void containersWaitingWithNoNodeActiveWantOneNode() {
        EmrManagedScaling.Demand demand = EmrManagedScaling.Demand.of(false,
                new ClusterStorage.YarnDemand(1, 0, 1, 1024, 0, 0), 0);

        assertEquals(1, demand.nodesWanted());
    }

    @Test
    void anApplicationRunningWithNothingPendingIsLoadThatWantsNoNode() {
        EmrManagedScaling.Demand demand = EmrManagedScaling.Demand.of(false,
                new ClusterStorage.YarnDemand(0, 1, 0, 0, NODE_MB * 2, 2), 0);

        assertTrue(demand.load());
        assertEquals(0, demand.nodesWanted());
    }

    @Test
    void withoutYarnOnlyFlocisWorkIsLoad() {
        assertEquals(BUSY, EmrManagedScaling.Demand.of(true, null, 0));
        assertEquals(IDLE, EmrManagedScaling.Demand.of(false, null, 0));
        assertEquals(IDLE, EmrManagedScaling.Demand.of(false, new ClusterStorage.YarnDemand(0, 0, 0, 0, NODE_MB, 1),
                0));
    }

    @Test
    void anUnsetOnDemandOrCoreLimitIsTheMaximum() {
        EmrManagedScaling.Limits limits = EmrManagedScaling.Limits.of("{\"ComputeLimits\":{\"UnitType\":\"Instances\","
                + "\"MinimumCapacityUnits\":2,\"MaximumCapacityUnits\":10}}");

        assertEquals(new EmrManagedScaling.Limits("Instances", 2, 10, 10, 10), limits);
    }

    @Test
    void aClusterGrowsByTheNodesItsLoadWants() {
        EmrInstanceGroup core = group("CORE", 2);
        EmrCluster cluster = groups(core);

        assertTrue(resize(cluster, instances(2, 10, 10, 10), new EmrManagedScaling.Demand(true, 3)));

        assertEquals(5, core.getRequestedInstanceCount());
        assertEquals(5, core.getRunningInstanceCount());
    }

    /** "Amazon EMR scales core nodes until the core units reach the maximum allowed limit." */
    @Test
    void coreNodesAreAddedUntilTheCoreLimitAndTheRestAsTaskNodes() {
        EmrInstanceGroup core = group("CORE", 2);
        EmrInstanceGroup task = group("TASK", 0);
        EmrCluster cluster = groups(task, core);

        resize(cluster, instances(2, 10, 10, 3), new EmrManagedScaling.Demand(true, 3));

        assertEquals(3, core.getRequestedInstanceCount());
        assertEquals(2, task.getRequestedInstanceCount());
    }

    /** "Amazon EMR scales the cluster by using the On-Demand Instances until the On-Demand units reach the maximum." */
    @Test
    void onDemandNodesAreAddedUntilTheOnDemandLimitAndTheRestOnSpot() {
        EmrInstanceGroup core = group("CORE", 2);
        EmrInstanceGroup task = group("TASK", 0);
        EmrInstanceGroup spot = spot(group("TASK", 0));
        EmrCluster cluster = groups(core, spot, task);

        resize(cluster, instances(2, 10, 3, 10), new EmrManagedScaling.Demand(true, 3));

        assertEquals(3, core.getRequestedInstanceCount());
        assertEquals(0, task.getRequestedInstanceCount());
        assertEquals(2, spot.getRequestedInstanceCount());
    }

    /** "Total requested units will always stay at or below your policy's max compute." */
    @Test
    void aClusterNeverGrowsPastTheMaximum() {
        EmrInstanceGroup core = group("CORE", 2);
        EmrInstanceGroup task = group("TASK", 1);
        EmrCluster cluster = groups(core, task);

        resize(cluster, instances(2, 6, 6, 4), new EmrManagedScaling.Demand(true, 20));

        assertEquals(4, core.getRequestedInstanceCount());
        assertEquals(2, task.getRequestedInstanceCount());
    }

    /**
     * "Managed scaling removes task nodes and then removes core nodes until it achieves the desired scale-down target
     * capacity", and "never scales down the cluster below the minimum constraints".
     */
    @Test
    void aClusterWithNoLoadShrinksToTheMinimumTaskNodesFirst() {
        EmrInstanceGroup core = group("CORE", 4);
        EmrInstanceGroup task = group("TASK", 3);
        EmrCluster cluster = groups(core, task);

        assertTrue(resize(cluster, instances(2, 10, 10, 10), IDLE));

        assertEquals(0, task.getRequestedInstanceCount());
        assertEquals(0, task.getRunningInstanceCount());
        assertEquals(2, core.getRequestedInstanceCount());
    }

    /** "Amazon EMR will not allow clusters to scale core nodes below dfs.replication." */
    @Test
    void coreNodesAreNotRemovedBelowTheCopiesHdfsKeeps() {
        EmrInstanceGroup core = group("CORE", 4);
        EmrInstanceGroup task = group("TASK", 3);
        EmrCluster cluster = groups(core, task);

        EmrManagedScaling.resize(cluster, instances(1, 10, 10, 10), IDLE, VCPUS, 3);

        assertEquals(0, task.getRequestedInstanceCount());
        assertEquals(3, core.getRequestedInstanceCount());
    }

    @Test
    void aClusterWithLoadAndNothingPendingKeepsItsNodes() {
        EmrInstanceGroup core = group("CORE", 4);
        EmrInstanceGroup task = group("TASK", 3);
        EmrCluster cluster = groups(core, task);

        assertFalse(resize(cluster, instances(2, 10, 10, 10), BUSY));

        assertEquals(4, core.getRequestedInstanceCount());
        assertEquals(3, task.getRequestedInstanceCount());
    }

    @Test
    void aClusterPastLimitsSinceLoweredIsBroughtWithinThemWhateverItsLoad() {
        EmrInstanceGroup core = group("CORE", 5);
        EmrInstanceGroup task = group("TASK", 4);
        EmrCluster cluster = groups(core, task);

        resize(cluster, instances(1, 6, 6, 3), new EmrManagedScaling.Demand(true, 2));

        assertEquals(3, core.getRequestedInstanceCount());
        assertEquals(3, task.getRequestedInstanceCount());
    }

    /** A core limit the HDFS floor keeps it above does not keep task nodes over the maximum. */
    @Test
    void aClusterWithLoadIsBroughtWithinTheMaximumByItsTaskNodesWhereTheFloorHoldsItsCoreNodes() {
        EmrInstanceGroup core = group("CORE", 2);
        EmrInstanceGroup task = group("TASK", 3);
        EmrCluster cluster = groups(core, task);

        EmrManagedScaling.resize(cluster, instances(1, 3, 3, 1), BUSY, VCPUS, 2);

        assertEquals(2, core.getRequestedInstanceCount());
        assertEquals(1, task.getRequestedInstanceCount());
    }

    /** "Amazon EMR will not allow clusters to scale core nodes below dfs.replication", whatever the maximum. */
    @Test
    void aMaximumBelowTheCopiesHdfsKeepsLeavesTheCoreNodesAtThem() {
        EmrInstanceGroup core = group("CORE", 3);
        EmrInstanceGroup task = group("TASK", 1);
        EmrCluster cluster = groups(core, task);

        EmrManagedScaling.resize(cluster, instances(1, 1, 1, 1), IDLE, VCPUS, 2);

        assertEquals(2, core.getRequestedInstanceCount());
        assertEquals(0, task.getRequestedInstanceCount());
    }

    @Test
    void aMinimumOfBillionsOfNodesIsReachedAtOnce() {
        EmrInstanceGroup core = group("CORE", 1);
        EmrCluster cluster = groups(core);
        int most = Integer.MAX_VALUE;

        assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> resize(cluster, instances(most, most, most, most), new EmrManagedScaling.Demand(true, most)));

        assertEquals(most, core.getRequestedInstanceCount());
    }

    @Test
    void aClusterBelowTheMinimumIsBroughtUpToIt() {
        EmrInstanceGroup core = group("CORE", 1);
        EmrInstanceGroup task = group("TASK", 0);
        EmrCluster cluster = groups(core, task);

        resize(cluster, instances(4, 10, 10, 2), IDLE);

        assertEquals(2, core.getRequestedInstanceCount());
        assertEquals(2, task.getRequestedInstanceCount());
    }

    @Test
    void inVcpusEachNodeCountsItsInstanceTypesVcpus() {
        EmrInstanceGroup core = group("CORE", 1);
        EmrInstanceGroup task = group("TASK", 0);
        task.setInstanceType("m5.2xlarge");
        EmrCluster cluster = groups(core, task);

        resize(cluster, new EmrManagedScaling.Limits("VCPU", 4, 20, 20, 8), new EmrManagedScaling.Demand(true, 5));

        assertEquals(2, core.getRequestedInstanceCount());
        assertEquals(1, task.getRequestedInstanceCount());
    }

    @Test
    void inVcpusAClusterWithAnInstanceTypeOfUnknownVcpusIsNotResized() {
        EmrInstanceGroup core = group("CORE", 4);
        EmrInstanceGroup task = group("TASK", 2);
        task.setInstanceType("x9.unknown");
        EmrCluster cluster = groups(core, task);

        assertFalse(resize(cluster, new EmrManagedScaling.Limits("VCPU", 4, 40, 40, 40), IDLE));

        assertEquals(2, task.getRequestedInstanceCount());
    }

    @Test
    void aFleetsOnDemandAndSpotCapacityGrowsByTheSameOrder() {
        EmrInstanceFleet core = fleet("CORE", 2, 0);
        EmrInstanceFleet task = fleet("TASK", 0, 0);
        EmrCluster cluster = fleets(core, task);

        resize(cluster, new EmrManagedScaling.Limits("InstanceFleetUnits", 2, 8, 4, 6),
                new EmrManagedScaling.Demand(true, 10));

        assertEquals(4, core.getTargetOnDemandCapacity());
        assertEquals(4, core.getProvisionedOnDemandCapacity());
        assertEquals(2, core.getTargetSpotCapacity());
        assertEquals(2, core.getProvisionedSpotCapacity());
        assertEquals(0, task.getTargetOnDemandCapacity());
        assertEquals(2, task.getTargetSpotCapacity());
    }

    /** Each node of a fleet counts the vCPUs of its first instance type, the one Floci gives its instances. */
    @Test
    void inVcpusEachNodeOfAFleetCountsItsFirstInstanceTypesVcpus() {
        EmrInstanceFleet core = fleet("CORE", 1, 0);
        core.setInstanceTypes(List.of("m5.2xlarge", "m5.xlarge"));
        EmrInstanceFleet task = fleet("TASK", 0, 0);
        task.setInstanceTypes(List.of("m5.xlarge"));
        EmrCluster cluster = fleets(core, task);

        resize(cluster, new EmrManagedScaling.Limits("VCPU", 8, 32, 32, 16), new EmrManagedScaling.Demand(true, 10));

        assertEquals(2, core.getTargetOnDemandCapacity());
        assertEquals(0, core.getTargetSpotCapacity());
        assertEquals(4, task.getTargetOnDemandCapacity());
        assertEquals(0, task.getTargetSpotCapacity());
    }

    @Test
    void inVcpusAFleetWhoseInstanceTypesVcpusAreNotKnownIsNotResized() {
        EmrInstanceFleet core = fleet("CORE", 4, 0);
        core.setInstanceTypes(List.of("x9.unknown"));
        EmrCluster cluster = fleets(core);

        assertFalse(resize(cluster, new EmrManagedScaling.Limits("VCPU", 4, 8, 8, 8), IDLE));

        assertEquals(4, core.getTargetOnDemandCapacity());
    }

    @Test
    void aFleetShrinksSpotTaskCapacityFirst() {
        EmrInstanceFleet core = fleet("CORE", 2, 1);
        EmrInstanceFleet task = fleet("TASK", 2, 2);
        EmrCluster cluster = fleets(core, task);

        resize(cluster, new EmrManagedScaling.Limits("InstanceFleetUnits", 4, 10, 10, 10), IDLE);

        assertEquals(1, task.getTargetOnDemandCapacity());
        assertEquals(0, task.getTargetSpotCapacity());
        assertEquals(2, core.getTargetOnDemandCapacity());
        assertEquals(1, core.getTargetSpotCapacity());
    }

    @Test
    void theNodesOfAGroupThatEndedAndThePrimaryAreLeftAlone() {
        EmrInstanceGroup master = group("MASTER", 1);
        EmrInstanceGroup core = group("CORE", 2);
        EmrInstanceGroup ended = group("TASK", 3);
        ended.setState("ENDED");
        EmrCluster cluster = groups(master, core, ended);

        resize(cluster, instances(1, 10, 10, 10), IDLE);

        assertEquals(1, master.getRequestedInstanceCount());
        assertEquals(1, core.getRequestedInstanceCount());
        assertEquals(3, ended.getRequestedInstanceCount());
    }

    private static boolean resize(EmrCluster cluster, EmrManagedScaling.Limits limits,
                                  EmrManagedScaling.Demand demand) {
        return EmrManagedScaling.resize(cluster, limits, demand, VCPUS, 1);
    }

    private static EmrManagedScaling.Limits instances(int minimum, int maximum, int onDemand, int core) {
        return new EmrManagedScaling.Limits("Instances", minimum, maximum, onDemand, core);
    }

    // YARN with that many NodeManagers active, each of NODE_MB, and containers waiting for that much memory.
    private static ClusterStorage.YarnDemand pending(int activeNodes, long pendingMB) {
        return new ClusterStorage.YarnDemand(0, 1, 2, pendingMB, NODE_MB * activeNodes, activeNodes);
    }

    private static EmrInstanceGroup spot(EmrInstanceGroup group) {
        group.setMarket("SPOT");
        return group;
    }

    private static EmrCluster groups(EmrInstanceGroup... groups) {
        EmrCluster cluster = new EmrCluster();
        cluster.setInstanceCollectionType("INSTANCE_GROUP");
        cluster.setInstanceGroups(new ArrayList<>(List.of(groups)));
        return cluster;
    }

    private static EmrInstanceFleet fleet(String type, int onDemand, int spot) {
        EmrInstanceFleet fleet = new EmrInstanceFleet();
        fleet.setInstanceFleetType(type);
        fleet.setState("RUNNING");
        fleet.setTargetOnDemandCapacity(onDemand);
        fleet.setTargetSpotCapacity(spot);
        fleet.setProvisionedOnDemandCapacity(onDemand);
        fleet.setProvisionedSpotCapacity(spot);
        return fleet;
    }

    private static EmrCluster fleets(EmrInstanceFleet... fleets) {
        EmrCluster cluster = new EmrCluster();
        cluster.setInstanceCollectionType("INSTANCE_FLEET");
        cluster.setInstanceFleets(new ArrayList<>(List.of(fleets)));
        return cluster;
    }
}
