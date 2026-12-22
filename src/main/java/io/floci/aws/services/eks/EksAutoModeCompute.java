package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2ImageCatalog.CatalogImage;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceOperator;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.eks.EksAutoModeNodes.Launch;
import io.floci.aws.services.eks.EksAutoModeNodes.NodePool;
import io.floci.aws.services.eks.EksAutoModeNodes.Taint;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * EKS Auto Mode's compute capability: while a cluster has it on, pods the scheduler can't place on any node get one,
 * as Auto Mode launches nodes for them on AWS. A pod goes to the first NodePool, by weight then name, whose
 * requirements and taints allow a node it fits on; the pool's node is an EC2 instance of the smallest catalog type
 * that fits its pods, launched in a subnet of the pool's NodeClass with its security groups and the node role's
 * instance profile, and tagged as Auto Mode tags its instances (measured). It joins the cluster as any instance with
 * EKS bootstrap user data does, then carries its pool's labels and taints. As Karpenter does, a pod that one of the
 * pool's nodes has room for, joined or still joining, waits for the scheduler rather than getting another node.
 *
 * <p>The instance runs the EKS optimized Amazon Linux 2023 image of the cluster's Kubernetes version and the
 * node's architecture, the one a managed node group of that version launches. When the image catalog maps that
 * image to one whose kubelet registers its own node, pods really run on it; otherwise the instance joins with the
 * Ready node Floci registers for every joined instance.
 *
 * <p>Like the load balancers, this reconciles on an interval and keeps no state of its own: the instances it
 * launched are found again by their tags. A node that hasn't registered {@link #REGISTRATION_WAIT} after its launch
 * is terminated. Passes and cleanups run one at a time, so a cluster's deletion waits for a pass that is launching
 * for it, and the pass, checking again before and after each launch, makes nothing that outlives the cluster.
 * Turning compute off terminates the cluster's Auto Mode
 * instances, and deleting the cluster terminates them and deletes the instance profiles made for it.
 */
@ApplicationScoped
public class EksAutoModeCompute implements EksAutoModeCleanup {

