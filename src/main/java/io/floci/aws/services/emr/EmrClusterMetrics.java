package io.floci.aws.services.emr;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A cluster's metrics as EMR reports them to CloudWatch, under {@value #NAMESPACE} by its {@value #DIMENSION}, as the
 * Management Guide's "Metrics reported by Amazon EMR in CloudWatch" lists them for clusters running Hadoop 2.x:
 * "All Amazon EMR clusters automatically send metrics in five-minute intervals." Those of its instance groups, and
 * whether it is idle, come from what Floci knows of it; those of YARN, HDFS and MapReduce from what its primary node
 * says of itself ({@link ClusterStorage.OnClusterMetrics}), where it runs them, and are left out where it does not.
 *
 * <p>The applications that completed, failed, were killed or were submitted, and the bytes MapReduce jobs read and
 * wrote, are counted for the five minutes each datapoint stands for: the CloudWatch user guide's OTel enrichment page
 * types these as sums, with delta temporality, and the others as histograms, so Floci reads them as what happened in
 * the period, and the others as what the cluster stood at when it was looked at. The Management Guide does not say
 * what {@code LiveDataNodes} is a percentage of: Floci's reading is of the DataNodes the NameNode knows, live or dead.
 */
final class EmrClusterMetrics {

    static final String NAMESPACE = "AWS/ElasticMapReduce";
    /** "The same as cluster ID, which is the unique identifier of a cluster in the form j-XXXXXXXXXXXXX." */
    static final String DIMENSION = "JobFlowId";
    /** "Metrics are updated every five minutes ... This interval is not configurable." */
    static final Duration PERIOD = Duration.ofMinutes(5);

    private static final String COUNT = "Count";
    private static final String PERCENT = "Percent";
    // The guide's unit for IsIdle is "Boolean", which is not one of CloudWatch's; its 0 or 1 has none.
    private static final String NONE = "None";
    // YARN's memory is in MB, of which a GB is 1024.
    private static final double MB_PER_GB = 1024;
    private static final String FILE_SYSTEM_COUNTERS = "org.apache.hadoop.mapreduce.FileSystemCounter";
    // The file systems of Amazon S3, by the schemes their counters are named after: EMRFS's s3, and s3a and s3n.
    private static final List<String> S3_SCHEMES = List.of("S3", "S3A", "S3N");
    private static final Set<String> GROUPS_ENDED = Set.of("TERMINATED", "ENDED");
    private static final String NODES = "Nodes";
    private static final String VCPU = "VCPU";
    /**
     * The usage metrics "published at a higher resolution with data at a one-minute granularity when managed scaling is
     * enabled for a cluster", as the Management Guide's "Understanding managed scaling metrics" lists them.
     */
    private static final Set<String> MANAGED_SCALING_USAGE = Set.of("AppsCompleted", "AppsPending", "AppsRunning",
            "ContainerAllocated", "ContainerPending", "ContainerPendingRatio", "HDFSUtilization", "IsIdle",
            "MemoryAvailableMB", "MRActiveNodes", "YARNMemoryAvailablePercentage");
    // The capacity metrics of nodes running, which the node counts give.
    private static final List<String> NODES_RUNNING = List.of("CoreNodesRunning", "TaskNodesRunning");

    private EmrClusterMetrics() {
    }

    /**
     * The cluster's metrics for the five minutes from {@code timestampSeconds}: {@code working} where Floci has a step,
     * a notebook execution or a session of it in hand, and {@code onCluster} what its primary node says of itself.
     */
    static List<MetricDatum> datums(EmrCluster cluster, boolean working, ClusterStorage.OnClusterMetrics onCluster,
                                    long timestampSeconds) {
        Datums datums = new Datums(dimensions(cluster), timestampSeconds);
        JsonNode yarn = onCluster.yarn();
        // "It is set to 1 if no tasks are running and no jobs are running, and set to 0 otherwise."
        boolean yarnWorking = yarn != null
                && JsonNodes.asLong(yarn.path("appsPending"), 0) + JsonNodes.asLong(yarn.path("appsRunning"), 0) > 0;
        datums.add("IsIdle", NONE, working || yarnWorking ? 0 : 1);
        nodes(cluster, datums);
        if (yarn != null) {
            yarn(yarn, onCluster, datums);
        }
        if (onCluster.hdfs() != null) {
            hdfs(onCluster.hdfs(), datums);
        }
        return datums.list;
    }

