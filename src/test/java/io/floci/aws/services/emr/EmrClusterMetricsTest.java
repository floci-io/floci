package io.floci.aws.services.emr;

import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrClusterMetricsTest {

    private static final long PERIOD_START = 1796568300L;
    private static final ClusterStorage.OnClusterMetrics NO_NODE = ClusterStorage.OnClusterMetrics.NONE;

    // The ResourceManager's cluster metrics of a cluster of one core node running one MapReduce job, as measured on
    // emr-7.5.0, trimmed to what the metrics read.
    private static final String YARN = "{\"appsSubmitted\":2,\"appsCompleted\":1,\"appsPending\":0,"
            + "\"appsRunning\":1,\"appsFailed\":0,\"appsKilled\":0,\"reservedMB\":0,\"availableMB\":3072,"
            + "\"allocatedMB\":1024,\"containersAllocated\":1,\"containersReserved\":0,\"containersPending\":0,"
            + "\"totalMB\":4096,\"totalNodes\":1,\"lostNodes\":0,\"unhealthyNodes\":0,\"decommissionedNodes\":0,"
            + "\"rebootedNodes\":0,\"activeNodes\":1}";
    // Its NameNode's FSNamesystem bean, likewise.
    private static final String HDFS = "{\"NumLiveDataNodes\":1,\"NumDeadDataNodes\":0,\"MissingBlocks\":0,"
            + "\"CapacityTotal\":520525414400,\"CapacityUsed\":2207624,\"CapacityRemainingGB\":240.0,\"TotalLoad\":1,"
            + "\"PendingReplicationBlocks\":0,\"UnderReplicatedBlocks\":2,\"CorruptBlocks\":0,"
            + "\"PendingDeletionBlocks\":6}";
    // The file system counters of the wordcount job over S3, as its JobHistory server gave them.
    private static final String WORDCOUNT = "{\"id\":\"job_1796568459776_0002\",\"counterGroup\":[{"
            + "\"counterGroupName\":\"org.apache.hadoop.mapreduce.FileSystemCounter\",\"counter\":["
            + "{\"name\":\"FILE_BYTES_READ\",\"totalCounterValue\":238},"
            + "{\"name\":\"HDFS_BYTES_READ\",\"totalCounterValue\":92},"
            + "{\"name\":\"HDFS_BYTES_WRITTEN\",\"totalCounterValue\":0},"
            + "{\"name\":\"S3_BYTES_READ\",\"totalCounterValue\":52},"
            + "{\"name\":\"S3_BYTES_WRITTEN\",\"totalCounterValue\":62}]},"
            + "{\"counterGroupName\":\"org.apache.hadoop.mapreduce.TaskCounter\",\"counter\":["
            + "{\"name\":\"S3_BYTES_READ\",\"totalCounterValue\":1000}]}]}";

    @Test
    void aWaitingClusterWithNothingOnItIsIdleAndHasOnlyWhatFlociKnowsOfItWithoutANode() {
        Map<String, MetricDatum> datums = byName(EmrClusterMetrics.datums(cluster(group("MASTER", 1, 1),
                group("CORE", 1, 2)), false, NO_NODE, PERIOD_START));

        assertEquals(List.of("IsIdle", "CoreNodesRunning", "CoreNodesPending"), List.copyOf(datums.keySet()));
        assertDatum(datums.get("IsIdle"), "None", 1);
        assertDatum(datums.get("CoreNodesRunning"), "Count", 1);
        // Requested and not yet running, as while it resizes.
        assertDatum(datums.get("CoreNodesPending"), "Count", 1);
        for (MetricDatum datum : datums.values()) {
            assertEquals(List.of(new Dimension("JobFlowId", "j-METRICS")), datum.getDimensions());
            assertEquals(PERIOD_START, datum.getTimestamp());
        }
    }

    @Test
    void itIsNotIdleWhileFlociHasWorkOfItInHandOrYarnHasAnApplicationPendingOrRunning() {
        EmrCluster cluster = cluster(group("MASTER", 1, 1));
        assertEquals(0, byName(EmrClusterMetrics.datums(cluster, true, NO_NODE, PERIOD_START)).get("IsIdle")
                .getValue());
        assertEquals(0, byName(EmrClusterMetrics.datums(cluster, false, onCluster("{\"appsPending\":1}", null),
                PERIOD_START)).get("IsIdle").getValue());
        assertEquals(1, byName(EmrClusterMetrics.datums(cluster, false, onCluster("{\"appsCompleted\":3}", null),
                PERIOD_START)).get("IsIdle").getValue());
    }

    @Test
    void whatThePrimaryNodeSaysGivesTheYarnHdfsAndMapReduceMetrics() {
        ClusterStorage.OnClusterMetrics onCluster = new ClusterStorage.OnClusterMetrics(json(YARN),
                List.of(json("{\"state\":\"FINISHED\"}")),
                List.of(json("{\"state\":\"FINISHED\"}"), json("{\"state\":\"FINISHED\"}"),
                        json("{\"state\":\"FAILED\"}"), json("{\"state\":\"KILLED\"}")),
                List.of(json(WORDCOUNT), json(WORDCOUNT.replace("\"S3_", "\"S3A_"))), json(HDFS));

        Map<String, MetricDatum> datums = byName(EmrClusterMetrics.datums(cluster(group("MASTER", 1, 1)), false,
                onCluster, PERIOD_START));

        assertDatum(datums.get("IsIdle"), "None", 0);
        assertDatum(datums.get("AppsSubmitted"), "Count", 1);
        assertDatum(datums.get("AppsCompleted"), "Count", 2);
        assertDatum(datums.get("AppsFailed"), "Count", 1);
        assertDatum(datums.get("AppsKilled"), "Count", 1);
        assertDatum(datums.get("AppsRunning"), "Count", 1);
        assertDatum(datums.get("AppsPending"), "Count", 0);
        assertDatum(datums.get("ContainerAllocated"), "Count", 1);
        assertDatum(datums.get("ContainerPendingRatio"), "Count", 0);
        assertDatum(datums.get("MRTotalNodes"), "Count", 1);
        assertDatum(datums.get("MRActiveNodes"), "Count", 1);
        assertDatum(datums.get("MemoryTotalMB"), "Count", 4096);
        assertDatum(datums.get("MemoryAvailableMB"), "Count", 3072);
        assertDatum(datums.get("MemoryAllocatedMB"), "Count", 1024);
        assertDatum(datums.get("YARNMemoryAvailablePercentage"), "Percent", 75);
        // The s3 and s3a counters of both jobs, but none of another group's.
        assertDatum(datums.get("S3BytesRead"), "Count", 104);
        assertDatum(datums.get("S3BytesWritten"), "Count", 124);
        assertDatum(datums.get("HDFSBytesRead"), "Count", 184);
        assertDatum(datums.get("HDFSBytesWritten"), "Count", 0);
        assertDatum(datums.get("LiveDataNodes"), "Percent", 100);
        assertEquals(100.0 * 2207624 / 520525414400L, datums.get("HDFSUtilization").getValue(), 1e-12);
        assertDatum(datums.get("UnderReplicatedBlocks"), "Count", 2);
        assertDatum(datums.get("PendingDeletionBlocks"), "Count", 6);
        assertDatum(datums.get("DfsPendingReplicationBlocks"), "Count", 0);
        assertDatum(datums.get("TotalLoad"), "Count", 1);
        assertDatum(datums.get("CapacityRemainingGB"), "Count", 240);
        assertEquals(35, datums.size());
    }

    @Test
    void theRatiosFollowTheGuidesFormulasWhereTheirDenominatorIsZero() {
        Map<String, MetricDatum> none = byName(EmrClusterMetrics.datums(cluster(), false,
                onCluster("{\"containersPending\":3}", "{\"NumLiveDataNodes\":0,\"NumDeadDataNodes\":0}"),
                PERIOD_START));
        // "If ContainerAllocated = 0, then ContainerPendingRatio = ContainerPending."
        assertDatum(none.get("ContainerPendingRatio"), "Count", 3);
        assertDatum(none.get("YARNMemoryAvailablePercentage"), "Percent", 0);
        assertDatum(none.get("LiveDataNodes"), "Percent", 0);
        assertDatum(none.get("HDFSUtilization"), "Percent", 0);

        Map<String, MetricDatum> some = byName(EmrClusterMetrics.datums(cluster(), false,
                onCluster("{\"containersPending\":3,\"containersAllocated\":2}",
                        "{\"NumLiveDataNodes\":3,\"NumDeadDataNodes\":1}"), PERIOD_START));
        assertDatum(some.get("ContainerPendingRatio"), "Count", 1.5);
        assertDatum(some.get("LiveDataNodes"), "Percent", 75);
    }

    @Test
    void theNodeCountsAreOfItsInstanceGroupsThatExist() {
        Map<String, MetricDatum> groups = byName(EmrClusterMetrics.datums(cluster(group("MASTER", 2, 3),
                group("CORE", 2, 2), group("TASK", 1, 2), group("TASK", 3, 3), endedGroup("TASK", 0, 4)), false,
                NO_NODE, PERIOD_START));
        assertDatum(groups.get("CoreNodesPending"), "Count", 0);
        assertDatum(groups.get("TaskNodesRunning"), "Count", 4);
        assertDatum(groups.get("TaskNodesPending"), "Count", 1);
        assertDatum(groups.get("MultiMasterInstanceGroupNodesRunning"), "Count", 2);
        assertDatum(groups.get("MultiMasterInstanceGroupNodesRequested"), "Count", 3);
        assertEquals(200.0 / 3, groups.get("MultiMasterInstanceGroupNodesRunningPercentage").getValue(), 1e-12);
        assertEquals("Percent", groups.get("MultiMasterInstanceGroupNodesRunningPercentage").getUnit());

        // No task group, one primary node, and a cluster of instance fleets have none of theirs.
        Map<String, MetricDatum> single = byName(EmrClusterMetrics.datums(cluster(group("MASTER", 1, 1),
                group("CORE", 1, 1)), false, NO_NODE, PERIOD_START));
        assertFalse(single.containsKey("TaskNodesRunning"));
        assertFalse(single.containsKey("MultiMasterInstanceGroupNodesRunning"));
        EmrCluster fleets = cluster(group("CORE", 1, 1));
        fleets.setInstanceCollectionType("INSTANCE_FLEET");
        assertEquals(List.of("IsIdle"),
                List.copyOf(byName(EmrClusterMetrics.datums(fleets, false, NO_NODE, PERIOD_START)).keySet()));
    }

    @Test
    void aNodeWithoutYarnOrHdfsGivesNoneOfTheirMetrics() {
        Map<String, MetricDatum> hdfsOnly = byName(EmrClusterMetrics.datums(cluster(), false,
                onCluster(null, HDFS), PERIOD_START));
        assertTrue(hdfsOnly.containsKey("MissingBlocks"));
        assertFalse(hdfsOnly.containsKey("AppsRunning"));
        assertFalse(hdfsOnly.containsKey("S3BytesRead"));
        Map<String, MetricDatum> yarnOnly = byName(EmrClusterMetrics.datums(cluster(), false,
                onCluster(YARN, null), PERIOD_START));
        assertTrue(yarnOnly.containsKey("AppsRunning"));
        assertFalse(yarnOnly.containsKey("MissingBlocks"));
    }

    /** Jobs whose counters were not all read leave what MapReduce read and wrote unknown, and the rest as read. */
    @Test
    void countersNotAllReadLeaveTheBytesOut() {
        ClusterStorage.OnClusterMetrics missed = new ClusterStorage.OnClusterMetrics(json(YARN), List.of(), List.of(),
                null, json(HDFS));

        Map<String, MetricDatum> datums = byName(EmrClusterMetrics.datums(cluster(), false, missed, PERIOD_START));

        for (String bytes : List.of("S3BytesRead", "S3BytesWritten", "HDFSBytesRead", "HDFSBytesWritten")) {
            assertFalse(datums.containsKey(bytes), bytes);
        }
        assertTrue(datums.containsKey("AppsCompleted"));
        assertTrue(datums.containsKey("MemoryTotalMB"));
        assertTrue(datums.containsKey("MissingBlocks"));
    }

    private static final Function<String, Optional<Integer>> VCPUS = type -> Optional.ofNullable(
            Map.of("m5.xlarge", 4, "m5.2xlarge", 8).get(type));
    private static final long MINUTE = 1796568540L;
    private static final String REGION = "us-east-1";
    // The ResourceManager's memory and cores of a cluster of two nodes running a Spark step's three containers, as
    // measured on emr-7.5.0, trimmed to what the metrics read.
    private static final String YARN_CONTAINERS = "{\"allocatedMB\":5632,\"totalMB\":8192,"
            + "\"allocatedVirtualCores\":3,\"totalVirtualCores\":8}";
    // Two nodes, each given 4096 MB and four cores, using 3 GB and one and a half vCPUs between them.
    private static final EmrService.YarnNodes TWO_NODES = new EmrService.YarnNodes(4096, 4,
            new ClusterStorage.NodesInUse(2, 3072, 1.5));
    private static final Supplier<EmrService.YarnNodes> NOT_SAMPLED = () -> {
        throw new AssertionError("the nodes are sampled only where their metrics are published");
    };

    /** "These metrics are only available when managed scaling or auto-termination is enabled." */
    @Test
    void aClusterWithoutManagedScalingOrAutoTerminationHasNoCapacityMetrics() {
        EmrCluster cluster = cluster(group("CORE", 2, 2));
        cluster.setReleaseLabel("emr-7.5.0");

        assertEquals(List.of(), EmrClusterMetrics.capacity(cluster, REGION, VCPUS, PERIOD_START));
        // A policy its release does not have enables no auto-termination.
        cluster.setReleaseLabel("emr-6.0.0");
        cluster.setAutoTerminationPolicy("{}");
        assertEquals(List.of(), EmrClusterMetrics.capacity(cluster, REGION, VCPUS, PERIOD_START));
    }

    /**
     * Instance groups with auto-termination and no managed scaling policy have their capacity in nodes, the totals of
     * their core and task groups that have not ended; their nodes running are CoreNodesRunning and TaskNodesRunning.
     */
    @Test
    void instanceGroupsHaveTheirCapacityInNodesWithoutAManagedScalingPolicy() {
        EmrCluster cluster = cluster(group("MASTER", 1, 1), group("CORE", 2, 3), group("TASK", 1, 2),
                group("TASK", 3, 3), endedGroup("TASK", 0, 4));
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setAutoTerminationPolicy("{\"IdleTimeout\":3600}");

        List<MetricDatum> capacity = EmrClusterMetrics.capacity(cluster, REGION, VCPUS, PERIOD_START);

        Map<String, MetricDatum> byName = byName(capacity);
        assertEquals(List.of("TotalNodesRequested", "TotalNodesRunning", "CoreNodesRequested", "TaskNodesRequested"),
                List.copyOf(byName.keySet()));
        assertDatum(byName.get("TotalNodesRequested"), "Count", 8);
        assertDatum(byName.get("TotalNodesRunning"), "Count", 6);
        assertDatum(byName.get("CoreNodesRequested"), "Count", 3);
        assertDatum(byName.get("TaskNodesRequested"), "Count", 5);
        assertEquals(PERIOD_START, capacity.getFirst().getTimestamp());
        assertEquals(List.of(new Dimension("JobFlowId", "j-METRICS")), capacity.getFirst().getDimensions());
    }

    /** In vCPUs where the managed scaling policy's unit type is VCPU, and none where a type's vCPUs are not known. */
    @Test
    void instanceGroupsHaveTheirCapacityInVcpusWhereTheirPolicySaysSo() {
        EmrCluster cluster = cluster(group("MASTER", 1, 1, "m5.2xlarge"), group("CORE", 2, 2, "m5.xlarge"),
                group("TASK", 1, 2, "m5.2xlarge"));
        cluster.setManagedScalingPolicy("{\"ComputeLimits\":{\"UnitType\":\"VCPU\",\"MinimumCapacityUnits\":4,"
                + "\"MaximumCapacityUnits\":64}}");

        Map<String, MetricDatum> byName = byName(EmrClusterMetrics.capacity(cluster, REGION, VCPUS, PERIOD_START));

        assertDatum(byName.get("TotalVCPURequested"), "Count", 24);
        assertDatum(byName.get("TotalVCPURunning"), "Count", 16);
        assertDatum(byName.get("CoreVCPURequested"), "Count", 8);
        assertDatum(byName.get("CoreVCPURunning"), "Count", 8);
        assertDatum(byName.get("TaskVCPURequested"), "Count", 16);
        assertDatum(byName.get("TaskVCPURunning"), "Count", 8);
        assertEquals(6, byName.size());

        cluster.getInstanceGroups().add(group("TASK", 1, 1, "x9.unknown"));
        assertEquals(List.of(), EmrClusterMetrics.capacity(cluster, REGION, VCPUS, PERIOD_START));
    }

    /** Instance fleets have theirs in units: their target capacities requested, their provisioned ones running. */
    @Test
    void instanceFleetsHaveTheirCapacityInUnits() {
        EmrCluster cluster = cluster();
        cluster.setInstanceCollectionType("INSTANCE_FLEET");
        cluster.setManagedScalingPolicy("{\"ComputeLimits\":{\"UnitType\":\"InstanceFleetUnits\","
                + "\"MinimumCapacityUnits\":2,\"MaximumCapacityUnits\":20}}");
        cluster.getInstanceFleets().addAll(List.of(fleet("MASTER", 1, 0, 1, 0), fleet("CORE", 4, 2, 4, 1),
                fleet("TASK", 0, 6, 0, 3)));

        Map<String, MetricDatum> byName = byName(EmrClusterMetrics.capacity(cluster, REGION, VCPUS, PERIOD_START));

        assertDatum(byName.get("TotalUnitsRequested"), "Count", 12);
        assertDatum(byName.get("TotalUnitsRunning"), "Count", 8);
        assertDatum(byName.get("CoreUnitsRequested"), "Count", 6);
        assertDatum(byName.get("CoreUnitsRunning"), "Count", 5);
        assertDatum(byName.get("TaskUnitsRequested"), "Count", 6);
        assertDatum(byName.get("TaskUnitsRunning"), "Count", 3);
        assertEquals(6, byName.size());
    }

    /**
     * Auto-termination's one-minute metrics, for a cluster whose policy its release has: AutoTerminationIsClusterIdle,
     * and TotalNotebookKernels from 6.4.0, stamped with the minute.
     */
    @Test
    void autoTerminationsMetricsSayWhetherTheClusterIsIdleAndItsNotebookKernels() {
        EmrCluster cluster = cluster(group("MASTER", 1, 1));
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setAutoTerminationPolicy("{}");

        List<MetricDatum> idle = EmrClusterMetrics.autoTermination(cluster, REGION, false, 2, MINUTE);
        Map<String, MetricDatum> byName = byName(idle);
        assertDatum(byName.get("AutoTerminationIsClusterIdle"), "None", 1);
        assertDatum(byName.get("TotalNotebookKernels"), "Count", 2);
        assertEquals(MINUTE, idle.getFirst().getTimestamp());
        assertDatum(byName(EmrClusterMetrics.autoTermination(cluster, REGION, true, 0, MINUTE))
                .get("AutoTerminationIsClusterIdle"), "None", 0);

        cluster.setReleaseLabel("emr-6.3.0");
        assertEquals(List.of("AutoTerminationIsClusterIdle"),
                List.copyOf(byName(EmrClusterMetrics.autoTermination(cluster, REGION, false, 2, MINUTE)).keySet()));
        cluster.setReleaseLabel("emr-6.0.0");
        assertEquals(List.of(), EmrClusterMetrics.autoTermination(cluster, REGION, false, 2, MINUTE));
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setAutoTerminationPolicy(null);
        assertEquals(List.of(), EmrClusterMetrics.autoTermination(cluster, REGION, false, 2, MINUTE));
    }

    /**
     * Whether the release has auto-termination is as the Region the cluster is in has it, the one it is found in where
     * it was stored without one.
     */
    @Test
    void aClusterHasAutoTerminationsMetricsAsItsRegionHasAutoTermination() {
        EmrCluster cluster = cluster(group("CORE", 1, 1));
        cluster.setReleaseLabel("emr-6.5.0");
        cluster.setAutoTerminationPolicy("{}");

        assertEquals(List.of("AutoTerminationIsClusterIdle", "TotalNotebookKernels"),
                List.copyOf(byName(EmrClusterMetrics.autoTermination(cluster, REGION, false, 0, MINUTE)).keySet()));
        assertEquals(List.of(), EmrClusterMetrics.autoTermination(cluster, "ap-southeast-4", false, 0, MINUTE));
        assertEquals(List.of(), EmrClusterMetrics.capacity(cluster, "ap-southeast-4", VCPUS, PERIOD_START));
    }

    /**
     * With managed scaling, its capacity metrics, CoreNodesRunning and TaskNodesRunning among them in nodes, and the
     * usage metrics the guide lists are those of each minute, and the others stay at five minutes.
     */
    @Test
    void managedScalingsCapacityAndUsageMetricsAreThoseOfEachMinute() {
        EmrCluster cluster = cluster(group("MASTER", 1, 1), group("CORE", 2, 3), group("TASK", 1, 1));
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setManagedScalingPolicy("{\"ComputeLimits\":{\"UnitType\":\"Instances\","
                + "\"MinimumCapacityUnits\":2,\"MaximumCapacityUnits\":10}}");
        List<MetricDatum> datums = EmrClusterMetrics.datums(cluster, false, onCluster(YARN, HDFS), MINUTE);
        List<MetricDatum> capacity = EmrClusterMetrics.capacity(cluster, REGION, VCPUS, MINUTE);

        List<String> minute = names(EmrClusterMetrics.managedScaling(datums, capacity, true));
        List<String> fiveMinutes = names(EmrClusterMetrics.managedScaling(datums, capacity, false));

        assertEquals(Set.of("IsIdle", "CoreNodesRunning", "TaskNodesRunning", "ContainerAllocated",
                "ContainerPending", "ContainerPendingRatio", "AppsCompleted", "AppsPending", "AppsRunning",
                "MRActiveNodes", "MemoryAvailableMB", "YARNMemoryAvailablePercentage", "HDFSUtilization",
                "TotalNodesRequested", "TotalNodesRunning", "CoreNodesRequested", "TaskNodesRequested"),
                Set.copyOf(minute));
        assertEquals(minute.size(), Set.copyOf(minute).size());
        assertTrue(fiveMinutes.containsAll(List.of("CoreNodesPending", "TaskNodesPending", "ContainerReserved",
                "AppsFailed", "AppsKilled", "AppsSubmitted", "MemoryTotalMB", "LiveDataNodes", "MissingBlocks")),
                fiveMinutes.toString());
        assertTrue(Collections.disjoint(minute, fiveMinutes));
    }

    /** In vCPUs, the nodes running are not capacity metrics, and stay at five minutes with the other node counts. */
    @Test
    void inVcpusTheNodesRunningStayAtFiveMinutes() {
        EmrCluster cluster = cluster(group("CORE", 2, 2, "m5.xlarge"));
        cluster.setManagedScalingPolicy("{\"ComputeLimits\":{\"UnitType\":\"VCPU\",\"MinimumCapacityUnits\":4,"
                + "\"MaximumCapacityUnits\":64}}");
        List<MetricDatum> datums = EmrClusterMetrics.datums(cluster, false, NO_NODE, MINUTE);
        List<MetricDatum> capacity = EmrClusterMetrics.capacity(cluster, REGION, VCPUS, MINUTE);

        assertEquals(List.of("IsIdle", "TotalVCPURequested", "TotalVCPURunning", "CoreVCPURequested",
                "CoreVCPURunning"), names(EmrClusterMetrics.managedScaling(datums, capacity, true)));
        assertEquals(List.of("CoreNodesRunning", "CoreNodesPending"),
                names(EmrClusterMetrics.managedScaling(datums, capacity, false)));
    }

    /**
     * From emr-7.5.0, all eight, each the resources over the minute's seconds: the containers' as YARN allocates them
     * of its total, and the nodes' as they use them of what Floci gives each.
     */
    @Test
    void fromEmr750TheYarnContainersAndNodesHaveAllEightOverTheMinute() {
        EmrCluster cluster = cluster(group("CORE", 1, 1), group("TASK", 1, 1));
        cluster.setReleaseLabel("emr-7.5.0");

        List<MetricDatum> datums = EmrClusterMetrics.yarnSeconds(cluster, json(YARN_CONTAINERS), () -> TWO_NODES,
                MINUTE, 60);

        Map<String, MetricDatum> byName = byName(datums);
        assertEquals(8, byName.size());
        assertDatum(byName.get("YarnContainersUsedMemoryGBSeconds"), "None", 5.5 * 60);
        assertDatum(byName.get("YarnContainersTotalMemoryGBSeconds"), "None", 8 * 60);
        assertDatum(byName.get("YarnContainersUsedVCPUSeconds"), "None", 3 * 60);
        assertDatum(byName.get("YarnContainersTotalVCPUSeconds"), "None", 8 * 60);
        assertDatum(byName.get("YarnNodesUsedMemoryGBSeconds"), "None", 3 * 60);
        assertDatum(byName.get("YarnNodesTotalMemoryGBSeconds"), "None", 8 * 60);
        assertDatum(byName.get("YarnNodesUsedVCPUSeconds"), "None", 1.5 * 60);
        assertDatum(byName.get("YarnNodesTotalVCPUSeconds"), "None", 8 * 60);
        for (MetricDatum datum : datums) {
            assertEquals(MINUTE, datum.getTimestamp(), datum.getMetricName());
            assertEquals(List.of(new Dimension("JobFlowId", "j-METRICS")), datum.getDimensions());
        }
    }

    /**
     * Before emr-7.5.0, the four of emr-7.3.0, "Available to release label 7.3.0 and higher"; before that, none, and
     * the nodes are not sampled.
     */
    @Test
    void emr730HasTheFourOfItsReleaseAndAnEarlierReleaseNone() {
        EmrCluster cluster = cluster(group("CORE", 2, 2));
        cluster.setReleaseLabel("emr-7.3.0");

        assertEquals(List.of("YarnContainersUsedMemoryGBSeconds", "YarnContainersTotalMemoryGBSeconds",
                "YarnNodesUsedVCPUSeconds", "YarnNodesTotalVCPUSeconds"),
                names(EmrClusterMetrics.yarnSeconds(cluster, json(YARN_CONTAINERS), () -> TWO_NODES, MINUTE, 60)));

        cluster.setReleaseLabel("emr-7.2.0");
        assertEquals(List.of(), EmrClusterMetrics.yarnSeconds(cluster, json(YARN_CONTAINERS), NOT_SAMPLED, MINUTE,
                60));
    }

    /** With no YARN on a node, none; where what the nodes use could not be read, the containers' alone. */
    @Test
    void withoutYarnNoneAndWithoutWhatTheNodesUseTheContainersAlone() {
        EmrCluster cluster = cluster(group("CORE", 2, 2));
        cluster.setReleaseLabel("emr-7.5.0");

        assertEquals(List.of(), EmrClusterMetrics.yarnSeconds(cluster, null, NOT_SAMPLED, MINUTE, 60));
        assertEquals(List.of("YarnContainersUsedMemoryGBSeconds", "YarnContainersTotalMemoryGBSeconds",
                "YarnContainersUsedVCPUSeconds", "YarnContainersTotalVCPUSeconds"),
                names(EmrClusterMetrics.yarnSeconds(cluster, json(YARN_CONTAINERS), () -> null, MINUTE, 60)));
    }

    private static List<String> names(List<MetricDatum> datums) {
        return datums.stream().map(MetricDatum::getMetricName).toList();
    }

    private static EmrInstanceGroup group(String type, int running, int requested, String instanceType) {
        EmrInstanceGroup group = group(type, running, requested);
        group.setInstanceType(instanceType);
        return group;
    }

    private static EmrInstanceFleet fleet(String type, int onDemand, int spot, int provisionedOnDemand,
                                          int provisionedSpot) {
        EmrInstanceFleet fleet = new EmrInstanceFleet();
        fleet.setInstanceFleetType(type);
        fleet.setTargetOnDemandCapacity(onDemand);
        fleet.setTargetSpotCapacity(spot);
        fleet.setProvisionedOnDemandCapacity(provisionedOnDemand);
        fleet.setProvisionedSpotCapacity(provisionedSpot);
        fleet.setState("RUNNING");
        return fleet;
    }

    private static ClusterStorage.OnClusterMetrics onCluster(String yarn, String hdfs) {
        return new ClusterStorage.OnClusterMetrics(yarn == null ? null : json(yarn), List.of(), List.of(), List.of(),
                hdfs == null ? null : json(hdfs));
    }

    private static EmrCluster cluster(EmrInstanceGroup... groups) {
        EmrCluster cluster = new EmrCluster();
        cluster.setId("j-METRICS");
        cluster.setInstanceCollectionType("INSTANCE_GROUP");
        cluster.getInstanceGroups().addAll(List.of(groups));
        return cluster;
    }

    private static EmrInstanceGroup group(String type, int running, int requested) {
        EmrInstanceGroup group = new EmrInstanceGroup();
        group.setInstanceGroupType(type);
        group.setRunningInstanceCount(running);
        group.setRequestedInstanceCount(requested);
        group.setState("RUNNING");
        return group;
    }

    private static EmrInstanceGroup endedGroup(String type, int running, int requested) {
        EmrInstanceGroup group = group(type, running, requested);
        group.setState("ENDED");
        return group;
    }

    private static Map<String, MetricDatum> byName(List<MetricDatum> datums) {
        Map<String, MetricDatum> byName = new LinkedHashMap<>();
        for (MetricDatum datum : datums) {
            assertNull(byName.put(datum.getMetricName(), datum), datum.getMetricName());
        }
        return byName;
    }

    private static void assertDatum(MetricDatum datum, String unit, double value) {
        assertEquals(unit, datum.getUnit(), datum.getMetricName());
        assertEquals(value, datum.getValue(), 1e-9, datum.getMetricName());
    }

    private static JsonNode json(String text) {
        return EmrService.SNAPSHOT_MAPPER.readTree(text);
    }
}