    private static final Logger LOG = Logger.getLogger(EksAutoModeCompute.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The tags Auto Mode gives its instances (measured). */
    static final String CLUSTER_TAG = "eks:eks-cluster-name";
    static final String AWS_CLUSTER_TAG = "aws:eks:cluster-name";
    static final String POOL_TAG = "eks:kubernetes-node-pool-name";
    /** The taint Karpenter puts on a node it is removing, so nothing more is scheduled there. */
    static final String DISRUPTED_KEY = "karpenter.sh/disrupted";
    static final String DISRUPTED_TAINT = DISRUPTED_KEY + ":NoSchedule";
    static final String NODE_CLASS_TAG = "eks:kubernetes-node-class-name";
    /**
     * The tag that named an instance's NodeClaim before Floci found claims by their provider ID. AWS's Auto Mode
     * instances don't carry it (measured), so Floci no longer writes it; an instance launched before still has it,
     * and it still names that instance's claim.
     */
    static final String LEGACY_NODECLAIM_TAG = "karpenter.sh/nodeclaim";
    static final String MANAGED_LAUNCH_TAG = "aws:ec2:managed-launch";
    static final String MANAGED_LAUNCH = "eks-auto";
    /** The principal that manages Auto Mode's instances (measured). */
    static final String MANAGED_BY = ServicePrincipals.of("eks");
    /**
     * The device of a node's data volume, which holds its ephemeral storage (containers, images, logs, emptyDir) apart
     * from the read-only root, as Auto Mode's launch templates map it (measured).
     */
    static final String DATA_DEVICE = "/dev/xvdb";
    /**
     * A NodeClass's {@code ephemeralStorage} defaults, as Auto Mode's NodeClass kind gives them; Floci's kind gives the
     * same ones (auto-mode-compute.yaml): keep them in step.
     */
    static final String DEFAULT_EPHEMERAL_SIZE = "80Gi";
    static final int DEFAULT_EPHEMERAL_IOPS = 3000;
    static final int DEFAULT_EPHEMERAL_THROUGHPUT = 125;

    /** How long a launched node may take to register before its pool may get another. */
    static final Duration REGISTRATION_WAIT = Duration.ofMinutes(3);
    /**
     * How long an underutilized node's replacement may take to be Ready before the replacement is called off, as
     * Karpenter's disruption queue gives a replacement 10 minutes to initialize.
     */
    static final Duration REPLACEMENT_WAIT = Duration.ofMinutes(10);
    /** How long a deleted cluster waits for its Auto Mode instances to finish terminating, which EC2 does after. */
    static final Duration TERMINATION_WAIT = Duration.ofMinutes(1);

    private final EksService eksService;
    private final EksClusterManager clusterManager;
    private final Ec2Service ec2;
    private final IamService iam;
    private final Ec2InstanceTypeCatalog instanceTypes;
    private final EmulatorConfig config;
    private Duration terminationWait = TERMINATION_WAIT;
    private final Clock clock;
    /**
     * By cluster ARN, then instance ID: since when each Auto Mode node has run no workload and been counted on by
     * no pending pod. Kept in memory, so a restart starts each node's wait again.
     */
    private final Map<String, Map<String, Instant>> emptySince = new HashMap<>();
    private final EksAutoModeConsolidation consolidation = new EksAutoModeConsolidation();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "eks-auto-mode-compute"));

    @Inject
    public EksAutoModeCompute(EksService eksService, EksClusterManager clusterManager, Ec2Service ec2,
                              IamService iam, Ec2InstanceTypeCatalog instanceTypes, EmulatorConfig config,
                              Clock clock) {
        this.eksService = eksService;
        this.clusterManager = clusterManager;
        this.ec2 = ec2;
        this.iam = iam;
        this.instanceTypes = instanceTypes;
        this.config = config;
        this.clock = clock;
    }

    /** For tests: how long a deleted cluster waits for its instances to terminate. */
    void terminationWait(Duration wait) {
        this.terminationWait = wait;
    }

    void onStart(@Observes StartupEvent event) {
        // Observing the startup event creates the bean, which starts the reconciler.
    }

    @PostConstruct
    void start() {
        if (!config.services().eks().mock()) {
            scheduler.scheduleAtFixedRate(this::reconcileAll, 10, 10, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    void reconcileAll() {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : eksService.runningClusters()) {
            Cluster cluster = entry.value();
            String region = eksService.clusterRegion(cluster);
            try {
                RequestScopes.runAs(entry.accountId(), region, () -> {
                    if (EksClusterManager.computeOn(cluster)) {
                        reconcile(cluster, region);
                    } else {
                        removeNodes(cluster, region);
                    }
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "EKS Auto Mode compute of cluster {0} was not reconciled", cluster.getName());
            }
        }
    }

    /**
     * Gives the nodes launched before their pool's labels and taints, terminates those that never registered, then
     * launches what the unschedulable pods no pool node has room for need.
     */
    synchronized void reconcile(Cluster cluster, String region) {
        List<Instance> launched = instancesOf(cluster, region, "pending", "running");
        JsonNode podList = read(cluster, "pods");
        // A pod's bound volumes decide which nodes can take it, as Karpenter reads them: where a node for it is
        // launched, and where it could move when its node is consolidated.
        EksAutoModeNodes.ClaimedVolumes volumes = EksAutoModeNodes.claimsVolumes(podList)
                ? EksAutoModeNodes.ClaimedVolumes.of(read(cluster, "pvc"), read(cluster, "pv"))
                : EksAutoModeNodes.ClaimedVolumes.NONE;
        List<EksAutoModeNodes.PendingPod> pods = EksAutoModeNodes.unschedulablePods(podList, volumes);
        if (launched.isEmpty()) {
            emptySince.remove(cluster.getArn());
            consolidation.forget(cluster.getArn());
        }
        Map<String, JsonNode> nodesByName = nodesByName(cluster);
        removeStrayNodes(cluster, region, nodesByName);
        if (!launched.isEmpty()) {
            approveServingCertificates(cluster, region, launched);
        }
        ClaimSync claims = syncNodeClaims(cluster, region, nodesByName, podList);
        removeStoppedOfDeletedClaims(cluster, region, claims.deletedInstances());
        // Read before the pass may stop, so a pool whose last node went shows none.
        JsonNode poolList = read(cluster, "nodepools");
        updatePoolStatus(cluster, region, poolList, launched, nodesByName);
        clusterManager.reconcileBlockStorageWorkers(cluster, region, readyWorkers(region, launched, nodesByName));
        // The cluster's node runs user pods only while Auto Mode's nodes can't, by the pools as they are now.
        Map<String, CatalogImage> workerImages = clusterManager.autoModeWorkerImages(cluster);
        clusterManager.applyControlPlaneTaint(cluster, cluster.getContainerId(), EksAutoModeNodes.nodePools(poolList),
                nodesByName, workerImages);
        if (launched.isEmpty() && pods.isEmpty()) {
            return;
        }
        Pools poolsRead = Pools.of(poolList);
        Map<String, NodePool> pools = poolsRead.byName();
        Map<String, JsonNode> poolItems = poolsRead.items();
        // What each pool's nodes have, joined or joining, which its limits count, as Karpenter counts its NodeClaims.
        Map<String, EksAutoModeNodes.Capacity> poolUsed = new HashMap<>();
        for (Instance instance : launched) {
            instanceTypes.find(instance.getInstanceType()).ifPresent(type -> poolUsed.merge(
                    String.valueOf(tag(instance, POOL_TAG)), EksAutoModeNodes.Capacity.of(type),
                    EksAutoModeNodes.Capacity::plus));
        }
        // The DaemonSet pods a node runs besides its workload, which room and sizing count; read only for pods to place.
        List<EksAutoModeNodes.PendingPod> daemons = pods.isEmpty() ? List.of()
                : EksAutoModeNodes.daemonPods(read(cluster, "daemonsets"));
        Map<String, long[]> requests = EksAutoModeNodes.requestsByNode(podList);
        Map<String, List<EksAutoModeNodes.BoundPod>> boundPods = EksAutoModeNodes.boundPodsByNode(podList);
        Set<String> busy = EksAutoModeNodes.nodesWithWorkloads(podList);
        Map<String, EksAutoModeNodes.NodeWorkload> workloads = EksAutoModeNodes.workloadPods(podList, volumes);
        List<EksAutoModeConsolidation.Candidate> underutilized = new ArrayList<>();
        Set<String> readyIds = new HashSet<>();
        List<EksAutoModeNodes.PoolNode> poolNodes = new ArrayList<>();
        Map<String, Instance> idle = new HashMap<>();
        List<Instance> neverRegistered = new ArrayList<>();
        List<Instance> poolGone = new ArrayList<>();
        for (Instance instance : launched) {
            NodePool pool = pools.get(tag(instance, POOL_TAG));
            Optional<Ec2InstanceTypeCatalog.CatalogInstanceType> type = instanceTypes.find(instance.getInstanceType());
            String nodeName = clusterManager.deriveInstanceNodeName(instance, region);
            JsonNode node = nodesByName.get(nodeName);
            boolean starting = instance.getLaunchTime() == null
                    || instance.getLaunchTime().plus(REGISTRATION_WAIT).isAfter(clock.instant());
            boolean joining = node == null && starting;
            if (node == null && !joining) {
                neverRegistered.add(instance);
                continue;
            }
            if (pool == null || claims.deletedInstances().contains(instance.getInstanceId())) {
                // Karpenter removes the nodes of a NodePool that was deleted, or that UpdateClusterConfig dropped,
                // and the node of a NodeClaim that was deleted, as deleting a claim is how a node is removed.
                poolGone.add(instance);
                continue;
            }
            if (type.isEmpty()) {
                continue;
            }
            if (node != null) {
                try {
                    markNode(cluster, nodeName, node, type.get(), pool);
                } catch (RuntimeException e) {
                    LOG.warnv("EKS Auto Mode node {0} of cluster {1} doesn''t carry its pool''s labels and taints "
                            + "yet: {2}", nodeName, cluster.getName(), e.getMessage());
                }
            }
            long[] used = requests.getOrDefault(nodeName, new long[3]);
            List<Taint> nodeTaints = new ArrayList<>();
            if (node != null) {
                // A node just registered carries not-ready until its status says Ready; while it starts, within the
                // registration wait, that doesn't take its room. One still not ready after it has none.
                node.path("spec").path("taints").forEach(t -> {
                    if (!starting || !EksAutoModeNodes.STARTUP_TAINTS.contains(JsonNodes.asText(t.path("key")))) {
                        nodeTaints.add(new Taint(JsonNodes.asText(t.path("key")), JsonNodes.asText(t.path("value"), ""),
                                JsonNodes.asText(t.path("effect"))));
                    }
                });
            }
            boolean schedulable = node == null || !JsonNodes.asBoolean(node.path("spec").path("unschedulable"), false);
            // A joined node offers what its kubelet says is allocatable, less what it reserves; one joining, what a
            // node of its instance type offers pods.
            JsonNode allocatable = node == null ? MAPPER.createObjectNode() : node.path("status").path("allocatable");
            EksNodeCapacity.Allocatable offered = EksNodeCapacity.allocatable(type.get());
            long cpu = allocatable.hasNonNull("cpu") ? EksAutoModeNodes.cpuMillis(JsonNodes.asText(allocatable.path("cpu")))
                    : offered.cpuMillis();
            long memory = allocatable.hasNonNull("memory") ? EksAutoModeNodes.bytes(JsonNodes.asText(allocatable.path("memory")))
                    : offered.memoryBytes();
            int podSlots = JsonNodes.asInt(allocatable.path("pods"), EksAutoModeNodes.MAX_PODS);
            if (node == null) {
                // A node still joining runs none of its DaemonSet pods yet; they take its room once it does.
                long[] daemon = EksAutoModeNodes.daemonRequests(daemons, EksAutoModeNodes.withRegion(
                        EksAutoModeNodes.labels(type.get(), pool, zone(instance)), region), pool.taints());
                cpu -= daemon[0];
                memory -= daemon[1];
            }
            poolNodes.add(new EksAutoModeNodes.PoolNode(instance.getInstanceId(), pool, type.get(), zone(instance),
                    cpu - used[0], memory - used[1], (int) Math.max(0, podSlots - used[2]), schedulable,
                    List.copyOf(nodeTaints), boundPods.getOrDefault(nodeName, List.of())));
            if (node != null && !busy.contains(nodeName)) {
                idle.put(instance.getInstanceId(), instance);
            }
            if (node != null && schedulable && "True".equals(EksAutoModeNodes.conditionStatus(node, "Ready"))
                    && !unavailable(node) && !disrupted(node)) {
                readyIds.add(instance.getInstanceId());
                EksAutoModeNodes.NodeWorkload workload = workloads.get(nodeName);
                if (workload != null && busy.contains(nodeName)) {
                    underutilized.add(new EksAutoModeConsolidation.Candidate(instance, nodeName, pool, type.get(),
                            workload.pods(), workload.kept()));
                }
            }
        }
        if (!neverRegistered.isEmpty()) {
            // A node that never joins would hold its pods' room for good; it goes, and they get another.
            ec2.terminateInstances(region, neverRegistered.stream().map(Instance::getInstanceId).toList());
            LOG.warnv("EKS Auto Mode nodes {0} of cluster {1} didn''t register within {2}: terminated",
                    neverRegistered.stream().map(Instance::getInstanceId).toList(), cluster.getName(),
                    REGISTRATION_WAIT);
        }
        // Where the cluster's pods run by zone, for zone spread constraints; the room check adds the pods it places.
        EksAutoModeNodes.Zones zones = EksAutoModeNodes.Zones.of(podList, nodesByName);
        EksAutoModeNodes.Room room = EksAutoModeNodes.withoutRoom(pods, poolNodes, zones);
        Map<String, String> replacing = consolidation.replacing(cluster.getArn());
        // A replacement waiting for its pods is no empty node to remove.
        Set<String> counted = new HashSet<>(room.counted());
        counted.addAll(replacing.values());
        Disruptions disruptions = new Disruptions(joinedByPool(cluster, region, launched, nodesByName),
                unavailableByPool(cluster, region, launched, nodesByName), new HashSet<>(), new HashSet<>());
        removeEmptyNodes(cluster, region, launched, nodesByName, idle, counted, pools, poolGone, disruptions);
        for (Instance instance : poolGone) {
            String nodeName = clusterManager.deriveInstanceNodeName(instance, region);
            boolean joined = nodesByName.containsKey(nodeName);
            try {
                if (joined) {
                    exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT, "--overwrite"),
                            "taint node " + nodeName);
                }
                retire(cluster, region, instance, nodeName, joined, ready(nodesByName.get(nodeName)));
                disruptions.gone().add(instance.getInstanceId());
                LOG.infov("EKS Auto Mode removed node {0} ({1}) of cluster {2}, whose pool {3} or claim is gone",
                        nodeName, instance.getInstanceId(), cluster.getName(), tag(instance, POOL_TAG));
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode node {0} of cluster {1}, whose pool or claim is gone, wasn''t removed: {2}",
                        nodeName, cluster.getName(), e.getMessage());
            }
        }
        finishReplacements(cluster, region, launched, nodesByName, readyIds, workloads, pools, disruptions);
        List<EksAutoModeNodes.PendingPod> withoutRoom = room.left();
        if (pods.isEmpty()) {
            // Consolidation waits while pods wait for room, as their nodes may be the room it would count on.
            consolidate(cluster, region, claims, underutilized, poolNodes, readyIds, disruptions, poolItems,
                    poolUsed, workerImages);
        }
        if (withoutRoom.isEmpty()) {
            return;
        }
        // Without the claims, a launch couldn't tell which names are taken: it waits for a pass that reads them.
        if (!claims.read()) {
            LOG.debugv("EKS Auto Mode compute of cluster {0} launches nothing this pass: its NodeClaims are unread",
                    cluster.getName());
            return;
        }
        Placing placing = placing(cluster, region);
        for (Launch launch : EksAutoModeNodes.plan(List.copyOf(pools.values()), withoutRoom,
                workerCapableTypes(workerImages), placing.zonesByNodeClass(), daemons, region, poolUsed, zones)) {
            try {
                launch(cluster, region, launch, claims, placing.nodeClasses().get(launch.pool().nodeClass()),
                        placing.subnetZones(), poolItems.getOrDefault(launch.pool().name(), MAPPER.createObjectNode()),
                        workerImages);
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode pool {0} of cluster {1} launched no node for {2}: {3}",
                        launch.pool().name(), cluster.getName(), podNames(launch), e.getMessage());
            }
        }
    }

    /**
     * Removes the pools' nodes that have been empty, running no workload and counted on by no pending pod, for
     * their pool's {@code consolidateAfter}, as Auto Mode's consolidation does, within each pool's disruption
     * budget: each is tainted {@code karpenter.sh/disrupted:NoSchedule}, as Karpenter marks a node it is removing,
     * its node taken out of the cluster and its instance terminated. A pool whose {@code consolidateAfter} is
     * {@code Never} keeps its nodes. A node left with the taint by a removal that was called off or failed, and that
     * isn't being removed now, has it taken off again.
     */
    private void removeEmptyNodes(Cluster cluster, String region, List<Instance> launched,
                                  Map<String, JsonNode> nodesByName, Map<String, Instance> empty, Set<String> counted,
                                  Map<String, NodePool> pools, List<Instance> poolGone, Disruptions disruptions) {
        Map<String, Integer> removed = disruptions.disrupted();
        Instant now = clock.instant();
        Map<String, Instant> since = emptySince.computeIfAbsent(cluster.getArn(), arn -> new HashMap<>());
        // A node that runs a workload again, or that a pending pod counts on, waits from the start next time.
        since.keySet().removeIf(id -> !empty.containsKey(id) || counted.contains(id));
        List<Instance> due = new ArrayList<>();
        empty.values().stream()
                .filter(instance -> !counted.contains(instance.getInstanceId()))
                .sorted(Comparator.comparing(instance -> since.getOrDefault(instance.getInstanceId(), now)))
                .forEach(instance -> {
                    Instant emptyAt = since.computeIfAbsent(instance.getInstanceId(), id -> now);
                    NodePool pool = pools.get(tag(instance, POOL_TAG));
                    if (pool == null || pool.consolidateAfter() == null
                            || emptyAt.plus(pool.consolidateAfter()).isAfter(now)) {
                        return;
                    }
                    int done = removed.getOrDefault(pool.name(), 0);
                    if (done < pool.disruptable(disruptions.joined().getOrDefault(pool.name(), 0))) {
                        removed.put(pool.name(), done + 1);
                        due.add(instance);
                    }
                });
        // A node being replaced keeps its taint until it goes, or its replacement is called off.
        Set<String> replaced = consolidation.replacing(cluster.getArn()).keySet();
        for (Instance instance : launched) {
            String nodeName = clusterManager.deriveInstanceNodeName(instance, region);
            JsonNode node = nodesByName.get(nodeName);
            if (node != null && !due.contains(instance) && !poolGone.contains(instance)
                    && !replaced.contains(instance.getInstanceId()) && disrupted(node)) {
                try {
                    // A drain that failed left it cordoned too; the taint comes off last, so it marks the node
                    // until both are undone.
                    if (JsonNodes.asBoolean(node.path("spec").path("unschedulable"), false)) {
                        exec(cluster, List.of("kubectl", "uncordon", nodeName), "uncordon node " + nodeName);
                    }
                    exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT + "-"),
                            "untaint node " + nodeName);
                } catch (RuntimeException e) {
                    LOG.warnv("EKS Auto Mode node {0} of cluster {1} keeps its disrupted taint until the next "
                            + "pass: {2}", nodeName, cluster.getName(), e.getMessage());
                }
            }
        }
        for (Instance instance : due) {
            String nodeName = clusterManager.deriveInstanceNodeName(instance, region);
            try {
                exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT, "--overwrite"),
                        "taint node " + nodeName);
                // The scheduler may have bound a pod there since the pass read the pods; tainted, the node gets no
                // more but those tolerating every taint, which the drain evicts. A workload there keeps the node.
                JsonNode bound = readJson(cluster, List.of("kubectl", "get", "pods", "-A", "--field-selector",
                        "spec.nodeName=" + nodeName, "-o", "json"), "get pods of node " + nodeName);
                if (EksAutoModeNodes.nodesWithWorkloads(bound).contains(nodeName)) {
                    since.remove(instance.getInstanceId());
                    exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT + "-"),
                            "untaint node " + nodeName);
                    continue;
                }
                retire(cluster, region, instance, nodeName, true, ready(nodesByName.get(nodeName)));
                since.remove(instance.getInstanceId());
                disruptions.gone().add(instance.getInstanceId());
                LOG.infov("EKS Auto Mode removed empty node {0} ({1}) of pool {2} of cluster {3}", nodeName,
                        instance.getInstanceId(), tag(instance, POOL_TAG), cluster.getName());
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode empty node {0} of cluster {1} wasn''t removed: {2}", nodeName,
                        cluster.getName(), e.getMessage());
            }
        }
    }

    /**
     * What a pass's removals share, so together they stay within each pool's budgets: the pool's joined nodes, which
     * a budget's percentage is of; the ones disrupted, unavailable already or removed by the pass; the pools whose
     * underutilized node the pass replaced or removed, one a pass; and the instances the pass removed, whose room
     * no later step may count on.
     */
    private record Disruptions(Map<String, Integer> joined, Map<String, Integer> disrupted, Set<String> acted,
                               Set<String> gone) {
    }

    /**
     * A budget's percentage is of the pool's joined nodes: one still joining isn't counted at all, as Karpenter
     * leaves out nodes that aren't initialized yet.
     */
    private Map<String, Integer> joinedByPool(Cluster cluster, String region, List<Instance> launched,
                                              Map<String, JsonNode> nodesByName) {
        Map<String, Integer> poolSizes = new HashMap<>();
        for (Instance instance : launched) {
            if (nodesByName.containsKey(clusterManager.deriveInstanceNodeName(instance, region))) {
                poolSizes.merge(String.valueOf(tag(instance, POOL_TAG)), 1, Integer::sum);
            }
        }
        return poolSizes;
    }

    /**
     * As Karpenter counts a budget: the pool's nodes already unavailable, not Ready or being deleted, and those being
     * replaced, from their replacement's launch until they go, use it up first, and each node a pass removes counts as
     * it goes. One a removal tainted before is the same removal tried again, not another.
     */
    private Map<String, Integer> unavailableByPool(Cluster cluster, String region, List<Instance> launched,
                                                   Map<String, JsonNode> nodesByName) {
        Map<String, String> replacing = consolidation.replacing(cluster.getArn());
        Map<String, Integer> removed = new HashMap<>();
        for (Instance instance : launched) {
            if (replacing.containsKey(instance.getInstanceId())
                    || unavailable(nodesByName.get(clusterManager.deriveInstanceNodeName(instance, region)))) {
                removed.merge(String.valueOf(tag(instance, POOL_TAG)), 1, Integer::sum);
            }
        }
        return removed;
    }

    /**
     * Consolidates the pools' underutilized nodes, as Auto Mode does for a pool whose {@code consolidationPolicy} is
     * {@code WhenEmptyOrUnderutilized}: of the nodes {@link EksAutoModeConsolidation#due} gives, the first of each
     * pool whose pods have room on the pool's other Ready nodes goes as an empty node does (tainted
     * {@code karpenter.sh/disrupted:NoSchedule}, drained, its node taken out and its instance terminated); else, when
     * a smaller instance type the pool allows holds its pods, one is launched for them, and the node goes once that
     * one is joined and Ready. One node of a pool a pass, within the budgets that cover underutilized nodes.
     */
    private void consolidate(Cluster cluster, String region, ClaimSync claims,
                             List<EksAutoModeConsolidation.Candidate> candidates,
                             List<EksAutoModeNodes.PoolNode> poolNodes, Set<String> readyIds,
                             Disruptions disruptions, Map<String, JsonNode> poolItems,
                             Map<String, EksAutoModeNodes.Capacity> poolUsed,
                             Map<String, CatalogImage> workerImages) {
        // A node the pass removed already is no candidate, and has no room for another's pods.
        candidates = candidates.stream()
                .filter(candidate -> !disruptions.gone().contains(candidate.instance().getInstanceId())).toList();
        if (candidates.isEmpty()) {
            return;
        }
        Map<String, Integer> disrupted = disruptions.disrupted();
        Map<String, String> replacing = consolidation.replacing(cluster.getArn());
        // A pool replaces one node at a time: the node being replaced, tainted, is no candidate itself.
        Set<String> poolsReplacing = new HashSet<>();
        for (EksAutoModeNodes.PoolNode node : poolNodes) {
            if (replacing.containsKey(node.instanceId())) {
                poolsReplacing.add(node.pool().name());
            }
        }
        List<EksAutoModeConsolidation.Candidate> due;
        try {
            due = consolidation.due(cluster.getArn(), candidates,
                    () -> EksAutoModeNodes.blockingDisruptionBudgets(read(cluster, "pdb")), disruptions.joined(),
                    disrupted, poolsReplacing, clock.instant());
        } catch (RuntimeException e) {
            // Without the disruption budgets no node can be known to be free to go.
            LOG.warnv("EKS Auto Mode consolidated no node of cluster {0}: {1}", cluster.getName(), e.getMessage());
            return;
        }
        List<EksAutoModeNodes.PoolNode> ready = poolNodes.stream()
                .filter(node -> readyIds.contains(node.instanceId()) && !disruptions.gone().contains(node.instanceId()))
                .toList();
        Set<String> acted = disruptions.acted();
        Placing placing = null;
        List<EksAutoModeNodes.PendingPod> daemons = List.of();
        for (EksAutoModeConsolidation.Candidate candidate : due) {
            NodePool pool = candidate.pool();
            if (acted.contains(pool.name())) {
                continue;
            }
            String nodeName = candidate.nodeName();
            try {
                if (EksAutoModeConsolidation.fitsElsewhere(candidate, ready)) {
                    exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT, "--overwrite"),
                            "taint node " + nodeName);
                    retire(cluster, region, candidate.instance(), nodeName, true);
                    consolidation.restart(cluster.getArn(), candidate.instance().getInstanceId());
                    acted.add(pool.name());
                    disrupted.merge(pool.name(), 1, Integer::sum);
                    disruptions.gone().add(candidate.instance().getInstanceId());
                    LOG.infov("EKS Auto Mode removed underutilized node {0} ({1}) of pool {2} of cluster {3}: its "
                            + "pods fit on the pool''s other nodes", nodeName, candidate.instance().getInstanceId(),
                            pool.name(), cluster.getName());
                    continue;
                }
                // A replacement is a launch, which waits for a pass that reads the claims.
                if (!claims.read()) {
                    continue;
                }
                if (placing == null) {
                    placing = placing(cluster, region);
                    daemons = EksAutoModeNodes.daemonPods(read(cluster, "daemonsets"));
                }
                // Sized for its pods and the DaemonSet pods that would run there too, as a launch is.
                List<Launch> launches = EksAutoModeNodes.plan(List.of(pool), candidate.pods(),
                        workerCapableTypes(workerImages), placing.zonesByNodeClass(), daemons, region, poolUsed);
                // The plan sizes a node for the largest pod it can't place elsewhere, and may group others with it
                // that need another type: the replacement must have room for every one of them.
                if (launches.size() != 1
                        || !EksAutoModeConsolidation.holds(launches.getFirst(), candidate.pods(), daemons, region)
                        || !EksAutoModeConsolidation.smaller(launches.getFirst().instanceType(), candidate.type())) {
                    continue;
                }
                // As Karpenter does, the node is tainted before its replacement launches, so no new pod lands on it
                // meanwhile. A launch that fails leaves it tainted for this pass; the next one lifts the taint.
                exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT, "--overwrite"),
                        "taint node " + nodeName);
                String replacement = launch(cluster, region, launches.getFirst(), claims,
                        placing.nodeClasses().get(pool.nodeClass()), placing.subnetZones(),
                        poolItems.getOrDefault(pool.name(), MAPPER.createObjectNode()), workerImages);
                if (replacement != null) {
                    replacing.put(candidate.instance().getInstanceId(), replacement);
                    acted.add(pool.name());
                    disrupted.merge(pool.name(), 1, Integer::sum);
                    LOG.infov("EKS Auto Mode replaces underutilized node {0} ({1}, {2}) of pool {3} of cluster {4} "
                            + "with {5} ({6})", nodeName, candidate.instance().getInstanceId(),
                            candidate.type().instanceType, pool.name(), cluster.getName(), replacement,
                            launches.getFirst().instanceType().instanceType);
                }
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode underutilized node {0} of cluster {1} wasn''t consolidated: {2}", nodeName,
                        cluster.getName(), e.getMessage());
            }
        }
    }

    /**
     * Ends the replacements of underutilized nodes under way, as Karpenter does: what a replacement began on was
     * validated once, before the taint and the launch, and once the replacement is joined and Ready, the node it
     * replaces (tainted since, and counted against its pool's budget) goes as an empty node does, its pods placed again
     * on the new one. A pod that can't be evicted, annotated {@code karpenter.sh/do-not-disrupt}, pinned to it, or
     * covered by a disruption budget that allows none, holds the node there, still tainted, until a later pass can
     * drain it, as it holds a node's termination on Karpenter. A replacement that's gone, as one that never registered,
     * or that isn't Ready within {@link #REPLACEMENT_WAIT} is called off; one whose old node is gone ends.
     */
    private void finishReplacements(Cluster cluster, String region, List<Instance> launched,
                                    Map<String, JsonNode> nodesByName, Set<String> readyIds,
                                    Map<String, EksAutoModeNodes.NodeWorkload> workloads, Map<String, NodePool> pools,
                                    Disruptions disruptions) {
        Map<String, String> replacing = consolidation.replacing(cluster.getArn());
        if (replacing.isEmpty()) {
            return;
        }
        Map<String, Instance> byId = new HashMap<>();
        launched.forEach(instance -> byId.put(instance.getInstanceId(), instance));
        for (Map.Entry<String, String> entry : List.copyOf(replacing.entrySet())) {
            Instance old = byId.get(entry.getKey());
            if (old == null || disruptions.gone().contains(entry.getKey())) {
                replacing.remove(entry.getKey());
            } else if (!byId.containsKey(entry.getValue())) {
                callOff(cluster, region, old, entry.getValue(), nodesByName, "the replacement is gone");
            }
        }
        List<EksAutoModeNodes.PodTerm> blocking = null;
        for (Map.Entry<String, String> entry : List.copyOf(replacing.entrySet())) {
            Instance old = byId.get(entry.getKey());
            if (!readyIds.contains(entry.getValue())) {
                // One registered but never Ready would keep the old node tainted, and its pool from consolidating.
                Instant launchTime = byId.get(entry.getValue()).getLaunchTime();
                if (launchTime != null && launchTime.plus(REPLACEMENT_WAIT).isBefore(clock.instant())) {
                    callOff(cluster, region, old, entry.getValue(), nodesByName,
                            "the replacement wasn't Ready within " + REPLACEMENT_WAIT);
                }
                continue;
            }
            String nodeName = clusterManager.deriveInstanceNodeName(old, region);
            NodePool pool = pools.get(tag(old, POOL_TAG));
            try {
                if (blocking == null) {
                    blocking = EksAutoModeNodes.blockingDisruptionBudgets(read(cluster, "pdb"));
                }
                String held = EksAutoModeConsolidation.evictionHeld(workloads.get(nodeName), blocking);
                if (held != null) {
                    // Checked every pass while the pod stays, as the other per-pass states are: at debug.
                    LOG.debugv("EKS Auto Mode underutilized node {0} ({1}) of cluster {2}, replaced by {3}, stays "
                            + "until {4}", nodeName, entry.getKey(), cluster.getName(), entry.getValue(), held);
                    continue;
                }
                if (nodesByName.containsKey(nodeName)) {
                    exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT, "--overwrite"),
                            "taint node " + nodeName);
                }
                retire(cluster, region, old, nodeName, nodesByName.containsKey(nodeName),
                        ready(nodesByName.get(nodeName)));
                replacing.remove(entry.getKey());
                consolidation.restart(cluster.getArn(), entry.getKey());
                if (pool != null) {
                    disruptions.acted().add(pool.name());
                }
                disruptions.gone().add(entry.getKey());
                LOG.infov("EKS Auto Mode removed underutilized node {0} ({1}) of cluster {2}, replaced by {3}",
                        nodeName, entry.getKey(), cluster.getName(), entry.getValue());
            } catch (RuntimeException e) {
                // Without the disruption budgets the old node can't be known to be free to go: it waits a pass.
                LOG.warnv("EKS Auto Mode underutilized node {0} of cluster {1} wasn''t removed yet: {2}", nodeName,
                        cluster.getName(), e.getMessage());
            }
        }
    }

    /**
     * Calls off the replacement of {@code old} by {@code replacement}: the node stays, uncordoned when a drain that
     * failed left it cordoned and then its taint lifted, as the empty-node removal recovers a node (which, the taint
     * still on when either fails, does it on the next pass), and waits from the start again.
     */
    private void callOff(Cluster cluster, String region, Instance old, String replacement,
                         Map<String, JsonNode> nodesByName, String reason) {
        consolidation.replacing(cluster.getArn()).remove(old.getInstanceId());
        consolidation.restart(cluster.getArn(), old.getInstanceId());
        String nodeName = clusterManager.deriveInstanceNodeName(old, region);
        LOG.infov("EKS Auto Mode called off the replacement of underutilized node {0} ({1}) of cluster {2} by {3}: "
                + "{4}", nodeName, old.getInstanceId(), cluster.getName(), replacement, reason);
        JsonNode node = nodesByName.get(nodeName);
        if (node == null || !disrupted(node)) {
            return;
        }
        try {
            // The taint comes off last, so it marks the node until both are undone.
            if (JsonNodes.asBoolean(node.path("spec").path("unschedulable"), false)) {
                exec(cluster, List.of("kubectl", "uncordon", nodeName), "uncordon node " + nodeName);
            }
            exec(cluster, List.of("kubectl", "taint", "node", nodeName, DISRUPTED_TAINT + "-"),
                    "untaint node " + nodeName);
        } catch (RuntimeException e) {
            LOG.warnv("EKS Auto Mode node {0} of cluster {1} keeps its disrupted taint until the next pass: {2}",
                    nodeName, cluster.getName(), e.getMessage());
        }
    }

    /** The cluster's NodeClasses by name, their subnets' zones, and the zones each NodeClass's subnets are in. */
    private record Placing(Map<String, JsonNode> nodeClasses, Map<String, String> subnetZones,
                           Map<String, List<String>> zonesByNodeClass) {
    }

    private Placing placing(Cluster cluster, String region) {
        Map<String, JsonNode> nodeClasses = new HashMap<>();
        Set<String> subnetIds = new LinkedHashSet<>();
        for (JsonNode nodeClass : read(cluster, "nodeclasses").path("items")) {
            nodeClasses.put(JsonNodes.asText(nodeClass.path("metadata").path("name")), nodeClass.path("spec"));
            subnetIds.addAll(ids(nodeClass.path("spec").path("subnetSelectorTerms")));
        }
        Map<String, String> subnetZones = subnetZones(region, subnetIds);
        // Each pool places its nodes in the zones of its own NodeClass's subnets.
        Map<String, List<String>> zonesByNodeClass = new HashMap<>();
        nodeClasses.forEach((name, spec) -> zonesByNodeClass.put(name, ids(spec.path("subnetSelectorTerms")).stream()
                .map(subnetZones::get).filter(Objects::nonNull).distinct().toList()));
        return new Placing(nodeClasses, subnetZones, zonesByNodeClass);
    }

    /** Only images whose own kubelet can register a worker can satisfy a pending pod or replace a node. */
    private List<CatalogInstanceType> workerCapableTypes(Map<String, CatalogImage> workerImages) {
        return instanceTypes.instanceTypes().stream()
                .filter(type -> workerImages.containsKey(EksAutoModeNodes.architecture(type)))
                .toList();
    }

    /** Launches a node; the instance ID launched, or {@code null} when the cluster was deleted meanwhile. */
    private String launch(Cluster cluster, String region, Launch launch, ClaimSync claims, JsonNode nodeClass,
                          Map<String, String> subnetZones, JsonNode poolItem,
                          Map<String, CatalogImage> workerImages) {
        if (nodeClass == null) {
            throw new IllegalStateException("its NodeClass " + launch.pool().nodeClass() + " isn't there");
        }
        String role = JsonNodes.asText(nodeClass.path("role"), "");
        List<String> subnets = ids(nodeClass.path("subnetSelectorTerms"));
        if (role.isEmpty() || subnets.isEmpty()) {
            throw new IllegalStateException("its NodeClass names no role or no subnet");
        }
        String subnet = subnets.stream().filter(id -> launch.zone() == null || launch.zone().equals(subnetZones.get(id)))
                .findFirst().orElseThrow(() -> new IllegalStateException("its NodeClass has no subnet in "
                        + launch.zone()));
        String architecture = EksAutoModeNodes.architecture(launch.instanceType());
        CatalogImage image = workerImages.get(architecture);
        if (image == null) {
            throw new IllegalStateException("the image catalog has no worker-capable EKS optimized "
                    + "Amazon Linux 2023 " + architecture + " image for Kubernetes " + cluster.getVersion());
        }
        String imageId = image.imageId;
        // A cluster deleted since the pass began keeps nothing this pass would make.
        if (!stillRunning(cluster)) {
            return null;
        }
        String profileArn = instanceProfile(cluster, region, launch.pool().nodeClass(), role).getArn();
        // The instance joins over the cluster's VPC, where the endpoint published on the host isn't reachable.
        String userData = nodeConfig(cluster, launch,
                clusterManager.vpcApiServerEndpoint(cluster).orElse(cluster.getEndpoint()),
                certificateAuthorities(cluster, clusterManager.kubeletClientCertificateAuthority(cluster).orElse(null)),
                clusterManager.hostReservation(launch.instanceType()).orElse(null));
        Reservation reservation = ec2.runInstances(region, imageId, launch.instanceType().instanceType, 1, 1, null,
                ids(nodeClass.path("securityGroupSelectorTerms")), subnet, UUID.randomUUID().toString(),
                tags(cluster, launch.pool()), userData, profileArn, null, null, 0, null, null, null,
                Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8)), false, null, null,
                List.of(dataVolume(nodeClass)), false, null, null);
        String instanceId = reservation.getInstances().getFirst().getInstanceId();
        // As on AWS, Auto Mode's node is a managed instance, hidden from list and filter calls by default.
        ec2.setInstanceOperator(region, instanceId, new InstanceOperator(true, MANAGED_BY, true));
        if (!stillRunning(cluster)) {
            // Deleted while this launch ran: what the deletion missed goes now. Its security group is gone already,
            // so nothing waits for the instance to end.
            removeAll(cluster, region);
            return null;
        }
        LOG.infov("EKS Auto Mode pool {0} of cluster {1} launched {2} ({3}) for {4}", launch.pool().name(),
                cluster.getName(), instanceId, launch.instanceType().instanceType, podNames(launch));
        Instance instance = reservation.getInstances().getFirst();
        // A name none of the cluster's claims and instances has, as Karpenter's generateName gives one not taken: two
        // instances of a pool whose derived names are the same would otherwise share one claim, and deleting it
        // would remove both nodes. Later passes find the claim by its provider ID.
        String claim = derivedClaimName(launch.pool().name(), instanceId, claims.taken());
        claims.taken().add(claim);
        makeNodeClaim(cluster, region, launch, instance, claim, imageId, poolItem,
                EksAutoModeNodeClaims.requests(launch));
        return instanceId;
    }

    /**
     * The node's data volume, from its NodeClass's {@code ephemeralStorage}: an encrypted gp3 volume, with the
     * NodeClass's KMS key when it names one, deleted with the instance, as Auto Mode's are. A size Floci can't read
     * counts as unset.
     */
    static LaunchTemplateData.BlockDeviceMapping dataVolume(JsonNode nodeClass) {
        JsonNode storage = nodeClass.path("ephemeralStorage");
        BigDecimal bytes = EksAutoModeNodes.quantity(JsonNodes.asText(storage.path("size"), DEFAULT_EPHEMERAL_SIZE));
        if (bytes == null) {
            bytes = EksAutoModeNodes.quantity(DEFAULT_EPHEMERAL_SIZE);
        }
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeType("gp3");
        ebs.setVolumeSize(Math.max(1, bytes.divide(BigDecimal.valueOf(1L << 30), 0, RoundingMode.CEILING).intValue()));
        ebs.setIops(JsonNodes.asInt(storage.path("iops"), DEFAULT_EPHEMERAL_IOPS));
        ebs.setThroughput(JsonNodes.asInt(storage.path("throughput"), DEFAULT_EPHEMERAL_THROUGHPUT));
        ebs.setEncrypted(true);
        String kmsKeyId = JsonNodes.asText(storage.path("kmsKeyID"), "");
        ebs.setKmsKeyId(kmsKeyId.isEmpty() ? null : kmsKeyId);
        ebs.setDeleteOnTermination(true);
        LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
        mapping.setDeviceName(DATA_DEVICE);
        mapping.setEbs(ebs);
        return mapping;
    }

    /** The name derived from an instance's pool and ID, another derivation while {@code taken} holds it. */
    private static String derivedClaimName(String pool, String instanceId, Set<String> taken) {
        String name = EksAutoModeNodeClaims.name(pool, instanceId);
        for (int attempt = 1; taken.contains(name); attempt++) {
            name = EksAutoModeNodeClaims.name(pool, instanceId, attempt);
        }
        return name;
    }

    /**
     * What a pass knows of the cluster's NodeClaims: whether it could read them, the names taken (the claims listed
     * and the instances' claim names, {@link #claimNames}, which a launch adds to), and the instances whose claims are
     * being deleted while they still run, whose nodes the pass removes.
     */
    record ClaimSync(boolean read, Set<String> taken, Set<String> deletedInstances) {

        /** The claims couldn't be read: no name is known to be free, so the pass launches nothing. */
        static ClaimSync unread() {
            return new ClaimSync(false, new HashSet<>(), Set.of());
        }
    }

    /**
     * Each instance's NodeClaim name, as Karpenter matches a claim to its instance: the claim whose
     * {@code status.providerID} names the instance ({@code aws:///<zone>/<instance-id>}); else, for an instance
     * launched before Floci found claims so, the claim its {@link #LEGACY_NODECLAIM_TAG} names; else, for an instance
     * whose claim has no status yet or is missing, the name derived from its pool and ID, another derivation while
     * that one is taken, as its launch chose: by an older instance's claim, a claim Auto Mode doesn't manage, or one
     * whose provider ID names an instance. A managed claim with no provider ID is the one its instance's launch made.
     */
    static Map<String, String> claimNames(JsonNode claims, List<Instance> instances) {
        Map<String, String> byProvider = new HashMap<>();
        for (JsonNode claim : claims.path("items")) {
            String providerId = JsonNodes.asText(claim.path("status").path("providerID"), "");
            int slash = providerId.lastIndexOf('/');
            if (slash >= 0 && slash < providerId.length() - 1) {
                byProvider.putIfAbsent(providerId.substring(slash + 1), JsonNodes.asText(claim.path("metadata").path("name")));
            }
        }
        Map<String, String> names = new HashMap<>();
        for (Instance instance : instances) {
            String name = byProvider.get(instance.getInstanceId());
            if (name == null) {
                name = tag(instance, LEGACY_NODECLAIM_TAG);
            }
            if (name != null) {
                names.put(instance.getInstanceId(), name);
            }
        }
        Set<String> taken = new HashSet<>(names.values());
        for (JsonNode claim : claims.path("items")) {
            if (!EksAutoModeNodeClaims.managed(claim) || !JsonNodes.asText(claim.path("status").path("providerID"), "").isEmpty()) {
                taken.add(JsonNodes.asText(claim.path("metadata").path("name")));
            }
        }
        // Older instances first, as each launch chose its name with the older instances' names taken.
        instances.stream().filter(instance -> !names.containsKey(instance.getInstanceId()))
                .sorted(Comparator.comparing((Instance instance) -> instance.getLaunchTime(),
                        Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Instance::getInstanceId))
                .forEach(instance -> {
                    String name = derivedClaimName(String.valueOf(tag(instance, POOL_TAG)), instance.getInstanceId(),
                            taken);
                    names.put(instance.getInstanceId(), name);
                    taken.add(name);
                });
        return names;
    }

    /**
     * Applies the NodeClaim of an instance, with {@code requests} in its spec ({@code null} for none), and marks it
     * launched. One that can't be made is logged, and a later pass makes it again.
     */
    private void makeNodeClaim(Cluster cluster, String region, Launch launch, Instance instance, String claim,
                               String imageId, JsonNode poolItem, long[] requests) {
        try {
            apply(cluster, EksAutoModeNodeClaims.claim(launch, claim, poolItem,
                    EksAutoModeNodes.withRegion(launch.labels(), region), requests), "apply nodeclaim " + claim);
            exec(cluster, List.of("kubectl", "patch", "nodeclaim", claim, "--subresource=status", "--type=merge", "-p",
                    EksAutoModeNodeClaims.launchedStatus(clusterManager.deriveInstanceNodeProviderId(instance, region),
                            imageId, clock.instant().toString())), "patch nodeclaim " + claim);
        } catch (RuntimeException e) {
            LOG.warnv("EKS Auto Mode NodeClaim {0} of cluster {1} wasn''t made: {2}", claim, cluster.getName(),
                    e.getMessage());
        }
    }

    /**
     * Keeps the NodeClaims in step with the instances: one whose node has joined is marked registered, initialized
     * and ready, as its node is; one whose instance is gone loses Karpenter's finalizer and is deleted, as Karpenter's
     * termination ends it. Only the claims Auto Mode manages ({@code app.kubernetes.io/managed-by: eks}) are touched.
     * With the cluster's pods ({@code podList}, {@code null} for none, as with compute off), a claim that has lived its
     * {@code expireAfter} is deleted, and a pending or running instance of a pool whose claim is missing, as when
     * making it failed, gets it again. Returns each instance's claim name, the names taken, and the instances whose
     * claims are being deleted while they still run, whose nodes the pass then removes.
     */
    private ClaimSync syncNodeClaims(Cluster cluster, String region, Map<String, JsonNode> nodesByName,
                                     JsonNode podList) {
        JsonNode claims;
        try {
            claims = read(cluster, "nodeclaims");
        } catch (RuntimeException e) {
            LOG.debugv("EKS Auto Mode NodeClaims of cluster {0} unreadable: {1}", cluster.getName(), e.getMessage());
            return ClaimSync.unread();
        }
        Set<String> deleted = new HashSet<>();
        List<Instance> instances = instancesOf(cluster, region, "pending", "running", "stopping", "stopped");
        Map<String, String> names = claimNames(claims, instances);
        Map<String, Instance> live = new HashMap<>();
        for (Instance instance : instances) {
            live.put(names.get(instance.getInstanceId()), instance);
        }
        Set<String> listed = new HashSet<>();
        for (JsonNode claim : claims.path("items")) {
            String name = JsonNodes.asText(claim.path("metadata").path("name"));
            listed.add(name);
            if (!EksAutoModeNodeClaims.managed(claim)) {
                continue;
            }
            Instance instance = live.get(name);
            try {
                if (instance == null) {
                    deleteNodeClaim(cluster, claim);
                    continue;
                }
                if (claim.path("metadata").has("deletionTimestamp")) {
                    // Karpenter's finalizer holds it while its node is drained and its instance ends.
                    deleted.add(instance.getInstanceId());
                    continue;
                }
                if (podList != null && EksAutoModeNodeClaims.expired(claim, clock.instant())) {
                    // As Karpenter expires a claim: deleted, its pool's disruption budgets aside, so its node goes
                    // this pass as a deleted claim's does and its pods get a node again.
                    exec(cluster, List.of("kubectl", "delete", "nodeclaim", name, "--wait=false"),
                            "delete nodeclaim " + name);
                    LOG.infov("EKS Auto Mode NodeClaim {0} of cluster {1} expired after {2}", name, cluster.getName(),
                            JsonNodes.asText(claim.path("spec").path("expireAfter")));
                    deleted.add(instance.getInstanceId());
                    continue;
                }
                JsonNode node = nodesByName.get(clusterManager.deriveInstanceNodeName(instance, region));
                if (node != null && !EksAutoModeNodeClaims.saysJoined(claim, node)) {
                    exec(cluster, List.of("kubectl", "patch", "nodeclaim", name, "--subresource=status",
                            "--type=merge", "-p", EksAutoModeNodeClaims.joinedStatus(
                                    clusterManager.deriveInstanceNodeProviderId(instance, region),
                                    instance.getImageId(), node, clock.instant().toString())),
                            "patch nodeclaim " + name);
                }
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode NodeClaim {0} of cluster {1} isn''t in step yet: {2}", name,
                        cluster.getName(), e.getMessage());
            }
        }
        if (podList != null) {
            List<Instance> unclaimed = instancesOf(cluster, region, "pending", "running").stream()
                    .filter(i -> !listed.contains(names.get(i.getInstanceId()))).toList();
            if (!unclaimed.isEmpty()) {
                remakeNodeClaims(cluster, region, unclaimed, names, EksAutoModeNodes.requestsByNode(podList));
            }
        }
        Set<String> taken = new HashSet<>(listed);
        taken.addAll(names.values());
        return new ClaimSync(true, taken, deleted);
    }

    /**
     * Makes the NodeClaims of instances of pools that are still there whose claims are missing. A joined node's claim
     * requests what the pods bound to it request; one whose node hasn't joined requests nothing it can't know.
     */
    private void remakeNodeClaims(Cluster cluster, String region, List<Instance> unclaimed, Map<String, String> names,
                                  Map<String, long[]> requestsByNode) {
        Pools pools;
        try {
            pools = Pools.of(read(cluster, "nodepools"));
        } catch (RuntimeException e) {
            LOG.debugv("EKS Auto Mode NodePools of cluster {0} unreadable: {1}", cluster.getName(), e.getMessage());
            return;
        }
        for (Instance instance : unclaimed) {
            NodePool pool = pools.byName().get(tag(instance, POOL_TAG));
            Optional<Ec2InstanceTypeCatalog.CatalogInstanceType> type = instanceTypes.find(instance.getInstanceType());
            if (pool == null || type.isEmpty()) {
                continue;
            }
            String zone = zone(instance);
            makeNodeClaim(cluster, region, new Launch(pool, type.get(), zone,
                    EksAutoModeNodes.labels(type.get(), pool, zone), List.of()), instance,
                    names.get(instance.getInstanceId()),
                    instance.getImageId(),
                    pools.items().get(pool.name()),
                    requestsByNode.get(clusterManager.deriveInstanceNodeName(instance, region)));
        }
    }

    /**
     * The instances of deleted claims that are stopping or stopped, which the pass's pending and running ones leave
     * out, go too: a stopped node serves no pods, so its node is deleted without a drain and its instance terminated.
     * The next pass then ends the claim.
     */
    private void removeStoppedOfDeletedClaims(Cluster cluster, String region, Set<String> deletedInstances) {
        if (deletedInstances.isEmpty()) {
            return;
        }
        for (Instance instance : instancesOf(cluster, region, "stopping", "stopped")) {
            if (!deletedInstances.contains(instance.getInstanceId())) {
                continue;
            }
            try {
                clusterManager.removeJoinedNode(cluster, instance);
                ec2.terminateInstances(region, List.of(instance.getInstanceId()));
                LOG.infov("EKS Auto Mode removed stopped instance {0} of cluster {1}, whose claim was deleted",
                        instance.getInstanceId(), cluster.getName());
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode stopped instance {0} of cluster {1}, whose claim was deleted, wasn''t "
                        + "removed: {2}", instance.getInstanceId(), cluster.getName(), e.getMessage());
            }
        }
    }

    /**
     * Takes Karpenter's finalizer off a NodeClaim, keeping any other, and deletes it, as Karpenter does once its
     * instance is gone.
     */
    private void deleteNodeClaim(Cluster cluster, JsonNode claim) {
        String name = JsonNodes.asText(claim.path("metadata").path("name"));
        exec(cluster, List.of("kubectl", "patch", "nodeclaim", name, "--type=merge", "-p",
                EksAutoModeNodeClaims.withoutFinalizer(claim)), "patch nodeclaim " + name);
        exec(cluster, List.of("kubectl", "delete", "nodeclaim", name, "--ignore-not-found=true", "--wait=false"),
                "delete nodeclaim " + name);
    }

    /**
     * Approves the serving certificate requests of the cluster's Auto Mode nodes that name only their own instance, as
     * EKS does, so the API server reaches their kubelets for logs, exec and port-forward. A request that can't be
     * read or approved is logged and left for the next pass, the rest of this one going on.
     */
    private void approveServingCertificates(Cluster cluster, String region, List<Instance> launched) {
        Map<String, EksAutoModeServingCertificates.Node> nodes = new HashMap<>();
        for (Instance instance : launched) {
            String name = clusterManager.deriveInstanceNodeName(instance, region);
            Set<String> dnsNames = new HashSet<>(Set.of(name));
            if (instance.getPrivateDnsName() != null && !instance.getPrivateDnsName().isBlank()) {
                dnsNames.add(instance.getPrivateDnsName());
            }
            Set<String> addresses = instance.getPrivateIpAddress() == null ? Set.of()
                    : Set.of(instance.getPrivateIpAddress());
            nodes.put(name, new EksAutoModeServingCertificates.Node(name, dnsNames, addresses));
        }
        List<String> approvable;
        try {
            approvable = EksAutoModeServingCertificates.approvable(read(cluster, "csr"), nodes);
        } catch (RuntimeException e) {
            LOG.warnv("EKS Auto Mode couldn''t read the certificate requests of cluster {0}: {1}", cluster.getName(),
                    e.getMessage());
            return;
        }
        for (String request : approvable) {
            try {
                exec(cluster, List.of("kubectl", "certificate", "approve", request), "certificate approve " + request);
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode couldn''t approve certificate request {0} of cluster {1}: {2}", request,
                        cluster.getName(), e.getMessage());
            }
        }
    }

    private void apply(Cluster cluster, String json, String what) {
        exec(cluster, List.of(EksClusterManager.kubectlApply(json)), what);
    }

    /** Whether the cluster is still among the running ones, not deleted or being deleted. */
    private boolean stillRunning(Cluster cluster) {
        return eksService.runningClusters().stream().anyMatch(entry -> entry.value() != null
                && cluster.getArn().equals(entry.value().getArn()));
    }

    private Map<String, String> subnetZones(String region, Set<String> subnetIds) {
        Map<String, String> zones = new LinkedHashMap<>();
        if (!subnetIds.isEmpty()) {
            for (Subnet subnet : ec2.describeSubnets(region, List.copyOf(subnetIds), Map.of())) {
                zones.put(subnet.getSubnetId(), subnet.getAvailabilityZone());
            }
        }
        return zones;
    }

    private static String zone(Instance instance) {
        return instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone();
    }

    /**
     * Gives a launched node its pool's labels and taints, the instance type's {@code eks.amazonaws.com/instance-*}
     * labels among them, unless it has them.
     */
    private void markNode(Cluster cluster, String nodeName, JsonNode node,
                          Ec2InstanceTypeCatalog.CatalogInstanceType type, NodePool pool) {
        JsonNode current = node.path("metadata").path("labels");
        List<String> labelArgs = new ArrayList<>();
        EksAutoModeNodes.labels(type, pool, null).forEach((key, value) -> {
            if (!value.equals(JsonNodes.asText(current.path(key), null))) {
                labelArgs.add(key + "=" + value);
            }
        });
        if (!labelArgs.isEmpty()) {
            List<String> command = new ArrayList<>(List.of("kubectl", "label", "node", nodeName, "--overwrite"));
            command.addAll(labelArgs);
            exec(cluster, command, "label node " + nodeName);
        }
        Set<String> taints = new HashSet<>();
        node.path("spec").path("taints").forEach(t -> taints.add(taint(JsonNodes.asText(t.path("key")),
                JsonNodes.asText(t.path("value"), ""), JsonNodes.asText(t.path("effect")))));
        for (Taint taint : pool.taints()) {
            String spec = taint(taint.key(), taint.value(), taint.effect());
            if (!taints.contains(spec)) {
                exec(cluster, List.of("kubectl", "taint", "node", nodeName, spec, "--overwrite"),
                        "taint node " + nodeName);
            }
        }
    }

    /**
     * Whether {@code node} is {@code instance}'s, by its provider ID ({@code aws:///<zone>/<instance>}, as a kubelet
     * and Floci's own Ready node set it); {@code false} for no node.
     */
    private static boolean isNodeOf(JsonNode node, Instance instance) {
        return node != null && JsonNodes.asText(node.path("spec").path("providerID"), "")
                .endsWith("/" + instance.getInstanceId());
    }

    /** Adds {@code name} to {@code stray} when the node of that name is {@code instance}'s. */
    private static void addIfNodeOf(Set<String> stray, Map<String, JsonNode> nodesByName, String name,
                                    Instance instance) {
        if (name != null && isNodeOf(nodesByName.get(name), instance)) {
            stray.add(name);
        }
    }

    /**
     * Deletes the nodes of the cluster's Auto Mode instances that are shutting down or terminated: one that
     * registered after a pass read the nodes, while that pass terminated its instance, or whose deletion failed
     * after it. Only a node named after such an instance and whose provider ID is that instance's is touched, and
     * not one a live Auto Mode instance's node shares the name of, so the cluster's own node and other workers stay
     * whatever their labels, a worker that joined later under the same name included. A pass retries
     * while EC2 keeps the terminated instance, an hour as on AWS. A node left under an instance's private DNS name
     * from before Auto Mode nodes took their instance IDs, one a cluster kept from before this change has, is
     * deleted the same way, each pass until it is gone, whether the instance is live or terminated.
     */
    private void removeStrayNodes(Cluster cluster, String region, Map<String, JsonNode> nodesByName) {
        if (nodesByName.isEmpty()) {
            return;
        }
        Set<String> stray = new LinkedHashSet<>();
        for (Instance instance : instancesOf(cluster, region, "shutting-down", "terminated")) {
            // Only a node that is this instance's: another worker may have joined since under the same name.
            addIfNodeOf(stray, nodesByName, clusterManager.deriveInstanceNodeName(instance, region), instance);
            addIfNodeOf(stray, nodesByName, clusterManager.deriveInstanceDnsName(instance, region), instance);
        }
        List<Instance> live = instancesOf(cluster, region, "pending", "running", "stopping", "stopped");
        for (Instance instance : live) {
            String legacy = clusterManager.deriveInstanceDnsName(instance, region);
            if (legacy != null && !legacy.equals(clusterManager.deriveInstanceNodeName(instance, region))) {
                addIfNodeOf(stray, nodesByName, legacy, instance);
            }
        }
        if (stray.isEmpty()) {
            return;
        }
        for (Instance instance : live) {
            stray.remove(clusterManager.deriveInstanceNodeName(instance, region));
        }
        for (String name : stray) {
            try {
                exec(cluster, List.of("kubectl", "delete", "node", name, "--ignore-not-found=true", "--wait=false"),
                        "delete node " + name);
                nodesByName.remove(name);
                LOG.infov("EKS Auto Mode deleted node {0} of cluster {1}, no live instance''s node", name,
                        cluster.getName());
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode node {0} of cluster {1}, no live instance''s node, wasn''t deleted: {2}",
                        name, cluster.getName(), e.getMessage());
            }
        }
    }

    /**
     * Takes a node already tainted as disrupted out as Karpenter's termination does: drained (its pods evicted, so
     * one that tolerates the taint and arrived late goes elsewhere, its disruption budget kept, DaemonSet pods
     * left), then deleted, and its instance terminated. A drain that fails leaves the node for the next pass.
     * A joined node counts as served by its kubelet, as consolidation's Ready nodes are.
     */
    private void retire(Cluster cluster, String region, Instance instance, String nodeName, boolean joined) {
        retire(cluster, region, instance, nodeName, joined, joined);
    }

    /**
     * As above; {@code kubeletAnswers}: whether the node's kubelet is there to finish its pods' graceful shutdown,
     * the node Ready. A node whose kubelet doesn't answer (its instance stopped, or its kubelet down) would leave its
     * evicted pods terminating for good, and every drain timing out, so they go at once, as Karpenter doesn't wait on
     * pods stuck terminating on a node that's gone.
     */
    private void retire(Cluster cluster, String region, Instance instance, String nodeName, boolean joined,
                        boolean kubeletAnswers) {
        if (joined) {
            List<String> drain = new ArrayList<>(List.of("kubectl", "drain", nodeName, "--ignore-daemonsets",
                    "--delete-emptydir-data", "--force", "--timeout=10s"));
            if (!clusterManager.kubeletRegistersNode(instance) || !kubeletAnswers) {
                // Floci's own Ready node has no kubelet to finish a pod's graceful shutdown, nor has a node whose
                // kubelet is gone, so its evicted pods would stay terminating for good: they go at once, their
                // disruption budgets still kept.
                drain.add("--grace-period=0");
            }
            exec(cluster, drain, "drain node " + nodeName);
            clusterManager.removeJoinedNode(cluster, instance);
        }
        ec2.terminateInstances(region, List.of(instance.getInstanceId()));
    }

    /**
     * The NodePools of {@code kubectl get nodepools}, by name, as Auto Mode reads them and as they're listed (whose
     * UID and template a NodeClaim takes).
     */
    private record Pools(Map<String, NodePool> byName, Map<String, JsonNode> items) {
        static Pools of(JsonNode list) {
            Map<String, NodePool> byName = new HashMap<>();
            EksAutoModeNodes.nodePools(list).forEach(pool -> byName.put(pool.name(), pool));
            Map<String, JsonNode> items = new HashMap<>();
            list.path("items").forEach(item -> items.put(JsonNodes.asText(item.path("metadata").path("name")), item));
            return new Pools(byName, items);
        }
    }

    /** Whether a node's Ready condition is true: its kubelet answers. */
    private static boolean ready(JsonNode node) {
        return node != null && "True".equals(EksAutoModeNodes.conditionStatus(node, "Ready"));
    }

    /**
     * Whether a joined node doesn't serve pods: being deleted, or with a Ready condition that isn't true. One still
     * joining, or without a Ready condition yet, as Floci's own Ready node has none between its creation and its
     * status, isn't counted.
     */
    private static boolean unavailable(JsonNode node) {
        if (node == null) {
            return false;
        }
        if (!node.path("metadata").path("deletionTimestamp").isMissingNode()) {
            return true;
        }
        String ready = EksAutoModeNodes.conditionStatus(node, "Ready");
        return ready != null && !"True".equals(ready);
    }

    private static boolean disrupted(JsonNode node) {
        for (JsonNode taint : node.path("spec").path("taints")) {
            if (DISRUPTED_KEY.equals(JsonNodes.asText(taint.path("key"))) && "NoSchedule".equals(JsonNodes.asText(taint.path("effect")))) {
                return true;
            }
        }
        return false;
    }

    private static String taint(String key, String value, String effect) {
        return key + (value == null || value.isEmpty() ? "" : "=" + value) + ":" + effect;
    }

    /**
     * Takes the cluster's Auto Mode nodes out of it and terminates their instances, as turning compute off does. An
     * instance whose node can't be deleted is kept, so the next pass tries it again; the node of one that registered
     * while it terminated is deleted by a later pass.
     */
    synchronized void removeNodes(Cluster cluster, String region) {
        emptySince.remove(cluster.getArn());
        consolidation.forget(cluster.getArn());
        List<Instance> launched = instancesOf(cluster, region, "pending", "running", "stopping", "stopped");
        List<String> removed = new ArrayList<>();
        for (Instance instance : launched) {
            try {
                clusterManager.removeJoinedNode(cluster, instance);
                removed.add(instance.getInstanceId());
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode node of instance {0} of cluster {1} wasn''t deleted: {2}",
                        instance.getInstanceId(), cluster.getName(), e.getMessage());
            }
        }
        if (!removed.isEmpty()) {
            ec2.terminateInstances(region, removed);
            LOG.infov("EKS Auto Mode compute of cluster {0} is off: terminated {1}", cluster.getName(), removed);
        }
        // A worker that was joining can register while it terminates; its node goes on a later pass, as with compute
        // on, and so do the claims of the instances terminated, this pass or one whose claim deletion failed. The
        // nodes and claims are read only while EC2 still keeps such an instance.
        if (!instancesOf(cluster, region, "shutting-down", "terminated").isEmpty()) {
            Map<String, JsonNode> nodesByName = nodesByName(cluster);
            removeStrayNodes(cluster, region, nodesByName);
            syncNodeClaims(cluster, region, nodesByName, null);
        }
    }

    /** The cluster's Auto Mode instances and the instance profiles made for it go with it, as on AWS. */
    @Override
    public synchronized void clusterDeleted(Cluster cluster, String region) {
        emptySince.remove(cluster.getArn());
        consolidation.forget(cluster.getArn());
        removeAll(cluster, region);
        // EC2 ends an instance after TerminateInstances answers, and one shutting down still holds the cluster
        // security group, which EKS deletes next: wait until none is. One that doesn't end in time fails the
        // delete, which keeps the cluster for a retry.
        Instant deadline = Instant.now().plus(terminationWait);
        while (!instancesOf(cluster, region, "pending", "running", "stopping", "stopped", "shutting-down").isEmpty()) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("EKS Auto Mode instances of cluster " + cluster.getName()
                        + " didn't finish terminating within " + terminationWait);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the Auto Mode instances of cluster "
                        + cluster.getName() + " to terminate", e);
            }
        }
    }

    /** Terminates the cluster's Auto Mode instances and deletes the instance profiles made for it. */
    private void removeAll(Cluster cluster, String region) {
        List<Instance> launched = instancesOf(cluster, region, "pending", "running", "stopping", "stopped");
        if (!launched.isEmpty()) {
            ec2.terminateInstances(region, launched.stream().map(Instance::getInstanceId).toList());
        }
        for (InstanceProfile profile : iam.listInstanceProfiles(profilePath(cluster, region))) {
            for (String role : List.copyOf(profile.getRoleNames())) {
                iam.removeRoleFromInstanceProfile(profile.getInstanceProfileName(), role);
            }
            iam.deleteInstanceProfile(profile.getInstanceProfileName());
        }
    }

    /** The cluster's Auto Mode instances in one of {@code states}, found by the tags they were launched with. */
    /**
     * Of {@code launched}, the instances whose own kubelet registered a node that is Ready, by the node's name: where the
     * block storage driver's node part runs.
     */
    private Map<Instance, String> readyWorkers(String region, List<Instance> launched, Map<String, JsonNode> nodesByName) {
        Map<Instance, String> ready = new LinkedHashMap<>();
        for (Instance instance : launched) {
            String nodeName = clusterManager.deriveInstanceNodeName(instance, region);
            JsonNode node = nodesByName.get(nodeName);
            if (node != null && "True".equals(EksAutoModeNodes.conditionStatus(node, "Ready"))
                    && clusterManager.kubeletRegistersNode(instance)) {
                ready.put(instance, nodeName);
            }
        }
        return ready;
    }

    List<Instance> instancesOf(Cluster cluster, String region, String... states) {
        Map<String, List<String>> filters = Map.of(
                "tag:" + CLUSTER_TAG, List.of(cluster.getName()),
                "tag:" + MANAGED_LAUNCH_TAG, List.of(MANAGED_LAUNCH),
                "instance-state-name", List.of(states));
        return ec2.describeInstances(region, List.of(), filters).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .toList();
    }

    /**
     * The instance profile of a NodeClass's nodes, holding its role: {@code eks-<region>-<cluster>-<number>} on the
     * path {@code /eks/<region>/<cluster>/}, as Auto Mode names it (measured), made on first use.
     */
    private InstanceProfile instanceProfile(Cluster cluster, String region, String nodeClass, String role) {
        String number = Long.toUnsignedString(Long.parseUnsignedLong(
                Digests.sha256Hex(cluster.getArn() + "/" + nodeClass).substring(0, 15), 16));
        String name = "eks-" + region + "-" + cluster.getName() + "-" + number;
        InstanceProfile profile = iam.listInstanceProfiles(profilePath(cluster, region)).stream()
                .filter(p -> name.equals(p.getInstanceProfileName())).findFirst()
                .orElseGet(() -> iam.createInstanceProfile(name, profilePath(cluster, region)));
        if (!profile.getRoleNames().contains(role)) {
            for (String other : List.copyOf(profile.getRoleNames())) {
                iam.removeRoleFromInstanceProfile(name, other);
            }
            iam.addRoleToInstanceProfile(name, role);
        }
        return profile;
    }

    private static String profilePath(Cluster cluster, String region) {
        return "/eks/" + region + "/" + cluster.getName() + "/";
    }

    private static List<Tag> tags(Cluster cluster, NodePool pool) {
        return List.of(new Tag(CLUSTER_TAG, cluster.getName()), new Tag(AWS_CLUSTER_TAG, cluster.getName()),
                new Tag(POOL_TAG, pool.name()),
                new Tag(NODE_CLASS_TAG, pool.nodeClass()),
                new Tag(EksClusterManager.CLUSTER_OWNERSHIP_TAG_PREFIX + cluster.getName(), "owned"),
                new Tag(MANAGED_LAUNCH_TAG, MANAGED_LAUNCH));
    }

    /**
     * The CAs an Auto Mode node trusts, base64 encoded as {@code certificateAuthority} takes them: the cluster's, and
     * the client CA that signs the API server's certificate for kubelets, which EKS's one CA also signs. Null when the
     * cluster has no CA yet; the cluster's alone when {@code kubeletClientCa} is null.
     */
    static String certificateAuthorities(Cluster cluster, String kubeletClientCa) {
        if (cluster.getCertificateAuthority() == null || cluster.getCertificateAuthority().getData() == null) {
            return null;
        }
        String data = cluster.getCertificateAuthority().getData();
        if (kubeletClientCa == null) {
            return data;
        }
        String clusterCa = new String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8);
        String bundle = (clusterCa.endsWith("\n") ? clusterCa : clusterCa + "\n") + kubeletClientCa;
        return Base64.getEncoder().encodeToString(bundle.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * nodeadm's {@code NodeConfig} for the cluster, the user data an instance joins it with, its kubelet registering
     * the node under the instance ID with its pool's labels and taints, so a pod the pool's taints keep off never
     * lands there first. Its {@code apiServerEndpoint} is the one given, the API server's address in the cluster's
     * VPC when it has one, and its {@code certificateAuthority} the base64 encoded PEM given, which the kubelet trusts
     * for the API server and for the clients it serves. Its kubelet reserves {@code reserved} for the system, the
     * Docker host's size beyond the instance type's (none when null), so the node offers the type's CPU and memory,
     * as an Auto Mode node does; nodeadm adds its own reservations for the kubelet, as on AWS.
     */
    static String nodeConfig(Cluster cluster, Launch launch, String apiServerEndpoint, String certificateAuthority,
                             EksNodeCapacity.Reserved reserved) {
        StringBuilder yaml = new StringBuilder("""
                apiVersion: node.eks.aws/v1alpha1
                kind: NodeConfig
                spec:
                  cluster:
                """);
        yaml.append("    name: ").append(cluster.getName()).append('\n');
        if (apiServerEndpoint != null) {
            yaml.append("    apiServerEndpoint: ").append(apiServerEndpoint).append('\n');
        }
        if (certificateAuthority != null) {
            yaml.append("    certificateAuthority: ").append(certificateAuthority).append('\n');
        }
        if (cluster.getKubernetesNetworkConfig() != null && cluster.getKubernetesNetworkConfig().getServiceIpv4Cidr() != null) {
            yaml.append("    cidr: ").append(cluster.getKubernetesNetworkConfig().getServiceIpv4Cidr()).append('\n');
        }
        // nodeadm names the node by its instance ID, as Auto Mode's are named and authenticated, not its private DNS name.
        yaml.append("  featureGates:\n    InstanceIdNodeName: true\n");
        yaml.append("  kubelet:\n");
        if (reserved != null && (reserved.cpuMilli() > 0 || reserved.memoryMib() > 0)) {
            yaml.append("    config:\n      systemReserved:\n");
            yaml.append("        cpu: ").append(reserved.cpuMilli()).append("m\n");
            yaml.append("        memory: ").append(reserved.memoryMib()).append("Mi\n");
        }
        yaml.append("    flags:\n");
        yaml.append("    - --node-labels=").append(String.join(",", launch.labels().entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue()).toList())).append('\n');
        if (!launch.pool().taints().isEmpty()) {
            yaml.append("    - --register-with-taints=").append(String.join(",", launch.pool().taints().stream()
                    .map(t -> taint(t.key(), t.value(), t.effect())).toList())).append('\n');
        }
        return yaml.toString();
    }

    private static List<String> ids(JsonNode terms) {
        List<String> ids = new ArrayList<>();
        terms.forEach(term -> {
            if (!JsonNodes.asText(term.path("id"), "").isEmpty()) {
                ids.add(JsonNodes.asText(term.path("id")));
            }
        });
        return ids;
    }

    private static String tag(Instance instance, String key) {
        return instance.getTags() == null ? null : instance.getTags().stream()
                .filter(t -> key.equals(t.getKey())).map(Tag::getValue).findFirst().orElse(null);
    }

    private static List<String> podNames(Launch launch) {
        return launch.pods().stream().map(p -> p.namespace() + "/" + p.name()).toList();
    }

    /**
     * Keeps each pool's {@code status.resources} and {@code status.nodes} what its joined nodes have, as Karpenter
     * reports them: the sum of their capacity's CPU, memory and pods, and how many they are; and its
     * {@code status.conditions} what Karpenter's say (see {@link #poolConditions}). A pool whose status already says
     * so isn't written.
     */
    private void updatePoolStatus(Cluster cluster, String region, JsonNode poolList, List<Instance> launched,
                                  Map<String, JsonNode> nodesByName) {
        Set<String> nodeClasses = poolList.path("items").isEmpty() ? Set.of() : nodeClassNames(cluster);
        String now = clock.instant().truncatedTo(ChronoUnit.SECONDS).toString();
        Map<String, long[]> totals = new HashMap<>();
        for (Instance instance : launched) {
            JsonNode node = nodesByName.get(clusterManager.deriveInstanceNodeName(instance, region));
            if (node == null) {
                continue;
            }
            JsonNode capacity = node.path("status").path("capacity");
            long[] total = totals.computeIfAbsent(String.valueOf(tag(instance, POOL_TAG)), k -> new long[4]);
            total[0] += EksAutoModeNodes.cpuMillis(JsonNodes.asText(capacity.path("cpu"), ""));
            total[1] += EksAutoModeNodes.bytes(JsonNodes.asText(capacity.path("memory"), ""));
            total[2] += JsonNodes.asLong(capacity.path("pods"), 0);
            total[3]++;
        }
        for (JsonNode item : poolList.path("items")) {
            String name = JsonNodes.asText(item.path("metadata").path("name"));
            long[] total = totals.getOrDefault(name, new long[4]);
            ObjectNode resources = MAPPER.createObjectNode();
            resources.put("cpu", EksAutoModeNodes.cpuQuantity(total[0]));
            resources.put("memory", EksAutoModeNodes.memoryQuantity(total[1]));
            resources.put("pods", String.valueOf(total[2]));
            resources.put("nodes", String.valueOf(total[3]));
            JsonNode status = item.path("status");
            // NodeClasses that couldn't be read leave the pool's conditions as they are.
            JsonNode conditions = nodeClasses == null ? status.path("conditions")
                    : poolConditions(item, nodeClasses.contains(EksAutoModeNodes.nodeClassName(item)), now);
            if (resources.equals(status.path("resources")) && JsonNodes.asLong(status.path("nodes"), -1) == total[3]
                    && conditions.equals(status.path("conditions"))) {
                continue;
            }
            ObjectNode patch = MAPPER.createObjectNode();
            // The pool as listed: an edit since makes the patch conflict, and the next pass works from the edit.
            JsonNode resourceVersion = item.path("metadata").path("resourceVersion");
            if (resourceVersion.isString()) {
                patch.putObject("metadata").set("resourceVersion", resourceVersion);
            }
            ObjectNode patchStatus = patch.putObject("status");
            patchStatus.set("resources", resources);
            patchStatus.put("nodes", total[3]);
            if (nodeClasses != null) {
                patchStatus.set("conditions", conditions);
            }
            try {
                exec(cluster, List.of("kubectl", "patch", "nodepool", name, "--subresource=status", "--type=merge",
                        "-p", patch.toString()), "patch nodepool " + name);
            } catch (RuntimeException e) {
                LOG.warnv("EKS Auto Mode NodePool {0} of cluster {1} doesn''t show its nodes yet: {2}", name,
                        cluster.getName(), e.getMessage());
            }
        }
    }

    /** The names of the cluster's NodeClasses, or {@code null} when they can't be read. */
    private Set<String> nodeClassNames(Cluster cluster) {
        try {
            Set<String> names = new HashSet<>();
            for (JsonNode nodeClass : read(cluster, "nodeclasses").path("items")) {
                names.add(JsonNodes.asText(nodeClass.path("metadata").path("name")));
            }
            return names;
        } catch (RuntimeException e) {
            LOG.warnv("EKS Auto Mode NodePools of cluster {0} keep their conditions until the next pass: {1}",
                    cluster.getName(), e.getMessage());
            return null;
        }
    }

    /**
     * The {@code status.conditions} Karpenter keeps on a NodePool, as its nodepool validation and readiness
     * controllers set them through operatorpkg's condition set: {@code ValidationSucceeded} (True: Floci doesn't run
     * Karpenter's runtime validation), {@code NodeClassReady} (False with {@code NodeClassNotFound} while the pool's
     * NodeClass doesn't exist, which is what Floci launches from), and their root {@code Ready}, True when both are,
     * else False with {@code UnhealthyDependents} naming those that aren't. A condition whose status is unchanged
     * keeps its {@code lastTransitionTime}, and each carries the pool's generation as its {@code observedGeneration}.
     * They replace the pool's conditions of their types where those stand and are added after the others; conditions
     * of other types stay as they are, as operatorpkg's condition set only sets its own.
     */
    private static ArrayNode poolConditions(JsonNode pool, boolean nodeClassFound, String now) {
        ArrayNode conditions = MAPPER.createArrayNode();
        poolCondition(conditions, pool, "ValidationSucceeded", "True", "ValidationSucceeded", "", now);
        if (nodeClassFound) {
            poolCondition(conditions, pool, "NodeClassReady", "True", "NodeClassReady", "", now);
            poolCondition(conditions, pool, "Ready", "True", "Ready", "", now);
        } else {
            poolCondition(conditions, pool, "NodeClassReady", "False", "NodeClassNotFound",
                    "NodeClass not found on cluster", now);
            poolCondition(conditions, pool, "Ready", "False", "UnhealthyDependents", "NodeClassReady=False", now);
        }
        Map<String, JsonNode> byType = new LinkedHashMap<>();
        conditions.forEach(condition -> byType.put(JsonNodes.asText(condition.path("type")), condition));
        ArrayNode merged = MAPPER.createArrayNode();
        for (JsonNode current : pool.path("status").path("conditions")) {
            JsonNode replacement = byType.remove(JsonNodes.asText(current.path("type")));
            merged.add(replacement == null ? current : replacement);
        }
        byType.values().forEach(merged::add);
        return merged;
    }

    private static void poolCondition(ArrayNode conditions, JsonNode pool, String type, String status, String reason,
                                      String message, String now) {
        JsonNode current = EksAutoModeNodes.condition(pool, type);
        String since = status.equals(JsonNodes.asText(current.path("status"), ""))
                ? JsonNodes.asText(current.path("lastTransitionTime"), now) : now;
        // The pool's own generation node, so a status read back compares equal to the one written.
        JsonNode generation = pool.path("metadata").path("generation");
        ObjectNode condition = EksAutoModeNodes.addCondition(conditions, type, status, reason, message, since);
        if (generation.isNumber()) {
            condition.set("observedGeneration", generation);
        }
    }

    /** The cluster's nodes by name. */
    private Map<String, JsonNode> nodesByName(Cluster cluster) {
        Map<String, JsonNode> nodesByName = new HashMap<>();
        for (JsonNode node : read(cluster, "nodes").path("items")) {
            nodesByName.put(JsonNodes.asText(node.path("metadata").path("name")), node);
        }
        return nodesByName;
    }

    private JsonNode read(Cluster cluster, String kind) {
        List<String> command = "nodes".equals(kind) || "nodepools".equals(kind) || "nodeclasses".equals(kind)
                || "nodeclaims".equals(kind) || "csr".equals(kind) || "pv".equals(kind)
                ? List.of("kubectl", "get", kind, "-o", "json") : List.of("kubectl", "get", kind, "-A", "-o", "json");
        return readJson(cluster, command, "get " + kind);
    }

    private JsonNode readJson(Cluster cluster, List<String> command, String what) {
        ContainerExec.Result result = exec(cluster, command, what);
        try {
            return MAPPER.readTree(result.stdout());
        } catch (Exception e) {
            throw new IllegalStateException("kubectl " + what + " returned no JSON: " + e.getMessage(), e);
        }
    }

    private ContainerExec.Result exec(Cluster cluster, List<String> command, String what) {
        ContainerExec.Result result = clusterManager.execInContainerForResult(cluster.getContainerId(),
                command.toArray(String[]::new), 15);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("kubectl " + what + " failed: " + result.summary());
        }
        return result;
    }
}