    /**
     * The capacity metrics of the cluster in {@code region} for the five minutes from {@code timestampSeconds}, which
     * "are only available when managed scaling or auto-termination is enabled": in units for a cluster of instance
     * fleets, and for one of instance groups in nodes, or in vCPUs where its ManagedScalingPolicy's unit type is VCPU,
     * an instance type's vCPUs being {@code vcpus}' count of them. What is requested is the capacity the cluster asks
     * for, as managed scaling sets it, and what is running is what runs. Floci's readings: the totals are of its core
     * and task nodes, as managed scaling's "limit only applies to the core and task nodes"; the core and task ones are
     * left out where it has no such group or fleet, as its CoreNodesRunning and TaskNodesRunning are; nodes where it
     * has no ManagedScalingPolicy; and none in vCPUs where an instance type's vCPUs are not known.
     */
    static List<MetricDatum> capacity(EmrCluster cluster, String region, Function<String, Optional<Integer>> vcpus,
                                      long timestampSeconds) {
        if (cluster.getManagedScalingPolicy() == null && !EmrClusterLifecycle.endsWhenIdle(cluster, region)) {
            return List.of();
        }
        boolean fleets = "INSTANCE_FLEET".equals(cluster.getInstanceCollectionType());
        String unit = fleets ? "Units" : VCPU.equals(unitType(cluster)) ? VCPU : NODES;
        Capacity core = null;
        Capacity task = null;
        if (fleets) {
            for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
                if (ended(fleet.getState())) {
                    continue;
                }
                Capacity units = new Capacity(fleet.getTargetOnDemandCapacity() + fleet.getTargetSpotCapacity(),
                        fleet.getProvisionedOnDemandCapacity() + fleet.getProvisionedSpotCapacity());
                switch (typeOf(fleet.getInstanceFleetType())) {
                    case "CORE" -> core = Capacity.plus(core, units);
                    case "TASK" -> task = Capacity.plus(task, units);
                    default -> {
                    }
                }
            }
        } else {
            for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
                String type = typeOf(group.getInstanceGroupType());
                if (ended(group.getState()) || !"CORE".equals(type) && !"TASK".equals(type)) {
                    continue;
                }
                int each = 1;
                if (VCPU.equals(unit)) {
                    Optional<Integer> known = vcpus.apply(group.getInstanceType());
                    if (known.isEmpty()) {
                        return List.of();
                    }
                    each = known.get();
                }
                Capacity nodes = new Capacity(group.getRequestedInstanceCount() * each,
                        group.getRunningInstanceCount() * each);
                if ("CORE".equals(type)) {
                    core = Capacity.plus(core, nodes);
                } else {
                    task = Capacity.plus(task, nodes);
                }
            }
        }
        Datums datums = new Datums(dimensions(cluster), timestampSeconds);
        Capacity total = Capacity.plus(Capacity.plus(new Capacity(0, 0), core), task);
        datums.add("Total" + unit + "Requested", COUNT, total.requested());
        datums.add("Total" + unit + "Running", COUNT, total.running());
        roleCapacity("Core", core, unit, datums);
        roleCapacity("Task", task, unit, datums);
        return datums.list;
    }

    /**
     * Of a cluster's metrics and its {@link #capacity} ones, those its managed scaling publishes at a one-minute
     * granularity where {@code everyMinute}, and otherwise the others, which stay at five minutes: the capacity
     * metrics, "only available when managed scaling is enabled", CoreNodesRunning and TaskNodesRunning among them where
     * the capacity is in nodes, and the usage metrics the guide lists, all "published at one-minute intervals".
     */
    static List<MetricDatum> managedScaling(List<MetricDatum> datums, List<MetricDatum> capacity,
                                            boolean everyMinute) {
        Set<String> eachMinute = new HashSet<>(MANAGED_SCALING_USAGE);
        capacity.forEach(datum -> eachMinute.add(datum.getMetricName()));
        if (eachMinute.contains("Total" + NODES + "Requested")) {
            eachMinute.addAll(NODES_RUNNING);
        }
        List<MetricDatum> selected = new ArrayList<>();
        for (List<MetricDatum> list : List.of(datums, capacity)) {
            list.stream().filter(datum -> eachMinute.contains(datum.getMetricName()) == everyMinute)
                    .forEach(selected::add);
        }
        return selected;
    }

    /**
     * The resources of the cluster's YARN containers and nodes "for the publishing period", the {@code seconds} from
     * {@code timestampSeconds}, which the managed scaling metrics' list has from emr-7.3.0 and emr-7.5.0, from the
     * cluster metrics of its ResourceManager, {@code yarn}, where it runs one, and what its {@code nodes} use.
     * Floci's readings, as the guide gives no more than a line each: what is consumed of the containers is what YARN
     * allocated them, which is what YARN's own memory-seconds count; a node's total is what Floci gives it, the memory
     * and virtual cores its NodeManager offers the containers, its node sharing the machine; and its consumption is its
     * container's, as Docker counts it, since a NodeManager in a container reads the machine's own. A node counts from
     * when it runs, before its NodeManager has registered with YARN, as the totals include "the time window when yarn
     * is not ready". Neither unit, "GB * seconds" or "VCPU * seconds", is one of CloudWatch's, so they have none.
     */
    static List<MetricDatum> yarnSeconds(EmrCluster cluster, JsonNode yarn, Supplier<EmrService.YarnNodes> nodes,
                                         long timestampSeconds, long seconds) {
        String release = cluster.getReleaseLabel();
        if (yarn == null || !EmrService.releaseAtLeast(release, 7, 3, 0)) {
            return List.of();
        }
        boolean from750 = EmrService.releaseAtLeast(release, 7, 5, 0);
        Datums datums = new Datums(dimensions(cluster), timestampSeconds);
        datums.add("YarnContainersUsedMemoryGBSeconds", NONE,
                JsonNodes.asLong(yarn.path("allocatedMB"), 0) / MB_PER_GB * seconds);
        datums.add("YarnContainersTotalMemoryGBSeconds", NONE,
                JsonNodes.asLong(yarn.path("totalMB"), 0) / MB_PER_GB * seconds);
        if (from750) {
            datums.add("YarnContainersUsedVCPUSeconds", NONE,
                    JsonNodes.asLong(yarn.path("allocatedVirtualCores"), 0) * seconds);
            datums.add("YarnContainersTotalVCPUSeconds", NONE,
                    JsonNodes.asLong(yarn.path("totalVirtualCores"), 0) * seconds);
        }
        EmrService.YarnNodes running = nodes.get();
        if (running != null) {
            ClusterStorage.NodesInUse inUse = running.inUse();
            if (from750) {
                datums.add("YarnNodesUsedMemoryGBSeconds", NONE, inUse.memoryMb() / MB_PER_GB * seconds);
                datums.add("YarnNodesTotalMemoryGBSeconds", NONE,
                        (double) running.memoryMb() * inUse.running() / MB_PER_GB * seconds);
            }
            datums.add("YarnNodesUsedVCPUSeconds", NONE, inUse.vcpus() * seconds);
            datums.add("YarnNodesTotalVCPUSeconds", NONE, (double) running.vcores() * inUse.running() * seconds);
        }
        return datums.list;
    }

    // The capacity of the core or the task nodes, where the cluster has them; their nodes running are those its
    // CoreNodesRunning and TaskNodesRunning count already.
    private static void roleCapacity(String role, Capacity capacity, String unit, Datums datums) {
        if (capacity == null) {
            return;
        }
        datums.add(role + unit + "Requested", COUNT, capacity.requested());
        if (!NODES.equals(unit)) {
            datums.add(role + unit + "Running", COUNT, capacity.running());
        }
    }

    // The unit type of the cluster's ManagedScalingPolicy, as its ComputeLimits give it; null where it has none.
    private static String unitType(EmrCluster cluster) {
        if (cluster.getManagedScalingPolicy() == null) {
            return null;
        }
        JsonNode unitType = EmrService.SNAPSHOT_MAPPER.readTree(cluster.getManagedScalingPolicy())
                .path("ComputeLimits").path("UnitType");
        return unitType.isString() ? unitType.asString() : null;
    }

    /** Whether an instance group or fleet in that state has ended. */
    static boolean ended(String state) {
        return state != null && GROUPS_ENDED.contains(state);
    }

    // An instance group's or fleet's type, "" where it has none.
    private static String typeOf(String type) {
        return type == null ? "" : type;
    }

    // Capacity requested and running, of the instance groups or fleets of one type, in nodes, vCPUs or units.
    private record Capacity(long requested, long running) {

        // Those so far, null where there are none yet, with more.
        private static Capacity plus(Capacity sum, Capacity added) {
            if (added == null) {
                return sum;
            }
            return sum == null ? added : new Capacity(sum.requested + added.requested, sum.running + added.running);
        }

        // Requested and not yet running, as while a resize adds nodes.
        private long pending() {
            return Math.max(0, requested - running);
        }
    }

    /**
     * The one-minute metrics of the cluster in {@code region} for the minute from {@code minuteSeconds}, which "Amazon
     * EMR emits ... when you enable auto-termination", where its AutoTerminationPolicy ends it once idle in that Region
     * ({@link EmrClusterLifecycle#endsWhenIdle}): AutoTerminationIsClusterIdle, 0 where it is {@code inUse} and 1
     * where it is idle; and from 6.4.0 TotalNotebookKernels, "The total number of running and idle notebook kernels on
     * the cluster", Floci's reading of which is its {@code notebookExecutions} running. None where whether it is in use
     * is not known, its primary node not having answered the look at it: "If a cluster becomes unreachable, no metrics
     * are reported until the cluster becomes available again."
     */
    static List<MetricDatum> autoTermination(EmrCluster cluster, String region, Boolean inUse, int notebookExecutions,
                                             long minuteSeconds) {
        if (inUse == null || !EmrClusterLifecycle.endsWhenIdle(cluster, region)) {
            return List.of();
        }
        Datums datums = new Datums(dimensions(cluster), minuteSeconds);
        datums.add("AutoTerminationIsClusterIdle", NONE, inUse ? 0 : 1);
        // "This metric is only available for Amazon EMR versions 6.4.0 and later."
        if (EmrService.releaseAtLeast(cluster.getReleaseLabel(), 6, 4, 0)) {
            datums.add("TotalNotebookKernels", COUNT, notebookExecutions);
        }
        return datums.list;
    }

    private static List<Dimension> dimensions(EmrCluster cluster) {
        return List.of(new Dimension(DIMENSION, cluster.getId()));
    }

    // "Data points for this metric are reported only when a corresponding instance group exists": a cluster of
    // instance fleets has none. The MultiMaster ones count the primary nodes of a cluster with more than one.
    private static void nodes(EmrCluster cluster, Datums datums) {
        if ("INSTANCE_FLEET".equals(cluster.getInstanceCollectionType())) {
            return;
        }
        Capacity core = null;
        Capacity task = null;
        Capacity primary = null;
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            if (ended(group.getState())) {
                continue;
            }
            Capacity nodes = new Capacity(group.getRequestedInstanceCount(), group.getRunningInstanceCount());
            switch (typeOf(group.getInstanceGroupType())) {
                case "CORE" -> core = Capacity.plus(core, nodes);
                case "TASK" -> task = Capacity.plus(task, nodes);
                case "MASTER" -> primary = Capacity.plus(primary, nodes);
                default -> {
                }
            }
        }
        if (core != null) {
            datums.add("CoreNodesRunning", COUNT, core.running());
            datums.add("CoreNodesPending", COUNT, core.pending());
        }
        if (task != null) {
            datums.add("TaskNodesRunning", COUNT, task.running());
            datums.add("TaskNodesPending", COUNT, task.pending());
        }
        if (primary != null && primary.requested() > 1) {
            datums.add("MultiMasterInstanceGroupNodesRunning", COUNT, primary.running());
            datums.add("MultiMasterInstanceGroupNodesRequested", COUNT, primary.requested());
            datums.add("MultiMasterInstanceGroupNodesRunningPercentage", PERCENT,
                    100.0 * primary.running() / primary.requested());
        }
    }

    // From the ResourceManager's cluster metrics, its applications of the period, and its MapReduce jobs' counters.
    private static void yarn(JsonNode yarn, ClusterStorage.OnClusterMetrics onCluster, Datums datums) {
        long allocated = JsonNodes.asLong(yarn.path("containersAllocated"), 0);
        long pending = JsonNodes.asLong(yarn.path("containersPending"), 0);
        datums.add("ContainerAllocated", COUNT, allocated);
        datums.add("ContainerReserved", COUNT, JsonNodes.asLong(yarn.path("containersReserved"), 0));
        datums.add("ContainerPending", COUNT, pending);
        // "If ContainerAllocated = 0, then ContainerPendingRatio = ContainerPending."
        datums.add("ContainerPendingRatio", COUNT, allocated == 0 ? pending : (double) pending / allocated);
        datums.add("AppsCompleted", COUNT, ended(onCluster.ended(), "FINISHED"));
        datums.add("AppsFailed", COUNT, ended(onCluster.ended(), "FAILED"));
        datums.add("AppsKilled", COUNT, ended(onCluster.ended(), "KILLED"));
        datums.add("AppsPending", COUNT, JsonNodes.asLong(yarn.path("appsPending"), 0));
        datums.add("AppsRunning", COUNT, JsonNodes.asLong(yarn.path("appsRunning"), 0));
        datums.add("AppsSubmitted", COUNT, onCluster.submitted().size());
        datums.add("MRTotalNodes", COUNT, JsonNodes.asLong(yarn.path("totalNodes"), 0));
        datums.add("MRActiveNodes", COUNT, JsonNodes.asLong(yarn.path("activeNodes"), 0));
        datums.add("MRLostNodes", COUNT, JsonNodes.asLong(yarn.path("lostNodes"), 0));
        datums.add("MRUnhealthyNodes", COUNT, JsonNodes.asLong(yarn.path("unhealthyNodes"), 0));
        datums.add("MRDecommissionedNodes", COUNT, JsonNodes.asLong(yarn.path("decommissionedNodes"), 0));
        datums.add("MRRebootedNodes", COUNT, JsonNodes.asLong(yarn.path("rebootedNodes"), 0));
        long total = JsonNodes.asLong(yarn.path("totalMB"), 0);
        long available = JsonNodes.asLong(yarn.path("availableMB"), 0);
        datums.add("MemoryTotalMB", COUNT, total);
        datums.add("MemoryReservedMB", COUNT, JsonNodes.asLong(yarn.path("reservedMB"), 0));
        datums.add("MemoryAvailableMB", COUNT, available);
        datums.add("MemoryAllocatedMB", COUNT, JsonNodes.asLong(yarn.path("allocatedMB"), 0));
        // "YARNMemoryAvailablePercentage = MemoryAvailableMB / MemoryTotalMB": none available of none.
        datums.add("YARNMemoryAvailablePercentage", PERCENT, total == 0 ? 0 : 100.0 * available / total);
        // "This metric aggregates MapReduce jobs only, and does not apply for other workloads on Amazon EMR." Where not
        // every job's counters could be read, what the jobs read and wrote is not known, and left out.
        if (onCluster.jobCounters() == null) {
            return;
        }
        long s3Read = 0;
        long s3Written = 0;
        for (String scheme : S3_SCHEMES) {
            s3Read += counted(onCluster.jobCounters(), scheme + "_BYTES_READ");
            s3Written += counted(onCluster.jobCounters(), scheme + "_BYTES_WRITTEN");
        }
        datums.add("S3BytesWritten", COUNT, s3Written);
        datums.add("S3BytesRead", COUNT, s3Read);
        datums.add("HDFSBytesRead", COUNT, counted(onCluster.jobCounters(), "HDFS_BYTES_READ"));
        datums.add("HDFSBytesWritten", COUNT, counted(onCluster.jobCounters(), "HDFS_BYTES_WRITTEN"));
    }

    // The applications that ended in the period in that state, as the ResourceManager gives it.
    private static long ended(List<JsonNode> applications, String state) {
        return applications.stream().filter(app -> state.equals(JsonNodes.asText(app.path("state"), ""))).count();
    }

    // The total of a file system counter over the jobs of the period.
    private static long counted(List<JsonNode> jobCounters, String name) {
        long total = 0;
        for (JsonNode job : jobCounters) {
            for (JsonNode group : job.path("counterGroup")) {
                if (!FILE_SYSTEM_COUNTERS.equals(JsonNodes.asText(group.path("counterGroupName"), ""))) {
                    continue;
                }
                for (JsonNode counter : group.path("counter")) {
                    if (name.equals(JsonNodes.asText(counter.path("name"), ""))) {
                        total += JsonNodes.asLong(counter.path("totalCounterValue"), 0);
                    }
                }
            }
        }
        return total;
    }

    // From the NameNode's FSNamesystem bean.
    private static void hdfs(JsonNode bean, Datums datums) {
        long live = JsonNodes.asLong(bean.path("NumLiveDataNodes"), 0);
        long dead = JsonNodes.asLong(bean.path("NumDeadDataNodes"), 0);
        datums.add("LiveDataNodes", PERCENT, live + dead == 0 ? 0 : 100.0 * live / (live + dead));
        long capacity = JsonNodes.asLong(bean.path("CapacityTotal"), 0);
        datums.add("HDFSUtilization", PERCENT,
                capacity == 0 ? 0 : 100.0 * JsonNodes.asLong(bean.path("CapacityUsed"), 0) / capacity);
        datums.add("MissingBlocks", COUNT, JsonNodes.asLong(bean.path("MissingBlocks"), 0));
        datums.add("CorruptBlocks", COUNT, JsonNodes.asLong(bean.path("CorruptBlocks"), 0));
        datums.add("TotalLoad", COUNT, JsonNodes.asLong(bean.path("TotalLoad"), 0));
        datums.add("PendingDeletionBlocks", COUNT, JsonNodes.asLong(bean.path("PendingDeletionBlocks"), 0));
        datums.add("UnderReplicatedBlocks", COUNT, JsonNodes.asLong(bean.path("UnderReplicatedBlocks"), 0));
        datums.add("DfsPendingReplicationBlocks", COUNT,
                JsonNodes.asLong(bean.path("PendingReplicationBlocks"), 0));
        datums.add("CapacityRemainingGB", COUNT, JsonNodes.asDouble(bean.path("CapacityRemainingGB"), 0));
    }

    // The datums of one cluster for one period.
    private static final class Datums {

        private final List<Dimension> dimensions;
        private final long timestampSeconds;
        private final List<MetricDatum> list = new ArrayList<>();

        private Datums(List<Dimension> dimensions, long timestampSeconds) {
            this.dimensions = dimensions;
            this.timestampSeconds = timestampSeconds;
        }

        private void add(String name, String unit, double value) {
            list.add(MetricDatum.of(name, unit, value, dimensions, timestampSeconds));
        }
    }
}
