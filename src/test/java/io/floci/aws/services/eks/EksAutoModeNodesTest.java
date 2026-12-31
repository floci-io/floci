package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.eks.EksAutoModeNodes.Launch;
import io.floci.aws.services.eks.EksAutoModeNodes.NodePool;
import io.floci.aws.services.eks.EksAutoModeNodes.PendingPod;
import io.floci.aws.services.eks.EksAutoModeNodes.PoolNode;
import io.floci.aws.services.eks.EksAutoModeNodes.Requirement;
import io.floci.aws.services.eks.EksAutoModeNodes.Toleration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksAutoModeNodesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The built-in pools as Floci installs them, with only the fields the planner reads. */
    private static final String POOLS = """
            {"items": [
              {"metadata": {"name": "general-purpose"}, "spec": {"template": {"spec": {
                "nodeClassRef": {"name": "default"},
                "requirements": [
                  {"key": "karpenter.sh/capacity-type", "operator": "In", "values": ["on-demand"]},
                  {"key": "eks.amazonaws.com/instance-category", "operator": "In", "values": ["c", "m", "r"]},
                  {"key": "eks.amazonaws.com/instance-generation", "operator": "Gt", "values": ["4"]},
                  {"key": "kubernetes.io/arch", "operator": "In", "values": ["amd64"]},
                  {"key": "kubernetes.io/os", "operator": "In", "values": ["linux"]}]}}}},
              {"metadata": {"name": "system"}, "spec": {"template": {"spec": {
                "nodeClassRef": {"name": "default"},
                "requirements": [
                  {"key": "eks.amazonaws.com/instance-category", "operator": "In", "values": ["c", "m", "r"]},
                  {"key": "eks.amazonaws.com/instance-generation", "operator": "Gt", "values": ["4"]},
                  {"key": "kubernetes.io/arch", "operator": "In", "values": ["amd64", "arm64"]}],
                "taints": [{"key": "CriticalAddonsOnly", "effect": "NoSchedule"}]}}}}
            ]}""";
    private static final List<CatalogInstanceType> TYPES = List.of(
            type("t3.medium", 2, 4096, "x86_64"),
            type("c7a.medium", 1, 2048, "x86_64"),
            type("c7a.large", 2, 4096, "x86_64"),
            type("c7a.xlarge", 4, 8192, "x86_64"),
            type("m7a.large", 2, 8192, "x86_64"),
            type("c7g.large", 2, 4096, "arm64"),
            type("m4.large", 2, 8192, "x86_64"));

    /**
     * A node is sized for the DaemonSet pods that would run on it as well, as Karpenter sizes it: 1900m of workload
     * and 400m of daemons don't fit 2 vCPUs. A daemon whose node selector leaves the node out doesn't count, nor one
     * pinned to a named node; one with another term a new node matches does.
     */
    @Test
    void aNodeIsSizedForTheDaemonSetPodsItWouldRunToo() throws Exception {
        String daemonSets = """
                {"items": [
                  {"metadata": {"namespace": "kube-system", "name": "agent"}, "spec": {"template": {"spec": {
                    "containers": [{"resources": {"requests": {"cpu": "300m", "memory": "64Mi"}}}]}}}},
                  {"metadata": {"namespace": "kube-system", "name": "arm-only"}, "spec": {"template": {"spec": {
                    "nodeSelector": {"kubernetes.io/arch": "arm64"},
                    "containers": [{"resources": {"requests": {"cpu": "1"}}}]}}}},
                  {"metadata": {"namespace": "kube-system", "name": "pinned"}, "spec": {"template": {"spec": {
                    "affinity": {"nodeAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [
                      {"matchFields": [{"key": "metadata.name", "operator": "In", "values": ["old-node"]}]}]}}},
                    "containers": [{"resources": {"requests": {"cpu": "1"}}}]}}}},
                  {"metadata": {"namespace": "kube-system", "name": "either"}, "spec": {"template": {"spec": {
                    "affinity": {"nodeAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [
                      {"matchFields": [{"key": "metadata.name", "operator": "In", "values": ["old-node"]}]},
                      {"matchExpressions": [{"key": "kubernetes.io/arch", "operator": "In", "values": ["amd64"]}]}]}}},
                    "containers": [{"resources": {"requests": {"cpu": "100m"}}}]}}}}
                ]}""";
        List<PendingPod> daemons = EksAutoModeNodes.daemonPods(json(daemonSets));
        // Terms are alternatives: "either" may run on any amd64 node, whatever its first term pins.
        assertEquals(List.of("agent", "arm-only", "either"), daemons.stream().map(PendingPod::name).toList());
        PendingPod big = pod("big", "1700m", "64Mi");

        assertEquals("c7a.large", EksAutoModeNodes.plan(pools(), List.of(big), TYPES, Map.of())
                .getFirst().instanceType().instanceType);
        assertEquals("c7a.xlarge", EksAutoModeNodes.plan(pools(), List.of(big), TYPES, Map.of(), daemons)
                .getFirst().instanceType().instanceType);
        assertEquals(400, EksAutoModeNodes.daemonRequests(daemons,
                EksAutoModeNodes.labels(TYPES.get(2), pools().getFirst(), null), List.of())[0]);
    }

    /**
     * A node is sized by what it offers pods once its kubelet reserves its share, as Karpenter sizes it: a 2000m pod
     * doesn't fit the 1930m a 2-vCPU node offers, so it gets a 4-vCPU node; a 1900m one fits a 2-vCPU node.
     */
    @Test
    void aNodeIsSizedByWhatItOffersPodsNotItsWholeType() throws Exception {
        assertEquals("c7a.xlarge", EksAutoModeNodes.plan(pools(), List.of(pod("whole", "2000m", "64Mi")), TYPES,
                Map.of()).getFirst().instanceType().instanceType);
        assertEquals("c7a.large", EksAutoModeNodes.plan(pools(), List.of(pod("fits", "1900m", "64Mi")), TYPES,
                Map.of()).getFirst().instanceType().instanceType);
    }

    /**
     * A consolidation's replacement is sized the same way: a 2-vCPU node doesn't hold a 1950m pod, which fits its
     * whole size but not the 1930m it offers pods.
     */
    @Test
    void aReplacementHoldsOnlyWhatItsNodeOffersPods() throws Exception {
        CatalogInstanceType large = TYPES.get(2);
        Launch launch = new Launch(pools().getFirst(), large, null, Map.of(), List.of());

        assertFalse(EksAutoModeConsolidation.holds(launch, List.of(pod("web", "1950m", "64Mi")), List.of(), null));
        assertTrue(EksAutoModeConsolidation.holds(launch, List.of(pod("web", "1900m", "64Mi")), List.of(), null));
    }

    /**
     * A pod's zone spread constraint the scheduler enforces ({@code DoNotSchedule}, the default) is read, counting the
     * pods its selector names in its own namespace; one that only prefers a spread, or spreads over another key, isn't.
     */
    @Test
    void aPendingPodsEnforcedZoneSpreadIsRead() throws Exception {
        String pods = """
                {"items": [{"metadata": {"namespace": "shop", "name": "web-1", "labels": {"app": "web"}},
                  "spec": {"containers": [{"resources": {"requests": {"cpu": "100m"}}}],
                           "topologySpreadConstraints": [
                             {"maxSkew": 2, "topologyKey": "topology.kubernetes.io/zone",
                              "labelSelector": {"matchLabels": {"app": "web"}}},
                             {"maxSkew": 1, "topologyKey": "topology.kubernetes.io/zone",
                              "whenUnsatisfiable": "ScheduleAnyway", "labelSelector": {"matchLabels": {"app": "web"}}},
                             {"maxSkew": 1, "topologyKey": "kubernetes.io/hostname",
                              "whenUnsatisfiable": "DoNotSchedule", "labelSelector": {"matchLabels": {"app": "web"}}}]},
                  "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                             "reason": "Unschedulable"}]}}]}""";

        PendingPod pod = EksAutoModeNodes.unschedulablePods(json(pods)).getFirst();

        assertEquals(List.of(new EksAutoModeNodes.ZoneSpread(new EksAutoModeNodes.PodTerm(Map.of("app", "web"),
                List.of(), Set.of("shop")), 2)), pod.zoneSpread());
    }

    /** Claims of the shop namespace: {@code data} bound to {@code pv-zonal}, {@code pins} to {@code pv-pinned}. */
    private static final String CLAIMS = """
            {"items": [
              {"metadata": {"namespace": "shop", "name": "data"}, "spec": {"volumeName": "pv-zonal"}},
              {"metadata": {"namespace": "shop", "name": "web-1-scratch"}, "spec": {"volumeName": "pv-zonal"}},
              {"metadata": {"namespace": "shop", "name": "pins"}, "spec": {"volumeName": "pv-pinned"}},
              {"metadata": {"namespace": "shop", "name": "waiting"}, "spec": {}}]}""";
    /**
     * Volumes: one in us-east-1b on Auto Mode compute, as Auto Mode's EBS driver gives them, one pinned to a named
     * node, and one with no node affinity.
     */
    private static final String VOLUMES = """
            {"items": [
              {"metadata": {"name": "pv-zonal"}, "spec": {"nodeAffinity": {"required": {"nodeSelectorTerms": [
                {"matchExpressions": [
                  {"key": "eks.amazonaws.com/compute-type", "operator": "In", "values": ["auto"]},
                  {"key": "topology.ebs.csi.eks.amazonaws.com/zone", "operator": "In", "values": ["us-east-1b"]}]}]}}}},
              {"metadata": {"name": "pv-pinned"}, "spec": {"nodeAffinity": {"required": {"nodeSelectorTerms": [
                {"matchFields": [{"key": "metadata.name", "operator": "In", "values": ["node-x"]}]}]}}}},
              {"metadata": {"name": "pv-free"}, "spec": {}}]}""";

    /** A pending pod of the shop namespace with {@code volumes} and {@code affinity} (a JSON member or empty). */
    private static String pendingShopPod(String volumes, String affinity) {
        return """
                {"items": [{"metadata": {"namespace": "shop", "name": "web-1"},
                  "spec": {"containers": [{"resources": {"requests": {"cpu": "100m"}}}], "volumes": [%s]%s},
                  "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                             "reason": "Unschedulable"}]}}]}""".formatted(volumes, affinity);
    }

    /**
     * A pending pod must also meet the node affinity of each volume bound to its claims, as Karpenter reads a bound
     * volume's topology, the EBS driver's zone key read as the zone label: its own terms and the volume's are kept
     * apart and both checked against a node. A generic ephemeral volume's claim is {@code <pod>-<volume>}.
     */
    @Test
    void aPendingPodMeetsItsBoundVolumesNodeAffinity() throws Exception {
        String affinity = """
                , "affinity": {"nodeAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [
                  {"matchExpressions": [{"key": "kubernetes.io/arch", "operator": "In", "values": ["amd64"]}]},
                  {"matchExpressions": [{"key": "kubernetes.io/arch", "operator": "In", "values": ["arm64"]}]}]}}}""";
        EksAutoModeNodes.ClaimedVolumes volumes = EksAutoModeNodes.ClaimedVolumes.of(json(CLAIMS), json(VOLUMES));
        Requirement auto = new Requirement("eks.amazonaws.com/compute-type", "In", List.of("auto"));
        Requirement zoneB = new Requirement("topology.kubernetes.io/zone", "In", List.of("us-east-1b"));

        PendingPod claimed = EksAutoModeNodes.unschedulablePods(json(pendingShopPod(
                "{\"name\": \"d\", \"persistentVolumeClaim\": {\"claimName\": \"data\"}}", affinity)), volumes)
                .getFirst();
        PendingPod ephemeral = EksAutoModeNodes.unschedulablePods(json(pendingShopPod(
                "{\"name\": \"scratch\", \"ephemeral\": {}}", "")), volumes).getFirst();

        assertEquals(List.of(List.of(new Requirement("kubernetes.io/arch", "In", List.of("amd64"))),
                List.of(new Requirement("kubernetes.io/arch", "In", List.of("arm64")))), claimed.affinityTerms());
        assertEquals(List.of(List.of(List.of(auto, zoneB))), claimed.volumeTerms());
        assertTrue(claimed.fits(Map.of("kubernetes.io/arch", "arm64", "eks.amazonaws.com/compute-type", "auto",
                "topology.kubernetes.io/zone", "us-east-1b"), List.of()));
        assertFalse(claimed.fits(Map.of("kubernetes.io/arch", "amd64", "eks.amazonaws.com/compute-type", "auto",
                "topology.kubernetes.io/zone", "us-east-1a"), List.of()));
        assertFalse(claimed.fits(Map.of("eks.amazonaws.com/compute-type", "auto",
                "topology.kubernetes.io/zone", "us-east-1b"), List.of()));
        assertEquals(List.of(), ephemeral.affinityTerms());
        assertEquals(List.of(List.of(List.of(auto, zoneB))), ephemeral.volumeTerms());
        assertTrue(ephemeral.fits(Map.of("eks.amazonaws.com/compute-type", "auto",
                "topology.kubernetes.io/zone", "us-east-1b"), List.of()));
        assertFalse(ephemeral.fits(Map.of("eks.amazonaws.com/compute-type", "auto",
                "topology.kubernetes.io/zone", "us-east-1a"), List.of()));
    }

    /**
     * A volume counts once, however many of a pod's volume entries name its claim, and its terms stay apart from the
     * pod's own, so a pod naming one two-term volume 25 times holds one entry of two terms.
     */
    @Test
    void aVolumeNamedManyTimesCountsOnce() throws Exception {
        String twoTerms = """
                {"items": [{"metadata": {"name": "pv-zonal"}, "spec": {"nodeAffinity": {"required": {"nodeSelectorTerms": [
                  {"matchExpressions": [{"key": "topology.kubernetes.io/zone", "operator": "In", "values": ["us-east-1a"]}]},
                  {"matchExpressions": [{"key": "topology.kubernetes.io/zone", "operator": "In", "values": ["us-east-1b"]}]}]}}}}]}""";
        String entries = IntStream.range(0, 25)
                .mapToObj(i -> "{\"name\": \"d" + i + "\", \"persistentVolumeClaim\": {\"claimName\": \"data\"}}")
                .collect(Collectors.joining(", "));
        EksAutoModeNodes.ClaimedVolumes volumes = EksAutoModeNodes.ClaimedVolumes.of(json(CLAIMS), json(twoTerms));

        PendingPod pod = EksAutoModeNodes.unschedulablePods(json(pendingShopPod(entries, "")), volumes).getFirst();

        assertEquals(1, pod.volumeTerms().size());
        assertEquals(2, pod.volumeTerms().getFirst().size());
        assertEquals(List.of(), pod.affinityTerms());
        assertTrue(pod.fits(Map.of("topology.kubernetes.io/zone", "us-east-1b"), List.of()));
        assertFalse(pod.fits(Map.of("topology.kubernetes.io/zone", "us-east-1c"), List.of()));
    }

    /**
     * A claim not bound yet, and a volume with no node affinity, ask nothing of the node; a volume pinned to a named
     * node leaves the pod out, as no new node could take it. Without claims, nothing is read.
     */
    @Test
    void aPendingPodsUnboundClaimAsksNothingAndAPinnedVolumeLeavesItOut() throws Exception {
        EksAutoModeNodes.ClaimedVolumes volumes = EksAutoModeNodes.ClaimedVolumes.of(json(CLAIMS), json(VOLUMES));
        String waiting = pendingShopPod("{\"name\": \"w\", \"persistentVolumeClaim\": {\"claimName\": \"waiting\"}}", "");
        String pinned = pendingShopPod("{\"name\": \"p\", \"persistentVolumeClaim\": {\"claimName\": \"pins\"}}", "");
        String noClaim = pendingShopPod("{\"name\": \"tmp\", \"emptyDir\": {}}", "");

        assertEquals(List.of(), EksAutoModeNodes.unschedulablePods(json(waiting), volumes).getFirst().volumeTerms());
        assertEquals(List.of(), EksAutoModeNodes.unschedulablePods(json(pinned), volumes));
        assertTrue(EksAutoModeNodes.claimsVolumes(json(waiting)));
        assertFalse(EksAutoModeNodes.claimsVolumes(json(noClaim)));
    }

    /**
     * A pod bound to a node counts, for consolidation, as fitting only where its volumes could be attached, and one
     * with a volume pinned to a named node keeps its node.
     */
    @Test
    void aBoundPodsVolumesDecideWhereItCouldMove() throws Exception {
        String pods = """
                {"items": [
                  {"metadata": {"namespace": "shop", "name": "db"},
                   "spec": {"nodeName": "node-a", "volumes": [{"name": "d", "persistentVolumeClaim": {"claimName": "data"}}],
                            "containers": [{"resources": {"requests": {"cpu": "100m"}}}]}, "status": {"phase": "Running"}},
                  {"metadata": {"namespace": "shop", "name": "cache"},
                   "spec": {"nodeName": "node-b", "volumes": [{"name": "p", "persistentVolumeClaim": {"claimName": "pins"}}],
                            "containers": [{"resources": {"requests": {"cpu": "100m"}}}]}, "status": {"phase": "Running"}}]}""";
        EksAutoModeNodes.ClaimedVolumes volumes = EksAutoModeNodes.ClaimedVolumes.of(json(CLAIMS), json(VOLUMES));

        Map<String, EksAutoModeNodes.NodeWorkload> byNode = EksAutoModeNodes.workloadPods(json(pods), volumes);

        assertTrue(EksAutoModeNodes.claimsVolumes(json(pods)));
        assertEquals(List.of(List.of(List.of(new Requirement("eks.amazonaws.com/compute-type", "In", List.of("auto")),
                new Requirement("topology.kubernetes.io/zone", "In", List.of("us-east-1b"))))),
                byNode.get("node-a").pods().getFirst().volumeTerms());
        assertFalse(byNode.get("node-a").kept());
        assertTrue(byNode.get("node-b").kept());
    }

    /**
     * A node in a zone a pod's spread refuses has no room for it, as the scheduler won't place it there: with a web
     * pod in zone a already, the next goes to the node in zone b; with only zone a's node, it waits for a new one.
     */
    @Test
    void aNodeInAZoneTheSpreadRefusesHasNoRoom() throws Exception {
        NodePool pool = pools().getFirst();
        PoolNode inA = new PoolNode("i-a", pool, TYPES.get(2), "eu-a", 0, 0);
        PoolNode inB = new PoolNode("i-b", pool, TYPES.get(2), "eu-b", 0, 0);

        EksAutoModeNodes.Room both = EksAutoModeNodes.withoutRoom(List.of(spreadingPod("web-2")), List.of(inA, inB),
                webPodInZoneA());
        EksAutoModeNodes.Room onlyA = EksAutoModeNodes.withoutRoom(List.of(spreadingPod("web-2")), List.of(inA),
                webPodInZoneA());

        assertEquals(Set.of("i-b"), both.counted());
        assertEquals(List.of("web-2"), onlyA.left().stream().map(PendingPod::name).toList());
    }

    /** A spreading pod's new node goes to the pool's zone with the fewest of the pods it counts. */
    @Test
    void aSpreadingPodsNodeGoesToTheZoneWithTheFewest() throws Exception {
        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(spreadingPod("web-2")), TYPES,
                Map.of("default", List.of("eu-a", "eu-b")), List.of(), null, Map.of(), webPodInZoneA());

        assertEquals(List.of("eu-b"), launches.stream().map(Launch::zone).toList());
    }

    /**
     * Two spreading pods with none placed yet get a node in each zone, as Karpenter spreads them, where pods without
     * a spread share one node.
     */
    @Test
    void twoSpreadingPodsGetANodeInEachZone() throws Exception {
        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(spreadingPod("web-1"), spreadingPod("web-2")),
                TYPES, Map.of("default", List.of("eu-a", "eu-b")), List.of(), null, Map.of(),
                EksAutoModeNodes.Zones.none());
        List<Launch> unspread = EksAutoModeNodes.plan(pools(), List.of(pod("a", "100m", "64Mi"),
                pod("b", "100m", "64Mi")), TYPES, Map.of("default", List.of("eu-a", "eu-b")));

        assertEquals(List.of("eu-a", "eu-b"), launches.stream().map(Launch::zone).toList());
        assertEquals(1, unspread.size());
    }

    /**
     * Spreading pods join a zone's node only while one node holds them all: with zone b holding two of the pods they
     * count, four 3-CPU pods put one in zone a, on the 4-vCPU node a pass can launch there, and the others wait for
     * the next pass rather than count in zone a and send one to zone b for nothing.
     */
    @Test
    void spreadingPodsCountInAZoneOnlyAsFarAsItsNodeHoldsThem() throws Exception {
        String node = "{\"metadata\": {\"name\": \"%s\", \"labels\": {\"topology.kubernetes.io/zone\": \"%s\", "
                + "\"karpenter.sh/nodepool\": \"general-purpose\"}}}";
        String pod = "{\"metadata\": {\"namespace\": \"default\", \"name\": \"%s\", \"labels\": {\"app\": \"web\"}}, "
                + "\"spec\": {\"nodeName\": \"n-b\"}, \"status\": {\"phase\": \"Running\"}}";
        EksAutoModeNodes.Zones twoInB = EksAutoModeNodes.Zones.of(json("{\"items\": [" + pod.formatted("web-1") + ", "
                + pod.formatted("web-2") + "]}"), Map.of("n-a", json(node.formatted("n-a", "eu-a")),
                "n-b", json(node.formatted("n-b", "eu-b"))));
        List<PendingPod> big = List.of(bigSpreadingPod("web-3"), bigSpreadingPod("web-4"), bigSpreadingPod("web-5"),
                bigSpreadingPod("web-6"));

        List<Launch> launches = EksAutoModeNodes.plan(pools(), big, TYPES, Map.of("default", List.of("eu-a", "eu-b")),
                List.of(), null, Map.of(), twoInB);

        assertEquals(List.of("eu-a"), launches.stream().map(Launch::zone).toList());
        assertEquals(List.of("web-3"), launches.getFirst().pods().stream().map(PendingPod::name).toList());
    }

    /**
     * A spreading pod joins a zone's group only when the node the group would get holds them all, as {@code launch}
     * picks it: a 1500m pod would need the 4-vCPU type beside a 500m pod that selects the 2-vCPU one, which no single
     * node is, so it waits for the next pass rather than count on a node it won't get.
     */
    @Test
    void aSpreadingPodThatCantShareItsZonesNodeWaits() throws Exception {
        PendingPod pinned = spreadingPod("web-1", Map.of("node.kubernetes.io/instance-type", "c7a.large"),
                Map.of("app", "web"));
        PendingPod small = new PendingPod(pinned.namespace(), "web-1", 500, pinned.memoryBytes(),
                pinned.nodeSelector(), pinned.affinityTerms(), pinned.tolerations(), pinned.labels(),
                pinned.antiAffinity(), pinned.zoneSpread());
        PendingPod flexible = spreadingPod("web-2");
        PendingPod larger = new PendingPod(flexible.namespace(), "web-2", 1500, flexible.memoryBytes(),
                flexible.nodeSelector(), flexible.affinityTerms(), flexible.tolerations(), flexible.labels(),
                flexible.antiAffinity(), flexible.zoneSpread());

        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(small, larger), TYPES,
                Map.of("default", List.of("eu-a")), List.of(), null, Map.of(), EksAutoModeNodes.Zones.none());

        assertEquals(List.of(List.of("web-1")), launches.stream()
                .map(launch -> launch.pods().stream().map(PendingPod::name).toList()).toList());
    }

    /** A web pod spreading over zones, requesting 3 CPUs. */
    private static PendingPod bigSpreadingPod(String name) {
        PendingPod small = spreadingPod(name);
        return new PendingPod(small.namespace(), name, 3000, small.memoryBytes(), small.nodeSelector(),
                small.affinityTerms(), small.tolerations(), small.labels(), small.antiAffinity(), small.zoneSpread());
    }

    /** Pods that spread over zones get one node a zone, each counted against the pool's limits before the next. */
    @Test
    void aPoolLimitedToOneNodeGetsOneNodeForPodsThatSpread() throws Exception {
        List<NodePool> limited = EksAutoModeNodes.nodePools(json(POOLS.replaceFirst("\"spec\": \\{\"template\"",
                "\"spec\": {\"limits\": {\"nodes\": \"1\"}, \"template\"")));

        List<Launch> launches = EksAutoModeNodes.plan(limited, List.of(spreadingPod("web-1"), spreadingPod("web-2")),
                TYPES, Map.of("default", List.of("eu-a", "eu-b")), List.of(), null, Map.of(),
                EksAutoModeNodes.Zones.none());

        assertEquals(List.of("eu-a"), launches.stream().map(Launch::zone).toList());
    }

    /**
     * The zones a pod's spread counts are those it could run in: a pod its node selector keeps to zone a gets a node
     * there, though the NodeClass's zone b has none of the pods it counts.
     */
    @Test
    void aPodKeptToOneZoneGetsItsNodeThereWhateverTheOtherZonesHave() throws Exception {
        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(spreadingPod("web-2",
                        Map.of("topology.kubernetes.io/zone", "eu-a"), Map.of("app", "web"))), TYPES,
                Map.of("default", List.of("eu-a", "eu-b")), List.of(), null, Map.of(), webPodInZoneA());

        assertEquals(List.of("eu-a"), launches.stream().map(Launch::zone).toList());
    }

    /**
     * The zones a spread counts are those the pool can launch in: a pool kept to zone a, whose NodeClass also has
     * subnets in zone b and whose only node is in zone a, gets its spreading pod a node in zone a, as zone b is no
     * domain the pod could land in.
     */
    @Test
    void aSpreadCountsOnlyTheZonesThePoolAllows() throws Exception {
        NodePool zoneA = new NodePool("general-purpose", "default",
                List.of(new Requirement("topology.kubernetes.io/zone", "In", List.of("eu-a"))), List.of(), Map.of(),
                0, null, List.of());

        String node = "{\"metadata\": {\"name\": \"n-a\", \"labels\": {\"topology.kubernetes.io/zone\": \"eu-a\", "
                + "\"karpenter.sh/nodepool\": \"general-purpose\"}}}";
        EksAutoModeNodes.Zones webOnItsOnlyNode = EksAutoModeNodes.Zones.of(json("{\"items\": [{\"metadata\": "
                + "{\"namespace\": \"default\", \"name\": \"web-1\", \"labels\": {\"app\": \"web\"}}, \"spec\": "
                + "{\"nodeName\": \"n-a\"}, \"status\": {\"phase\": \"Running\"}}]}"), Map.of("n-a", json(node)));

        List<Launch> launches = EksAutoModeNodes.plan(List.of(zoneA), List.of(spreadingPod("web-2")), TYPES,
                Map.of("default", List.of("eu-a", "eu-b")), List.of(), null, Map.of(), webOnItsOnlyNode);

        assertEquals(List.of("eu-a"), launches.stream().map(Launch::zone).toList());
    }

    /**
     * A spread counts only pods on nodes the pod's node selector and required affinity accept, as Kubernetes's default
     * {@code nodeAffinityPolicy: Honor} does: an amd64 pod whose peers are one on an amd64 node in zone b and three on
     * an arm64 node in zone a gets its node in zone a, where it counts none.
     */
    @Test
    void aSpreadCountsOnlyPodsOnNodesThePodCouldRunOn() throws Exception {
        String node = "{\"metadata\": {\"name\": \"%s\", \"labels\": {\"topology.kubernetes.io/zone\": \"%s\", "
                + "\"kubernetes.io/arch\": \"%s\", \"karpenter.sh/nodepool\": \"general-purpose\"}}}";
        String pod = "{\"metadata\": {\"namespace\": \"default\", \"name\": \"%s\", \"labels\": {\"app\": \"web\"}}, "
                + "\"spec\": {\"nodeName\": \"%s\"}, \"status\": {\"phase\": \"Running\"}}";
        EksAutoModeNodes.Zones zones = EksAutoModeNodes.Zones.of(json("{\"items\": [" + String.join(", ",
                        pod.formatted("web-b", "n-b"), pod.formatted("web-arm-1", "n-a-arm"),
                        pod.formatted("web-arm-2", "n-a-arm"), pod.formatted("web-arm-3", "n-a-arm")) + "]}"),
                Map.of("n-a", json(node.formatted("n-a", "eu-a", "amd64")),
                        "n-a-arm", json(node.formatted("n-a-arm", "eu-a", "arm64")),
                        "n-b", json(node.formatted("n-b", "eu-b", "amd64"))));

        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(spreadingPod("web-2",
                        Map.of("kubernetes.io/arch", "amd64"), Map.of("app", "web"))), TYPES,
                Map.of("default", List.of("eu-a", "eu-b")), List.of(), null, Map.of(), zones);

        assertEquals(List.of("eu-a"), launches.stream().map(Launch::zone).toList());
    }

    /**
     * Spreading pods count on the type of the node their zone's group gets, as it grows: two 1000m pods in zone a need
     * a c7a.xlarge, so a pod kept to that type counts both there and goes to zone b, keeping the spread.
     */
    @Test
    void aGroupsPodsCountOnTheTypeThatHoldsTheGroup() throws Exception {
        List<PendingPod> pods = List.of(oneCpuSpreadingPod("web-1", Map.of()), oneCpuSpreadingPod("web-2", Map.of()),
                oneCpuSpreadingPod("web-3", Map.of()),
                oneCpuSpreadingPod("web-4", Map.of("node.kubernetes.io/instance-type", "c7a.xlarge")));

        List<Launch> launches = EksAutoModeNodes.plan(pools(), pods, TYPES, Map.of("default", List.of("eu-a", "eu-b")),
                List.of(), null, Map.of(), EksAutoModeNodes.Zones.none());

        assertEquals(Map.of("eu-a", List.of("web-1", "web-3"), "eu-b", List.of("web-2", "web-4")),
                launches.stream().collect(Collectors.toMap(Launch::zone,
                        launch -> launch.pods().stream().map(PendingPod::name).toList())));
    }

    private static PendingPod oneCpuSpreadingPod(String name, Map<String, String> nodeSelector) {
        PendingPod small = spreadingPod(name, nodeSelector, Map.of("app", "web"));
        return new PendingPod(small.namespace(), name, 1000, small.memoryBytes(), small.nodeSelector(),
                small.affinityTerms(), small.tolerations(), small.labels(), small.antiAffinity(), small.zoneSpread());
    }

    /** A pod its own spread's selector doesn't name doesn't count in a zone, as Kubernetes counts it: zone a has room. */
    @Test
    void aPodItsSpreadDoesntNameMayUseRoomInTheFullerZone() throws Exception {
        PoolNode inA = new PoolNode("i-a", pools().getFirst(), TYPES.get(2), "eu-a", 0, 0);

        EksAutoModeNodes.Room room = EksAutoModeNodes.withoutRoom(List.of(spreadingPod("api-1", Map.of(),
                Map.of("app", "api"))), List.of(inA), webPodInZoneA());

        assertEquals(Set.of("i-a"), room.counted());
    }

    /** Every zone spread constraint a pod lists is read, as the scheduler enforces every one. */
    @Test
    void everyZoneSpreadAPodListsIsRead() throws Exception {
        StringBuilder constraints = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            constraints.append(i == 0 ? "" : ", ").append("{\"maxSkew\": 1, \"topologyKey\": "
                    + "\"topology.kubernetes.io/zone\", \"labelSelector\": {\"matchLabels\": {\"n\": \"" + i + "\"}}}");
        }
        String pods = "{\"items\": [{\"metadata\": {\"namespace\": \"default\", \"name\": \"p\"}, \"spec\": "
                + "{\"containers\": [{\"resources\": {\"requests\": {\"cpu\": \"100m\"}}}], "
                + "\"topologySpreadConstraints\": [" + constraints + "]}, \"status\": {\"phase\": \"Pending\", "
                + "\"conditions\": [{\"type\": \"PodScheduled\", \"status\": \"False\", \"reason\": "
                + "\"Unschedulable\"}]}}]}";

        assertEquals(20, EksAutoModeNodes.unschedulablePods(json(pods)).getFirst().zoneSpread().size());
    }

    /** A pod labelled {@code app: web} in {@code default} that the spread of web pods over zones keeps to a skew of 1. */
    private static PendingPod spreadingPod(String name) {
        return spreadingPod(name, Map.of(), Map.of("app", "web"));
    }

    /** As above, with {@code nodeSelector} besides its pool's, and {@code labels} of its own. */
    private static PendingPod spreadingPod(String name, Map<String, String> nodeSelector, Map<String, String> labels) {
        Map<String, String> selector = new HashMap<>(nodeSelector);
        selector.put("karpenter.sh/nodepool", "general-purpose");
        return new PendingPod("default", name, 100, 64L << 20, selector, List.of(), List.of(), labels, List.of(),
                List.of(new EksAutoModeNodes.ZoneSpread(new EksAutoModeNodes.PodTerm(Map.of("app", "web"), List.of(),
                        Set.of("default")), 1)));
    }

    /**
     * A zone a pod's bound volume rules out isn't one of the zones its spread counts, as the scheduler counts only
     * zones the pod could run in: with a web pod in eu-a and its volume in eu-a, a second web pod may still go to
     * eu-a, which eu-b's empty count would refuse.
     */
    @Test
    void aZoneTheVolumeRulesOutIsNotCountedForTheSpread() throws Exception {
        PendingPod spreading = spreadingPod("web-2");
        PendingPod withVolume = new PendingPod(spreading.namespace(), spreading.name(), spreading.cpuMillis(),
                spreading.memoryBytes(), spreading.nodeSelector(), List.of(), List.of(), spreading.labels(), List.of(),
                spreading.zoneSpread(), List.of(List.of(List.of(new Requirement("topology.kubernetes.io/zone", "In",
                        List.of("eu-a"))))));

        assertTrue(webPodInZoneA().allows(withVolume, "eu-a", List.of("eu-a", "eu-b")));
        assertFalse(webPodInZoneA().allows(spreading, "eu-a", List.of("eu-a", "eu-b")));
    }

    /** Nodes in zones eu-a and eu-b, and one web pod, on the node in eu-a. */
    private static EksAutoModeNodes.Zones webPodInZoneA() throws Exception {
        String node = "{\"metadata\": {\"name\": \"%s\", \"labels\": {\"topology.kubernetes.io/zone\": \"%s\", "
                + "\"karpenter.sh/nodepool\": \"general-purpose\"}}}";
        return EksAutoModeNodes.Zones.of(json("{\"items\": [{\"metadata\": {\"namespace\": \"default\", \"name\": \"web-1\", "
                        + "\"labels\": {\"app\": \"web\"}}, \"spec\": {\"nodeName\": \"n-a\"}, \"status\": {\"phase\": \"Running\"}}]}"),
                Map.of("n-a", json(node.formatted("n-a", "eu-a")), "n-b", json(node.formatted("n-b", "eu-b"))));
    }

    /** A DaemonSet selecting on the region, which a joined node carries, counts on a new node in that region. */
    @Test
    void aDaemonSetSelectingTheRegionCountsOnANodeThere() throws Exception {
        String daemonSets = """
                {"items": [{"metadata": {"namespace": "kube-system", "name": "regional"}, "spec": {"template": {"spec": {
                  "nodeSelector": {"topology.kubernetes.io/region": "us-east-1"},
                  "containers": [{"resources": {"requests": {"cpu": "300m"}}}]}}}}]}""";
        List<PendingPod> daemons = EksAutoModeNodes.daemonPods(json(daemonSets));
        PendingPod big = pod("big", "1900m", "64Mi");

        assertEquals("c7a.xlarge", EksAutoModeNodes.plan(pools(), List.of(big), TYPES, Map.of(), daemons, "us-east-1")
                .getFirst().instanceType().instanceType);
        assertEquals("c7a.large", EksAutoModeNodes.plan(pools(), List.of(big), TYPES, Map.of(), daemons, "eu-west-1")
                .getFirst().instanceType().instanceType);
    }

    /**
     * A pending pod with a {@code matchFields} term is left out, whatever its other terms, as Karpenter refuses it
     * ("node selector term with matchFields is not supported"); a DaemonSet reads its terms as alternatives instead.
     */
    @Test
    void aPodWithAMatchFieldsTermIsLeftOutWhateverItsOtherTerms() throws Exception {
        String pods = """
                {"items": [{"metadata": {"namespace": "default", "name": "either"},
                  "spec": {"affinity": {"nodeAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [
                    {"matchFields": [{"key": "metadata.name", "operator": "In", "values": ["old-node"]}]},
                    {"matchExpressions": [{"key": "kubernetes.io/arch", "operator": "In", "values": ["arm64"]}]}]}}},
                           "containers": [{"resources": {"requests": {"cpu": "100m"}}}]},
                  "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                             "reason": "Unschedulable"}]}}]}""";

        assertEquals(List.of(), EksAutoModeNodes.unschedulablePods(json(pods)));
    }

    @Test
    void aSmallPodGetsTheSmallestTwoVcpuTypeOfTheGeneralPurposePool() throws Exception {
        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(pod("web", "100m", "64Mi")), TYPES, Map.of());

        assertEquals(1, launches.size());
        assertEquals("general-purpose", launches.getFirst().pool().name());
        // c7a.medium has 1 vCPU, t3 is not of category c, m or r, and m4 is of generation 4.
        assertEquals("c7a.large", launches.getFirst().instanceType().instanceType);
        Map<String, String> expected = Map.of("kubernetes.io/arch", "amd64", "kubernetes.io/os", "linux",
                "node.kubernetes.io/instance-type", "c7a.large", "karpenter.sh/capacity-type", "on-demand",
                "eks.amazonaws.com/instance-category", "c", "eks.amazonaws.com/instance-generation", "7",
                "eks.amazonaws.com/instance-family", "c7a", "eks.amazonaws.com/instance-size", "large",
                "karpenter.sh/nodepool", "general-purpose", "eks.amazonaws.com/compute-type", "auto");
        expected.forEach((key, value) -> assertEquals(value, launches.getFirst().labels().get(key), key));
        assertEquals("2", launches.getFirst().labels().get("eks.amazonaws.com/instance-cpu"));
        assertEquals("4096", launches.getFirst().labels().get("eks.amazonaws.com/instance-memory"));
    }

    @Test
    void podsOfOnePoolShareANodeSizedForAllOfThem() throws Exception {
        List<Launch> launches = EksAutoModeNodes.plan(pools(),
                List.of(pod("a", "1500m", "1Gi"), pod("b", "1", "1Gi")), TYPES, Map.of());

        assertEquals(1, launches.size());
        assertEquals("c7a.xlarge", launches.getFirst().instanceType().instanceType);
        assertEquals(2, launches.getFirst().pods().size());
    }

    @Test
    void podsThatDontFitOneNodeTogetherGetANodeForTheLargestNow() throws Exception {
        List<Launch> launches = EksAutoModeNodes.plan(pools(),
                List.of(pod("a", "3", "1Gi"), pod("b", "3", "1Gi")), TYPES, Map.of());

        assertEquals("c7a.xlarge", launches.getFirst().instanceType().instanceType);
    }

    @Test
    void onlyAPodToleratingTheSystemTaintGoesToTheSystemPoolAndItMayRunOnArm() throws Exception {
        PendingPod critical = new PendingPod("kube-system", "addon", 100, 64L << 20,
                Map.of("karpenter.sh/nodepool", "system", "kubernetes.io/arch", "arm64"), List.of(),
                List.of(new Toleration("CriticalAddonsOnly", "Exists", "", "")));
        PendingPod plain = new PendingPod("default", "plain", 100, 64L << 20,
                Map.of("karpenter.sh/nodepool", "system"), List.of(), List.of());

        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(critical, plain), TYPES, Map.of());

        assertEquals(1, launches.size());
        assertEquals("system", launches.getFirst().pool().name());
        assertEquals("c7g.large", launches.getFirst().instanceType().instanceType);
        assertEquals(List.of("addon"), launches.getFirst().pods().stream().map(PendingPod::name).toList());
    }

    @Test
    void aHeavierPoolIsTriedFirst() throws Exception {
        String weighted = POOLS.replace("{\"metadata\": {\"name\": \"system\"}, \"spec\": {",
                "{\"metadata\": {\"name\": \"system\"}, \"spec\": {\"weight\": 10, ");
        PendingPod tolerant = new PendingPod("default", "any", 100, 64L << 20, Map.of(), List.of(),
                List.of(new Toleration("", "Exists", "", "")));

        List<Launch> launches = EksAutoModeNodes.plan(EksAutoModeNodes.nodePools(json(weighted)),
                List.of(tolerant), TYPES, Map.of());

        assertEquals("system", launches.getFirst().pool().name());
    }

    @Test
    void aPodNoPoolCanTakeGetsNoNode() throws Exception {
        PendingPod huge = pod("huge", "64", "1Gi");
        PendingPod gpu = new PendingPod("default", "gpu", 100, 0, Map.of("eks.amazonaws.com/instance-gpu-count", "1"),
                List.of(), List.of());

        assertEquals(List.of(), EksAutoModeNodes.plan(pools(), List.of(huge, gpu), TYPES, Map.of()));
    }

    /** As Karpenter counts its nodes: a pod a pool's node has room for gets no other node. */
    @Test
    void aPodANodeOfItsPoolHasRoomForGetsNoOther() throws Exception {
        NodePool general = pools().getFirst();
        CatalogInstanceType large = TYPES.get(2);
        PendingPod small = pod("small", "500m", "512Mi");
        PendingPod big = pod("big", "1500m", "512Mi");

        // 1 vCPU of 2 in use: room for the small pod, not for the big one.
        EksAutoModeNodes.Room room = EksAutoModeNodes.withoutRoom(List.of(small, big),
                List.of(new EksAutoModeNodes.PoolNode("i-1", general, large, null, 1000, 1L << 30)));
        // A system pool node doesn't take pods that don't tolerate its taint, however much room it has.
        EksAutoModeNodes.Room untolerated = EksAutoModeNodes.withoutRoom(List.of(small),
                List.of(new EksAutoModeNodes.PoolNode("i-2", pools().get(1), TYPES.get(3), null, 0, 0)));

        assertEquals(List.of(big), room.left());
        // The node the small pod counts on isn't empty, whatever runs on it.
        assertEquals(Set.of("i-1"), room.counted());
        assertEquals(List.of(small), untolerated.left());
        assertEquals(Set.of(), untolerated.counted());
    }

    /** A cordoned node, or one with a taint of its own the pod doesn't tolerate, has no room for it. */
    @Test
    void aCordonedOrForeignTaintedNodeHasNoRoom() throws Exception {
        NodePool general = pools().getFirst();
        PendingPod small = pod("small", "100m", "64Mi");

        List<PendingPod> cordoned = EksAutoModeNodes.withoutRoom(List.of(small), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000, 1L << 40, 110, false,
                        List.of()))).left();
        List<PendingPod> tainted = EksAutoModeNodes.withoutRoom(List.of(small), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000, 1L << 40, 110, true,
                        List.of(new EksAutoModeNodes.Taint("maintenance", "", "NoSchedule"))))).left();
        List<PendingPod> preferOnly = EksAutoModeNodes.withoutRoom(List.of(small), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000, 1L << 40, 110, true,
                        List.of(new EksAutoModeNodes.Taint("busy", "", "PreferNoSchedule"))))).left();

        assertEquals(List.of(small), cordoned);
        assertEquals(List.of(small), tainted);
        assertEquals(List.of(), preferOnly);
    }

    /** A node whose pod slots are all taken has no room, however much CPU and memory it has left. */
    @Test
    void aNodeWithNoPodSlotLeftHasNoRoom() throws Exception {
        NodePool general = pools().getFirst();
        PendingPod first = pod("first", "100m", "64Mi");
        PendingPod second = pod("second", "100m", "64Mi");

        List<PendingPod> full = EksAutoModeNodes.withoutRoom(List.of(first), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000, 1L << 40, 0, true,
                        List.of()))).left();
        List<PendingPod> oneSlot = EksAutoModeNodes.withoutRoom(List.of(first, second), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000, 1L << 40, 1, true,
                        List.of()))).left();

        assertEquals(List.of(first), full);
        assertEquals(List.of(second), oneSlot);
    }

    /**
     * A replica whose required anti-affinity on {@code kubernetes.io/hostname} keeps it off its siblings' nodes has
     * no room on the node of one, whether that one runs there or was counted on it in the same pass; either pod's
     * anti-affinity counts. A term on another topology key isn't modelled, and one for another namespace doesn't
     * match.
     */
    @Test
    void requiredPodAntiAffinityOnTheHostnameKeepsReplicasOnNodesOfTheirOwn() throws Exception {
        NodePool general = pools().getFirst();
        String pods = """
                {"items": [
                  {"metadata": {"namespace": "shop", "name": "web-1", "labels": {"app": "web"}},
                   "spec": {"nodeName": "n1", "affinity": {"podAntiAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": [
                     {"labelSelector": {"matchLabels": {"app": "web"}}, "topologyKey": "kubernetes.io/hostname"}]}}},
                   "status": {"phase": "Running"}},
                  {"metadata": {"namespace": "shop", "name": "web-2", "labels": {"app": "web"}},
                   "spec": {"affinity": {"podAntiAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": [
                     {"labelSelector": {"matchExpressions": [{"key": "app", "operator": "In", "values": ["web"]}]},
                      "topologyKey": "kubernetes.io/hostname"}]}}},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}},
                  {"metadata": {"namespace": "shop", "name": "zonal", "labels": {"app": "zonal"}},
                   "spec": {"affinity": {"podAntiAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": [
                     {"labelSelector": {"matchLabels": {"app": "other"}}, "topologyKey": "topology.kubernetes.io/zone"}]}}},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}},
                  {"metadata": {"namespace": "elsewhere", "name": "free", "labels": {"app": "api"}},
                   "spec": {"affinity": {"podAntiAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": [
                     {"labelSelector": {"matchLabels": {"app": "web"}}, "topologyKey": "kubernetes.io/hostname"}]}}},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}}
                ]}""";
        JsonNode list = json(pods);
        Map<String, PendingPod> pending = new LinkedHashMap<>();
        EksAutoModeNodes.unschedulablePods(list).forEach(p -> pending.put(p.name(), p));
        EksAutoModeNodes.PoolNode withWeb1 = new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000,
                1L << 40, 110, true, List.of(), EksAutoModeNodes.boundPodsByNode(list).get("n1"));
        EksAutoModeNodes.PoolNode empty = new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 64_000,
                1L << 40, 110, true, List.of());

        // web-2 can't join web-1, by its own anti-affinity; zonal's term isn't on the hostname, and web-1's doesn't
        // match it; free is in another namespace than web-1's term reads, and its own term reads its namespace, which
        // has no web pod.
        assertEquals(List.of(pending.get("web-2")), EksAutoModeNodes.withoutRoom(List.copyOf(pending.values()),
                List.of(withWeb1)).left());
        // Two replicas counted on one empty node in the same pass: the second has no room there.
        PendingPod web3 = new PendingPod("shop", "web-3", 100, 64L << 20, Map.of(), List.of(), List.of(),
                Map.of("app", "web"), pending.get("web-2").antiAffinity());
        // A pod with no anti-affinity of its own is still kept off the node of one whose anti-affinity matches it.
        PendingPod plain = new PendingPod("shop", "plain", 100, 64L << 20, Map.of(), List.of(), List.of(),
                Map.of("app", "web"), List.of());
        assertEquals(List.of(plain), EksAutoModeNodes.withoutRoom(List.of(plain), List.of(withWeb1)).left());
        assertEquals(List.of(web3), EksAutoModeNodes.withoutRoom(List.of(pending.get("web-2"), web3), List.of(empty)).left());
    }

    /** A joined node's room is what it offers, its allocatable CPU and memory less its pods', not its type's size. */
    @Test
    void aNodeHasOnlyTheRoomItOffers() throws Exception {
        NodePool general = pools().getFirst();
        PendingPod pod = pod("web", "500m", "64Mi");

        List<PendingPod> tooLittleCpu = EksAutoModeNodes.withoutRoom(List.of(pod), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 400, 1L << 30, 110, true,
                        List.of()))).left();
        List<PendingPod> tooLittleMemory = EksAutoModeNodes.withoutRoom(List.of(pod), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 1000, 32L << 20, 110, true,
                        List.of()))).left();
        List<PendingPod> enough = EksAutoModeNodes.withoutRoom(List.of(pod), List.of(
                new EksAutoModeNodes.PoolNode("i-3", general, TYPES.get(2), null, 500, 64L << 20, 110, true,
                        List.of()))).left();

        assertEquals(List.of(pod), tooLittleCpu);
        assertEquals(List.of(pod), tooLittleMemory);
        assertEquals(List.of(), enough);
    }

    @Test
    void theRequestsOfThePodsBoundToEachNodeAreSummedThoseThatFinishedLeftOut() throws Exception {
        String pods = """
                {"items": [
                  {"spec": {"nodeName": "n1", "containers": [{"resources": {"requests": {"cpu": "200m", "memory": "64Mi"}}}]},
                   "status": {"phase": "Running"}},
                  {"spec": {"nodeName": "n1", "containers": [{"resources": {"requests": {"cpu": "300m"}}}]},
                   "status": {"phase": "Pending"}},
                  {"spec": {"nodeName": "n1", "containers": [{"resources": {"requests": {"cpu": "1"}}}]},
                   "status": {"phase": "Succeeded"}},
                  {"spec": {"containers": [{"resources": {"requests": {"cpu": "1"}}}]}, "status": {"phase": "Pending"}}
                ]}""";

        Map<String, long[]> byNode = EksAutoModeNodes.requestsByNode(json(pods));

        assertEquals(List.of("n1"), List.copyOf(byNode.keySet()));
        assertEquals(500, byNode.get("n1")[0]);
        assertEquals(64L << 20, byNode.get("n1")[1]);
        assertEquals(2, byNode.get("n1")[2]);
    }

    /** A pod constrained to a zone gets a node in it, and the node carries the zone's label. */
    @Test
    void aPodAskingForAZoneGetsANodeThere() throws Exception {
        PendingPod zonal = new PendingPod("default", "zonal", 100, 64L << 20,
                Map.of("karpenter.sh/nodepool", "general-purpose", "topology.kubernetes.io/zone", "us-east-1b"),
                List.of(), List.of());

        List<Launch> launches = EksAutoModeNodes.plan(pools(), List.of(zonal), TYPES,
                Map.of("default", List.of("us-east-1a", "us-east-1b")));
        // Another NodeClass's zone is no use to this pool, whose NodeClass has a subnet in us-east-1a only.
        List<Launch> none = EksAutoModeNodes.plan(pools(), List.of(zonal), TYPES,
                Map.of("default", List.of("us-east-1a"), "other", List.of("us-east-1b")));

        assertEquals("us-east-1b", launches.getFirst().zone());
        assertEquals("us-east-1b", launches.getFirst().labels().get("topology.kubernetes.io/zone"));
        assertEquals(List.of(), none);
    }

    /** A pool requirement on an attribute Floci doesn't model is left out rather than blocking the pool. */
    @Test
    void aRequirementOnAnUnmodelledInstanceAttributeDoesntBlockThePool() throws Exception {
        String strict = POOLS.replace(
                "{\"key\": \"kubernetes.io/os\", \"operator\": \"In\", \"values\": [\"linux\"]}",
                "{\"key\": \"kubernetes.io/os\", \"operator\": \"In\", \"values\": [\"linux\"]},"
                        + "{\"key\": \"eks.amazonaws.com/instance-cpu-manufacturer\", \"operator\": \"In\", \"values\": [\"amd\"]}");

        List<Launch> launches = EksAutoModeNodes.plan(EksAutoModeNodes.nodePools(json(strict)),
                List.of(pod("web", "100m", "64Mi")), TYPES, Map.of());

        assertEquals("c7a.large", launches.getFirst().instanceType().instanceType);
    }

    /** Percentages round up, as AWS removed the only node of a pool budgeted at 10%; the least budget wins. */
    @ParameterizedTest
    @CsvSource({"'10%',1,1", "'10%',10,1", "'10%',11,2", "'0',5,0", "'20%;1',10,1", "'',3,1", "'x',3,0"})
    void disruptionBudgets(String budgets, int nodes, int disruptable) {
        NodePool pool = new NodePool("p", "default", List.of(), List.of(), Map.of(), 0, Duration.ofSeconds(30),
                budgets.isEmpty() ? List.of() : List.of(budgets.split(";")));

        assertEquals(disruptable, pool.disruptable(nodes));
    }

    /** A pool's limits: cpu, memory and nodes; one it doesn't name is unlimited. */
    @Test
    void aPoolsLimitsAreRead() throws Exception {
        String pools = """
                {"items": [{"metadata": {"name": "limited"}, "spec": {"limits": {"cpu": "4", "memory": "16Gi"},
                  "template": {"spec": {}}}},
                 {"metadata": {"name": "free"}, "spec": {"template": {"spec": {}}}}]}""";

        List<NodePool> read = EksAutoModeNodes.nodePools(json(pools));

        assertEquals(new EksAutoModeNodes.Capacity(4000, 16L << 30, Long.MAX_VALUE), read.getFirst().limits());
        assertEquals(EksAutoModeNodes.Capacity.UNLIMITED, read.get(1).limits());
        // Suffixed quantities, as the NodePool schema keeps them: 1k nodes, 1M cores, 1Ti.
        assertEquals(new EksAutoModeNodes.Capacity(1_000_000_000L, 1L << 40, 1000), EksAutoModeNodes.limits(json(
                "{\"cpu\": \"1M\", \"memory\": \"1Ti\", \"nodes\": \"1k\"}")));
        assertEquals(new EksAutoModeNodes.Capacity(Long.MAX_VALUE, Long.MAX_VALUE, 3), EksAutoModeNodes.limits(json(
                "{\"nodes\": 3}")));
    }

    /**
     * No pool gets a node that would take its nodes past its limits, as AWS stopped at two 2-vCPU nodes for a pool
     * limited to 4 vCPUs; a smaller type that stays within is chosen, and a pod a pool can't take any more goes to
     * the next pool that can.
     */
    @Test
    void aPoolsLimitsStopItsLaunchesAndAPodGoesToTheNextPool() throws Exception {
        NodePool limited = new NodePool("limited", "default", List.of(), List.of(), Map.of(), 10, null, List.of(),
                new EksAutoModeNodes.Capacity(4000, Long.MAX_VALUE, Long.MAX_VALUE));
        NodePool fallback = new NodePool("fallback", "default", List.of(), List.of(), Map.of(), 0, null, List.of());
        PendingPod web = new PendingPod("default", "web", 900, 64L << 20, Map.of(), List.of(), List.of());
        PendingPod big = new PendingPod("default", "big", 2500, 64L << 20, Map.of(), List.of(), List.of());

        // Half used: a 2-vCPU node fits the limit, a 4-vCPU one doesn't, so a 2500m pod goes to the other pool.
        Map<String, EksAutoModeNodes.Capacity> half = Map.of("limited",
                new EksAutoModeNodes.Capacity(2000, 4096L << 20, 1));
        assertEquals("limited", EksAutoModeNodes.plan(List.of(limited), List.of(web), TYPES, Map.of(), List.of(),
                null, half).getFirst().pool().name());
        assertEquals("fallback", EksAutoModeNodes.plan(List.of(limited, fallback), List.of(big), TYPES, Map.of(),
                List.of(), null, half).getFirst().pool().name());
        // At the limit: nothing more from that pool.
        Map<String, EksAutoModeNodes.Capacity> full = Map.of("limited",
                new EksAutoModeNodes.Capacity(4000, 8192L << 20, 2));
        assertEquals(List.of(), EksAutoModeNodes.plan(List.of(limited), List.of(web), TYPES, Map.of(), List.of(),
                null, full));
        assertEquals("fallback", EksAutoModeNodes.plan(List.of(limited, fallback), List.of(web), TYPES, Map.of(),
                List.of(), null, full).getFirst().pool().name());
    }

    @Test
    void consolidateAfterAndBudgetsAreReadFromThePoolScheduledAndOtherReasonsBudgetsLeftOut() throws Exception {
        String pools = """
                {"items": [{"metadata": {"name": "batch"}, "spec": {
                  "disruption": {"consolidateAfter": "1m30s",
                                 "budgets": [{"nodes": "50%"}, {"nodes": "0", "schedule": "@daily", "duration": "1h"},
                                             {"nodes": "0", "reasons": ["Underutilized"]},
                                             {"nodes": "2", "reasons": ["Drifted", "Empty"]}]},
                  "template": {"spec": {}}}},
                 {"metadata": {"name": "pinned"}, "spec": {"disruption": {"consolidateAfter": "Never"},
                  "template": {"spec": {}}}}]}""";

        List<NodePool> read = EksAutoModeNodes.nodePools(json(pools));

        assertEquals(Duration.ofSeconds(90), read.getFirst().consolidateAfter());
        // A budget for other reasons than emptiness doesn't hold empty nodes back.
        assertEquals(List.of("50%", "2"), read.getFirst().budgets());
        assertNull(read.get(1).consolidateAfter());
    }

    /**
     * A pool without a consolidationPolicy consolidates underutilized nodes, as Karpenter's default
     * WhenEmptyOrUnderutilized does; WhenEmpty only empty ones. Underutilized nodes have the budgets that cover them.
     */
    @Test
    void theConsolidationPolicyAndTheUnderutilizedBudgetsAreRead() throws Exception {
        String pools = """
                {"items": [{"metadata": {"name": "general-purpose"}, "spec": {
                  "disruption": {"budgets": [{"nodes": "0", "reasons": ["Underutilized"]}, {"nodes": "100%"},
                                             {"nodes": "1", "reasons": ["Empty"]}]},
                  "template": {"spec": {}}}},
                 {"metadata": {"name": "batch"}, "spec": {"disruption": {"consolidationPolicy": "WhenEmpty"},
                  "template": {"spec": {}}}}]}""";

        List<NodePool> read = EksAutoModeNodes.nodePools(json(pools));

        assertTrue(read.getFirst().consolidatesUnderutilized());
        assertEquals(List.of("100%", "1"), read.getFirst().budgets());
        assertEquals(List.of("0", "100%"), read.getFirst().underutilizedBudgets());
        assertEquals(0, read.getFirst().disruptableUnderutilized(2));
        assertEquals(1, read.getFirst().disruptable(2));
        assertFalse(read.get(1).consolidatesUnderutilized());
    }

    /**
     * A node's workload pods, DaemonSet and finished pods left out, and whether one keeps it: annotated
     * karpenter.sh/do-not-disrupt, or pinned to named nodes. A disruption budget that allows no disruption covers
     * the pods of its namespace its selector matches.
     */
    @Test
    void aNodesWorkloadPodsWhatKeepsItAndTheBudgetsThatAllowNoDisruptionAreRead() throws Exception {
        String pods = """
                {"items": [
                  {"metadata": {"name": "web-1", "namespace": "default", "labels": {"app": "web"}},
                   "spec": {"nodeName": "node-a",
                            "containers": [{"resources": {"requests": {"cpu": "800m", "memory": "64Mi"}}}]},
                   "status": {"phase": "Running"}},
                  {"metadata": {"name": "agent", "namespace": "kube-system",
                                "ownerReferences": [{"kind": "DaemonSet"}]},
                   "spec": {"nodeName": "node-a"}, "status": {"phase": "Running"}},
                  {"metadata": {"name": "job", "namespace": "default"}, "spec": {"nodeName": "node-a"},
                   "status": {"phase": "Succeeded"}},
                  {"metadata": {"name": "web-2", "namespace": "default",
                                "annotations": {"karpenter.sh/do-not-disrupt": "true"}},
                   "spec": {"nodeName": "node-b"}, "status": {"phase": "Running"}},
                  {"metadata": {"name": "pinned", "namespace": "default"},
                   "spec": {"nodeName": "node-c", "affinity": {"nodeAffinity": {
                     "requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [
                       {"matchFields": [{"key": "metadata.name", "operator": "In", "values": ["node-c"]}]}]}}}},
                   "status": {"phase": "Running"}}]}""";

        Map<String, EksAutoModeNodes.NodeWorkload> byNode = EksAutoModeNodes.workloadPods(json(pods));

        assertEquals(Set.of("node-a", "node-b", "node-c"), byNode.keySet());
        assertEquals(List.of("web-1"), byNode.get("node-a").pods().stream().map(PendingPod::name).toList());
        assertEquals(800, byNode.get("node-a").pods().getFirst().cpuMillis());
        assertFalse(byNode.get("node-a").kept());
        assertTrue(byNode.get("node-b").kept());
        assertTrue(byNode.get("node-c").kept());

        List<EksAutoModeNodes.PodTerm> blocking = EksAutoModeNodes.blockingDisruptionBudgets(json("""
                {"items": [
                  {"metadata": {"name": "web", "namespace": "default"},
                   "spec": {"selector": {"matchLabels": {"app": "web"}}}, "status": {"disruptionsAllowed": 0}},
                  {"metadata": {"name": "free", "namespace": "default"},
                   "spec": {"selector": {}}, "status": {"disruptionsAllowed": 1}},
                  {"metadata": {"name": "all", "namespace": "batch"},
                   "spec": {"selector": {}}, "status": {"disruptionsAllowed": 0}}]}"""));
        assertEquals(2, blocking.size());
        assertTrue(blocking.getFirst().matches("default", Map.of("app", "web")));
        assertFalse(blocking.getFirst().matches("default", Map.of("app", "api")));
        assertFalse(blocking.getFirst().matches("batch", Map.of("app", "web")));
        assertTrue(blocking.get(1).matches("batch", Map.of()));
    }

    /** A pool being deleted, held by its claims, launches nothing more and its nodes go, as Karpenter treats it. */
    @Test
    void aPoolBeingDeletedIsLeftOut() throws Exception {
        String pools = """
                {"items": [{"metadata": {"name": "leaving", "deletionTimestamp": "2026-11-26T00:00:00Z"},
                  "spec": {"template": {"spec": {}}}},
                 {"metadata": {"name": "staying"}, "spec": {"template": {"spec": {}}}}]}""";

        assertEquals(List.of("staying"), EksAutoModeNodes.nodePools(json(pools)).stream().map(NodePool::name).toList());
    }

    /** DaemonSet pods and static pods' mirrors don't keep a node busy; finished pods don't either. */
    @Test
    void onlyAWorkloadKeepsANodeBusy() throws Exception {
        String pods = """
                {"items": [
                  {"metadata": {"ownerReferences": [{"kind": "ReplicaSet"}]}, "spec": {"nodeName": "busy"},
                   "status": {"phase": "Running"}},
                  {"metadata": {"ownerReferences": [{"kind": "DaemonSet"}]}, "spec": {"nodeName": "daemons"},
                   "status": {"phase": "Running"}},
                  {"metadata": {"ownerReferences": [{"kind": "Node"}]}, "spec": {"nodeName": "daemons"},
                   "status": {"phase": "Running"}},
                  {"metadata": {}, "spec": {"nodeName": "finished"}, "status": {"phase": "Succeeded"}}
                ]}""";

        assertEquals(Set.of("busy"), EksAutoModeNodes.nodesWithWorkloads(json(pods)));
    }

    @Test
    void requiredNodeAffinityTermsAreAlternatives() {
        PendingPod pod = new PendingPod("default", "p", 0, 0, Map.of(), List.of(
                List.of(new Requirement("kubernetes.io/arch", "In", List.of("arm64"))),
                List.of(new Requirement("eks.amazonaws.com/instance-cpu", "Gt", List.of("3")),
                        new Requirement("eks.amazonaws.com/instance-family", "NotIn", List.of("m7a")))), List.of());

        assertTrue(pod.fits(Map.of("kubernetes.io/arch", "arm64"), List.of()));
        assertTrue(pod.fits(Map.of("kubernetes.io/arch", "amd64", "eks.amazonaws.com/instance-cpu", "4",
                "eks.amazonaws.com/instance-family", "c7a"), List.of()));
        assertFalse(pod.fits(Map.of("kubernetes.io/arch", "amd64", "eks.amazonaws.com/instance-cpu", "2"), List.of()));
    }

    @ParameterizedTest
    @CsvSource({"In,a,true", "In,c,false", "NotIn,c,true", "NotIn,a,false", "Exists,a,true", "DoesNotExist,a,false",
            "Gt,5,true", "Gt,1,false", "Lt,1,true"})
    void requirementOperatorsMatchAsKubernetesDoes(String operator, String value, boolean matches) {
        List<String> values = switch (operator) {
            case "Gt", "Lt" -> List.of("2");
            case "Exists", "DoesNotExist" -> List.of();
            default -> List.of("a", "b");
        };

        assertEquals(matches, new Requirement("k", operator, values).matches(Map.of("k", value)));
    }

    @ParameterizedTest
    @CsvSource({"100m,100", "1,1000", "0.5,500", "2500m,2500", "2e3,2000000", "0.1m,1", "1k,1000000",
            "1M,1000000000", "500000u,500", ",0", "x,0"})
    void cpuQuantities(String quantity, long millis) {
        assertEquals(millis, EksAutoModeNodes.cpuMillis(quantity == null ? "" : quantity));
    }

    @ParameterizedTest
    @CsvSource({"64Mi,67108864", "1Gi,1073741824", "1.5Gi,1610612736", "1G,1000000000", "1e9,1000000000",
            "128974848,128974848", "500M,500000000", "1Pi,1125899906842624", "1500m,2", "1k,1000", "1T,1000000000000",
            "100E,9223372036854775807", ",0"})
    void memoryQuantities(String quantity, long bytes) {
        assertEquals(bytes, EksAutoModeNodes.bytes(quantity == null ? "" : quantity));
    }

    /** The largest init container counts when it asks for more than the containers together, and overhead adds. */
    @Test
    void initContainersAndOverheadCountAsTheSchedulerCountsThem() throws Exception {
        String pods = """
                {"items": [{"metadata": {"namespace": "default", "name": "p"},
                  "spec": {"containers": [{"resources": {"requests": {"cpu": "100m", "memory": "64Mi"}}},
                                          {"resources": {"requests": {"cpu": "100m", "memory": "64Mi"}}}],
                           "initContainers": [{"resources": {"requests": {"cpu": "1", "memory": "32Mi"}}}],
                           "overhead": {"cpu": "50m", "memory": "16Mi"}},
                  "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                             "reason": "Unschedulable"}]}}]}""";

        PendingPod pod = EksAutoModeNodes.unschedulablePods(json(pods)).getFirst();

        assertEquals(1050, pod.cpuMillis());
        assertEquals(144L << 20, pod.memoryBytes());
    }

    /**
     * A sidecar, an init container with {@code restartPolicy: Always}, keeps running: its requests add to the app's,
     * and to those of each init container after it, as the scheduler counts them.
     */
    @Test
    void sidecarsAddToTheContainersAndToTheInitContainersAfterThem() throws Exception {
        String pods = """
                {"items": [{"metadata": {"namespace": "default", "name": "p"},
                  "spec": {"containers": [{"resources": {"requests": {"cpu": "1500m", "memory": "64Mi"}}}],
                           "initContainers": [
                             {"restartPolicy": "Always", "resources": {"requests": {"cpu": "1", "memory": "32Mi"}}},
                             {"resources": {"requests": {"cpu": "100m", "memory": "512Mi"}}}]},
                  "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                             "reason": "Unschedulable"}]}}]}""";

        PendingPod pod = EksAutoModeNodes.unschedulablePods(json(pods)).getFirst();

        // CPU: the app and the sidecar, 1500m + 1. Memory: the second init container beside the sidecar, 512Mi + 32Mi.
        assertEquals(2500, pod.cpuMillis());
        assertEquals(544L << 20, pod.memoryBytes());
    }

    /**
     * Only pods the scheduler marked unschedulable and a new node could take: not a DaemonSet's, not one pinned to
     * a named node, not one whose only affinity term is empty, which matches no node.
     */
    @Test
    void onlyPendingPodsTheSchedulerMarkedUnschedulableAreRead() throws Exception {
        String pods = """
                {"items": [
                  {"metadata": {"namespace": "default", "name": "waiting"},
                   "spec": {"nodeSelector": {"karpenter.sh/nodepool": "general-purpose"},
                            "containers": [{"resources": {"requests": {"cpu": "250m", "memory": "128Mi"}}},
                                           {"resources": {"requests": {"cpu": "250m"}}}],
                            "tolerations": [{"key": "CriticalAddonsOnly", "operator": "Exists"}]},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}},
                  {"metadata": {"namespace": "default", "name": "pulling"}, "spec": {"nodeName": "n1"},
                   "status": {"phase": "Pending"}},
                  {"metadata": {"namespace": "default", "name": "fresh"}, "spec": {},
                   "status": {"phase": "Pending"}},
                  {"metadata": {"namespace": "default", "name": "running"}, "spec": {"nodeName": "n1"},
                   "status": {"phase": "Running"}},
                  {"metadata": {"namespace": "kube-system", "name": "agent",
                                "ownerReferences": [{"kind": "DaemonSet", "name": "agent"}]}, "spec": {},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}},
                  {"metadata": {"namespace": "default", "name": "pinned"}, "spec": {"affinity": {"nodeAffinity": {
                     "requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [{"matchFields": [
                       {"key": "metadata.name", "operator": "In", "values": ["n1"]}]}]}}}},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}},
                  {"metadata": {"namespace": "default", "name": "nowhere"}, "spec": {"affinity": {"nodeAffinity": {
                     "requiredDuringSchedulingIgnoredDuringExecution": {"nodeSelectorTerms": [{}]}}}},
                   "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                              "reason": "Unschedulable"}]}}
                ]}""";

        List<PendingPod> pending = EksAutoModeNodes.unschedulablePods(json(pods));

        assertEquals(1, pending.size());
        assertEquals("waiting", pending.getFirst().name());
        assertEquals(500, pending.getFirst().cpuMillis());
        assertEquals(128L << 20, pending.getFirst().memoryBytes());
        assertEquals(Map.of("karpenter.sh/nodepool", "general-purpose"), pending.getFirst().nodeSelector());
        assertEquals(List.of(new Toleration("CriticalAddonsOnly", "Exists", "", "")), pending.getFirst().tolerations());
    }

    private static List<NodePool> pools() throws Exception {
        return EksAutoModeNodes.nodePools(json(POOLS));
    }

    private static PendingPod pod(String name, String cpu, String memory) {
        return new PendingPod("default", name, EksAutoModeNodes.cpuMillis(cpu), EksAutoModeNodes.bytes(memory),
                Map.of("karpenter.sh/nodepool", "general-purpose"), List.of(), List.of());
    }

    private static CatalogInstanceType type(String name, int vcpu, int memoryMib, String architecture) {
        CatalogInstanceType type = new CatalogInstanceType();
        type.instanceType = name;
        type.vcpu = vcpu;
        type.memoryMib = memoryMib;
        type.supportedArchitectures = List.of(architecture);
        return type;
    }

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }
}
