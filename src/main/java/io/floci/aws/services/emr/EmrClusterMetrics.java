package io.floci.aws.services.emr;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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
    private static final String FILE_SYSTEM_COUNTERS = "org.apache.hadoop.mapreduce.FileSystemCounter";
    // The file systems of Amazon S3, by the schemes their counters are named after: EMRFS's s3, and s3a and s3n.
    private static final List<String> S3_SCHEMES = List.of("S3", "S3A", "S3N");
    private static final Set<String> GROUPS_ENDED = Set.of("TERMINATED", "ENDED");

    private EmrClusterMetrics() {
    }

    /**
     * The cluster's metrics for the five minutes from {@code timestampSeconds}: {@code working} where Floci has a step,
     * a notebook execution or a session of it in hand, and {@code onCluster} what its primary node says of itself.
     */
    static List<MetricDatum> datums(EmrCluster cluster, boolean working, ClusterStorage.OnClusterMetrics onCluster,
                                    long timestampSeconds) {
        List<Dimension> dimensions = List.of(new Dimension(DIMENSION, cluster.getId()));
        Datums datums = new Datums(dimensions, timestampSeconds);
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

    // "Data points for this metric are reported only when a corresponding instance group exists": a cluster of
    // instance fleets has none. The MultiMaster ones count the primary nodes of a cluster with more than one.
    private static void nodes(EmrCluster cluster, Datums datums) {
        if ("INSTANCE_FLEET".equals(cluster.getInstanceCollectionType())) {
            return;
        }
        Nodes core = null;
        Nodes task = null;
        Nodes primary = null;
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            if (group.getState() != null && GROUPS_ENDED.contains(group.getState())) {
                continue;
            }
            switch (group.getInstanceGroupType() == null ? "" : group.getInstanceGroupType()) {
                case "CORE" -> core = Nodes.with(core, group);
                case "TASK" -> task = Nodes.with(task, group);
                case "MASTER" -> primary = Nodes.with(primary, group);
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

    // The nodes running and requested in the instance groups of one type.
    private record Nodes(int running, int requested) {

        // Those so far, null where there are none yet, with one more group's.
        private static Nodes with(Nodes sum, EmrInstanceGroup group) {
            Nodes added = new Nodes(group.getRunningInstanceCount(), group.getRequestedInstanceCount());
            return sum == null ? added : new Nodes(sum.running + added.running, sum.requested + added.requested);
        }

        // Requested and not yet running, as while a resize adds nodes.
        private int pending() {
            return Math.max(0, requested - running);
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
