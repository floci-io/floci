package io.floci.aws.services.eks;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What EKS Auto Mode decides for a node, without Kubernetes or EC2: the labels a node of an instance type carries,
 * whether a pool's requirements and a pod's constraints allow it, and which pool and instance type a set of
 * unschedulable pods gets. The reconciler reads the objects with {@code kubectl} and launches what this picks.
 */
final class EksAutoModeNodes {

    static final String NODEPOOL_LABEL = "karpenter.sh/nodepool";
    static final String COMPUTE_TYPE_LABEL = "eks.amazonaws.com/compute-type"; // partition-literal: a label
    static final String LABEL_PREFIX = "eks.amazonaws.com/instance-"; // partition-literal: a label prefix
    /** The smallest instance Floci picks, as AWS picked a 2-vCPU instance for a pod of 100m CPU (measured). */
    static final int MIN_VCPUS = 2;
    /** The pods a node takes when it doesn't say: the kubelet's default, which Floci's own Ready node advertises. */
    static final int MAX_PODS = 110;
    /** The topology key of the pod anti-affinity a node's own pods decide. */
    static final String HOSTNAME_LABEL = "kubernetes.io/hostname";
    /** The annotation a pod keeps its node from voluntary disruption by, consolidation included. */
    static final String DO_NOT_DISRUPT = "karpenter.sh/do-not-disrupt";
    /** The region label a joined node carries, which DaemonSets may select on. */
    static final String REGION_LABEL = "topology.kubernetes.io/region";
    /** Instance family names: category letters, generation digits, then attribute letters, as in {@code c7gd}. */
    private static final Pattern FAMILY = Pattern.compile("^([a-z]+)(\\d+)([a-z-]*)$");
    private static final Pattern QUANTITY = Pattern.compile("^([0-9]*\\.?[0-9]+(?:[eE][+-]?[0-9]+)?)([a-zA-Z]*)$");
    static final String ZONE_LABEL = "topology.kubernetes.io/zone";
    /** The labels Floci gives its nodes: a pool requirement on any other label is left out. */
    /**
     * The taints a node carries while it starts, which Kubernetes or the cloud provider take off once it is ready:
     * Karpenter counts a starting node's room without them, so a pod waits for it rather than get another. Floci
     * leaves them out within the registration wait of the node's launch only, so a node that stays unhealthy after
     * it has no room.
     */
    static final Set<String> STARTUP_TAINTS = Set.of("node.kubernetes.io/not-ready", "node.kubernetes.io/unreachable",
            "node.cloudprovider.kubernetes.io/uninitialized", "karpenter.sh/unregistered");
    private static final Set<String> MODELLED_LABELS = Set.of("kubernetes.io/arch", "kubernetes.io/os",
            "node.kubernetes.io/instance-type", "karpenter.sh/capacity-type", NODEPOOL_LABEL, COMPUTE_TYPE_LABEL,
            ZONE_LABEL, LABEL_PREFIX + "category", LABEL_PREFIX + "generation", LABEL_PREFIX + "family",
            LABEL_PREFIX + "size", LABEL_PREFIX + "cpu", LABEL_PREFIX + "memory");

    /**
     * The zone keys of a volume's node affinity that Floci reads as {@link #ZONE_LABEL}, as Karpenter normalizes the
     * EBS CSI driver's zone key: Auto Mode's driver's and the self-managed driver's, whose zone a node carries as its
     * zone label too.
     */
    private static final Set<String> VOLUME_ZONE_KEYS = Set.of(
            "topology.ebs.csi.eks.amazonaws.com/zone", // partition-literal: a Kubernetes label key, not a host
            "topology.ebs.csi.aws.com/zone");

    private EksAutoModeNodes() {
    }

    /**
     * The cluster's claims and the required node affinity of the volumes bound to them, from {@code kubectl get pvc
     * -A -o json} and {@code kubectl get pv -o json}: what a pending pod's claims ask of a node, as Karpenter reads a
     * bound volume's topology so a node it launches is one the volume can be attached to.
     */
    static final class ClaimedVolumes {

        /** No claim known: a pod's claims ask nothing of its node. */
        static final ClaimedVolumes NONE = new ClaimedVolumes(Map.of(), Map.of());

        /** By claim ({@code <namespace>/<name>}): the volume bound to it. */
        private final Map<String, String> volumeByClaim;
        /**
         * By volume with a required node affinity: its terms a new node could meet, its zone keys read as
         * {@link #ZONE_LABEL}; none when every term names nodes ({@code matchFields}) or is empty.
         */
        private final Map<String, List<List<Requirement>>> termsByVolume;

        private ClaimedVolumes(Map<String, String> volumeByClaim, Map<String, List<List<Requirement>>> termsByVolume) {
            this.volumeByClaim = volumeByClaim;
            this.termsByVolume = termsByVolume;
        }

        static ClaimedVolumes of(JsonNode claims, JsonNode volumes) {
            Map<String, String> volumeByClaim = new HashMap<>();
            for (JsonNode claim : claims.path("items")) {
                String volume = JsonNodes.asText(claim.path("spec").path("volumeName"), "");
                if (!volume.isEmpty()) {
                    volumeByClaim.put(JsonNodes.asText(claim.path("metadata").path("namespace")) + "/"
                            + JsonNodes.asText(claim.path("metadata").path("name")), volume);
                }
            }
            Map<String, List<List<Requirement>>> termsByVolume = new HashMap<>();
            for (JsonNode volume : volumes.path("items")) {
                JsonNode termList = volume.path("spec").path("nodeAffinity").path("required").path("nodeSelectorTerms");
                if (termList.isEmpty()) {
                    continue;
                }
                List<List<Requirement>> terms = new ArrayList<>();
                for (JsonNode term : termList) {
                    if (term.path("matchFields").isEmpty() && !term.path("matchExpressions").isEmpty()) {
                        terms.add(requirements(term.path("matchExpressions")).stream()
                                .map(r -> VOLUME_ZONE_KEYS.contains(r.key())
                                        ? new Requirement(ZONE_LABEL, r.operator(), r.values()) : r)
                                .toList());
                    }
                }
                termsByVolume.put(JsonNodes.asText(volume.path("metadata").path("name")), List.copyOf(terms));
            }
            return new ClaimedVolumes(volumeByClaim, termsByVolume);
        }

        /**
         * The node affinity terms of each volume bound to a claim of the pod {@code podName} in {@code namespace}
         * with {@code spec} that has a required node affinity, each volume once; an empty entry is a volume no new
         * node could take. A claim not bound yet asks nothing. A generic ephemeral volume's claim is {@code <pod>-<volume>}, as
         * Kubernetes names it.
         */
        List<List<List<Requirement>>> termsOf(String namespace, String podName, JsonNode spec) {
            // Each volume once, however many of the pod's volume entries name it.
            Set<String> volumes = new LinkedHashSet<>();
            for (String claim : claimNames(podName, spec)) {
                String volume = volumeByClaim.get(namespace + "/" + claim);
                if (volume != null && termsByVolume.containsKey(volume)) {
                    volumes.add(volume);
                }
            }
            return volumes.stream().map(termsByVolume::get).toList();
        }
    }

    /** The claims a pod spec's volumes name: a claim's own name, or a generic ephemeral volume's {@code <pod>-<volume>}. */
    private static List<String> claimNames(String podName, JsonNode spec) {
        List<String> claims = new ArrayList<>();
        for (JsonNode volume : spec.path("volumes")) {
            String claim = JsonNodes.asText(volume.path("persistentVolumeClaim").path("claimName"), "");
            if (!claim.isEmpty()) {
                claims.add(claim);
            } else if (volume.has("ephemeral")) {
                claims.add(podName + "-" + JsonNodes.asText(volume.path("name")));
            }
        }
        return claims;
    }

    /** A requirement of a pool or a pod's node affinity: a label key, an operator and its values. */
    record Requirement(String key, String operator, List<String> values) {

        /** Whether a node with {@code labels} meets it, as Kubernetes evaluates a node selector requirement. */
        boolean matches(Map<String, String> labels) {
            String value = labels.get(key);
            return switch (operator) {
                case "In" -> value != null && values.contains(value);
                case "NotIn" -> value == null || !values.contains(value);
                case "Exists" -> value != null;
                case "DoesNotExist" -> value == null;
                case "Gt" -> compare(value) > 0;
                case "Lt" -> compare(value) < 0;
                default -> false;
            };
        }

        private int compare(String value) {
            if (value == null || values.size() != 1) {
                return 0;
            }
            try {
                return Long.compare(Long.parseLong(value), Long.parseLong(values.getFirst()));
            } catch (NumberFormatException expected) {
                // Gt and Lt compare integers; Kubernetes matches no node when either side isn't one, which 0 gives.
                return 0;
            }
        }
    }

    /** A taint, or a pod's toleration of taints. */
    record Taint(String key, String value, String effect) {
    }

    record Toleration(String key, String operator, String value, String effect) {

        boolean tolerates(Taint taint) {
            boolean effectMatches = effect == null || effect.isEmpty() || effect.equals(taint.effect());
            if (!effectMatches) {
                return false;
            }
            if (key == null || key.isEmpty()) {
                return "Exists".equals(operator);
            }
            return key.equals(taint.key())
                    && ("Exists".equals(operator) || Objects.equals(value == null ? "" : value,
                    taint.value() == null ? "" : taint.value()));
        }
    }

    /**
     * The CPU (millicores), memory (bytes) and nodes a pool's nodes have, or a pool's {@code limits} allow, each
     * {@link Long#MAX_VALUE} when unlimited.
     */
    record Capacity(long cpuMillis, long memoryBytes, long nodes) {

        static final Capacity NONE = new Capacity(0, 0, 0);
        static final Capacity UNLIMITED = new Capacity(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);

        /** The capacity of one node of {@code type}. */
        static Capacity of(CatalogInstanceType type) {
            return new Capacity(type.vcpu * 1000L, type.memoryMib * 1024L * 1024L, 1);
        }

        Capacity plus(Capacity other) {
            return new Capacity(cpuMillis + other.cpuMillis, memoryBytes + other.memoryBytes, nodes + other.nodes);
        }

        /** Whether this, a pool's nodes with one more, stays within {@code limits}. */
        boolean within(Capacity limits) {
            return cpuMillis <= limits.cpuMillis && memoryBytes <= limits.memoryBytes && nodes <= limits.nodes;
        }
    }

    /**
     * A NodePool: its NodeClass, its requirements, the taints and labels its nodes get, its weight, how long a node
     * stays empty or unchanged before it goes (null for {@code Never}), the {@code nodes} values of its disruption
     * budgets that cover emptiness, the {@code limits} its nodes' capacity may not pass, the {@code nodes} values of
     * its budgets that cover underutilized nodes, and whether its {@code consolidationPolicy} lets it consolidate
     * those ({@code WhenEmptyOrUnderutilized}, Karpenter's default) or only empty ones ({@code WhenEmpty}).
     */
    record NodePool(String name, String nodeClass, List<Requirement> requirements, List<Taint> taints,
                    Map<String, String> labels, int weight, Duration consolidateAfter, List<String> budgets,
                    Capacity limits, List<String> underutilizedBudgets, boolean consolidatesUnderutilized) {

        /** A pool that consolidates underutilized nodes within the same budgets as empty ones. */
        NodePool(String name, String nodeClass, List<Requirement> requirements, List<Taint> taints,
                 Map<String, String> labels, int weight, Duration consolidateAfter, List<String> budgets,
                 Capacity limits) {
            this(name, nodeClass, requirements, taints, labels, weight, consolidateAfter, budgets, limits, budgets,
                    true);
        }

        /** A pool without limits. */
        NodePool(String name, String nodeClass, List<Requirement> requirements, List<Taint> taints,
                 Map<String, String> labels, int weight, Duration consolidateAfter, List<String> budgets) {
            this(name, nodeClass, requirements, taints, labels, weight, consolidateAfter, budgets, Capacity.UNLIMITED);
        }

        /**
         * How many of the pool's {@code nodes} may be disrupted at once: the least its budgets allow, a percentage
         * of them rounded up, as Karpenter counts it (AWS removed the only node of a pool budgeted at 10%). Without
         * a budget Karpenter allows 10%.
         */
        int disruptable(int nodes) {
            return allowed(budgets, nodes);
        }

        /** As above; for underutilized nodes, by the budgets that cover them. */
        int disruptableUnderutilized(int nodes) {
            return allowed(underutilizedBudgets, nodes);
        }

        private static int allowed(List<String> budgets, int nodes) {
            List<String> values = budgets.isEmpty() ? List.of("10%") : budgets;
            int allowed = Integer.MAX_VALUE;
            for (String value : values) {
                try {
                    allowed = Math.min(allowed, value.endsWith("%")
                            ? (int) Math.ceil(nodes * Integer.parseInt(value.substring(0, value.length() - 1)) / 100.0)
                            : Integer.parseInt(value));
                } catch (NumberFormatException expected) {
                    // The NodePool schema refuses such a value; one that got through allows no disruption, the safe
                    // reading.
                    allowed = 0;
                }
            }
            return Math.max(0, allowed);
        }
    }

    /**
     * A pod the scheduler couldn't place, with what it asks of a node and the resources it requests. Its own required
     * node affinity ({@code affinityTerms}) and that of each volume bound to its claims ({@code volumeTerms}, one
     * entry a volume) are kept apart and each checked against a node, as the scheduler checks them, so no combination
     * of their terms is built.
     */
    record PendingPod(String namespace, String name, long cpuMillis, long memoryBytes,
                      Map<String, String> nodeSelector, List<List<Requirement>> affinityTerms,
                      List<Toleration> tolerations, Map<String, String> labels, List<PodTerm> antiAffinity,
                      List<ZoneSpread> zoneSpread, List<List<List<Requirement>>> volumeTerms) {

        /** A pod with no bound volume that asks anything of its node. */
        PendingPod(String namespace, String name, long cpuMillis, long memoryBytes, Map<String, String> nodeSelector,
                   List<List<Requirement>> affinityTerms, List<Toleration> tolerations, Map<String, String> labels,
                   List<PodTerm> antiAffinity, List<ZoneSpread> zoneSpread) {
            this(namespace, name, cpuMillis, memoryBytes, nodeSelector, affinityTerms, tolerations, labels,
                    antiAffinity, zoneSpread, List.of());
        }

        /** A pod with no zone spread constraint. */
        PendingPod(String namespace, String name, long cpuMillis, long memoryBytes, Map<String, String> nodeSelector,
                   List<List<Requirement>> affinityTerms, List<Toleration> tolerations, Map<String, String> labels,
                   List<PodTerm> antiAffinity) {
            this(namespace, name, cpuMillis, memoryBytes, nodeSelector, affinityTerms, tolerations, labels,
                    antiAffinity, List.of());
        }

        /** A pod with no labels and no pod anti-affinity. */
        PendingPod(String namespace, String name, long cpuMillis, long memoryBytes, Map<String, String> nodeSelector,
                   List<List<Requirement>> affinityTerms, List<Toleration> tolerations) {
            this(namespace, name, cpuMillis, memoryBytes, nodeSelector, affinityTerms, tolerations, Map.of(), List.of());
        }

        /**
         * Whether a node with {@code labels} meets the alternatives {@code terms} of a required node affinity: no
         * term, or one whose every requirement it meets.
         */
        private static boolean meets(List<List<Requirement>> terms, Map<String, String> labels) {
            return terms.isEmpty() || terms.stream().anyMatch(term -> term.stream().allMatch(r -> r.matches(labels)));
        }

        /**
         * Whether a node in {@code zone} could meet the pod's own required node affinity and each bound volume's, by
         * their requirements on {@link #ZONE_LABEL} alone.
         */
        boolean zoneMeets(String zone) {
            Map<String, String> zoneLabels = Map.of(ZONE_LABEL, zone);
            return Stream.concat(Stream.of(affinityTerms), volumeTerms.stream()).allMatch(terms -> terms.isEmpty()
                    || terms.stream().anyMatch(term -> term.stream().filter(r -> ZONE_LABEL.equals(r.key()))
                            .allMatch(r -> r.matches(zoneLabels))));
        }

        /** The pod as one placed on a node, for the anti-affinity of the pods after it. */
        BoundPod bound() {
            return new BoundPod(namespace, labels, antiAffinity);
        }

        /** Whether a node with {@code labels} and {@code taints} could take it. */
        boolean fits(Map<String, String> labels, List<Taint> taints) {
            for (Map.Entry<String, String> wanted : nodeSelector.entrySet()) {
                if (!wanted.getValue().equals(labels.get(wanted.getKey()))) {
                    return false;
                }
            }
            if (!meets(affinityTerms, labels) || !volumeTerms.stream().allMatch(terms -> meets(terms, labels))) {
                return false;
            }
            for (Taint taint : taints) {
                boolean scheduling = "NoSchedule".equals(taint.effect()) || "NoExecute".equals(taint.effect());
                if (scheduling && tolerations.stream().noneMatch(t -> t.tolerates(taint))) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * A required pod anti-affinity term on {@code kubernetes.io/hostname}: the pods it keeps a pod off the node of,
     * by label selector and namespaces ({@code null} for every namespace, as a {@code namespaceSelector} reads).
     */
    record PodTerm(Map<String, String> matchLabels, List<Requirement> matchExpressions, Set<String> namespaces) {

        boolean matches(String namespace, Map<String, String> labels) {
            if (namespaces != null && !namespaces.contains(namespace)) {
                return false;
            }
            for (Map.Entry<String, String> wanted : matchLabels.entrySet()) {
                if (!wanted.getValue().equals(labels.get(wanted.getKey()))) {
                    return false;
                }
            }
            return matchExpressions.stream().allMatch(r -> r.matches(labels));
        }
    }

    /**
     * A pod's topology spread constraint on {@code topology.kubernetes.io/zone} that the scheduler enforces
     * ({@code whenUnsatisfiable: DoNotSchedule}): the pods it counts, in the pod's own namespace, and how many more of
     * them one zone may have than the zone with the fewest.
     */
    record ZoneSpread(PodTerm selector, int maxSkew) {
    }

    /**
     * Where the cluster's pods run by zone, as the scheduler counts them for zone spread constraints: each zone's
     * pods, and its nodes' labels, which decide the zones a pod could run in. Placing a pod adds it to its zone.
     */
    static final class Zones {
        private final Map<String, List<CountedPod>> pods;
        private final Map<String, List<Map<String, String>>> nodes;
        /** By pod: the zones of the nodes it could run on, which don't change in a pass. */
        private final Map<PendingPod, Set<String>> nodeZones = new IdentityHashMap<>();
        /**
         * By pod, then constraint, then zone: the matching pods on nodes the pod could run on; placing a pod clears
         * it.
         */
        private final Map<PendingPod, Map<ZoneSpread, Map<String, Long>>> counts = new IdentityHashMap<>();

        /** A pod counted in a zone, with the labels of its node. */
        private record CountedPod(BoundPod pod, Map<String, String> nodeLabels) {
        }

        private Zones(Map<String, List<CountedPod>> pods, Map<String, List<Map<String, String>>> nodes) {
            this.pods = pods;
            this.nodes = nodes;
        }

        /** No pod and no node known: a zone spread constraint allows any zone. */
        static Zones none() {
            return new Zones(new LinkedHashMap<>(), new LinkedHashMap<>());
        }

        /**
         * The zones of {@code nodesByName} (the cluster's nodes, by name) and the pods of {@code kubectl get pods -A
         * -o json} bound to them that haven't finished or begun to go.
         */
        static Zones of(JsonNode podList, Map<String, JsonNode> nodesByName) {
            Zones zones = none();
            Map<String, Map<String, String>> labelsOfNode = new HashMap<>();
            nodesByName.forEach((name, node) -> {
                Map<String, String> labels = new LinkedHashMap<>();
                node.path("metadata").path("labels").properties()
                        .forEach(e -> labels.put(e.getKey(), JsonNodes.asText(e.getValue())));
                String zone = labels.get(ZONE_LABEL);
                if (zone != null) {
                    labelsOfNode.put(name, labels);
                    zones.nodes.computeIfAbsent(zone, z -> new ArrayList<>()).add(labels);
                }
            });
            for (JsonNode item : podList.path("items")) {
                Map<String, String> nodeLabels = labelsOfNode.get(JsonNodes.asText(item.path("spec").path("nodeName"), ""));
                String phase = JsonNodes.asText(item.path("status").path("phase"));
                if (nodeLabels == null || "Succeeded".equals(phase) || "Failed".equals(phase)
                        || !item.path("metadata").path("deletionTimestamp").isMissingNode()) {
                    continue;
                }
                zones.pods.computeIfAbsent(nodeLabels.get(ZONE_LABEL), z -> new ArrayList<>()).add(new CountedPod(
                        new BoundPod(JsonNodes.asText(item.path("metadata").path("namespace")), podLabels(item), List.of()),
                        nodeLabels));
            }
            return zones;
        }

        /** A copy, which placing pods leaves this one as it was. */
        Zones copy() {
            Map<String, List<CountedPod>> podsCopy = new LinkedHashMap<>();
            pods.forEach((zone, list) -> podsCopy.put(zone, new ArrayList<>(list)));
            return new Zones(podsCopy, nodes);
        }

        /** Counts {@code pod} in {@code zone}, as placed on a node there with {@code nodeLabels}. */
        void add(String zone, PendingPod pod, Map<String, String> nodeLabels) {
            if (zone != null) {
                pods.computeIfAbsent(zone, z -> new ArrayList<>()).add(new CountedPod(pod.bound(), nodeLabels));
                counts.clear();
            }
        }

        /**
         * Whether {@code pod} may go to {@code zone} by its zone spread constraints, as the scheduler checks them:
         * the zone's matching pods, with this one, may exceed those of the zone with the fewest by at most
         * {@code maxSkew}, counting only pods on nodes the pod's node selector and required affinity accept (the
         * default {@code nodeAffinityPolicy: Honor}), over the zones whose nodes the pod could run on, {@code launchable} ones (where a new node
         * could go) and {@code zone} itself. A zone not known allows it.
         */
        boolean allows(PendingPod pod, String zone, List<String> launchable) {
            if (zone == null || pod.zoneSpread().isEmpty()) {
                return true;
            }
            // The zones the pod could run in: those of nodes it could run on, and the launchable ones its own node
            // selector and required affinity allow, as Kubernetes honours the pod's node affinity for its domains.
            Set<String> domains = new LinkedHashSet<>(nodeZones.computeIfAbsent(pod, p -> {
                Set<String> zones = new LinkedHashSet<>();
                nodes.forEach((name, labels) -> {
                    if (labels.stream().anyMatch(node -> p.fits(node, List.of()))) {
                        zones.add(name);
                    }
                });
                return zones;
            }));
            launchable.stream().filter(Objects::nonNull).filter(z -> zoneAllowed(pod, z)).forEach(domains::add);
            domains.add(zone);
            for (ZoneSpread spread : pod.zoneSpread()) {
                Map<String, Long> counts = new HashMap<>();
                domains.forEach(d -> counts.put(d, matching(pod, spread, d)));
                long fewest = counts.values().stream().mapToLong(Long::longValue).min().orElse(0);
                // The pod counts in its zone only when the constraint's selector names it, as Kubernetes counts it.
                long self = spread.selector().matches(pod.namespace(), pod.labels()) ? 1 : 0;
                if (counts.get(zone) + self - fewest > spread.maxSkew()) {
                    return false;
                }
            }
            return true;
        }

        /** Whether {@code pod}'s node selector and required node affinity allow a node in {@code zone}. */
        private static boolean zoneAllowed(PendingPod pod, String zone) {
            String wanted = pod.nodeSelector().get(ZONE_LABEL);
            if (wanted != null && !wanted.equals(zone)) {
                return false;
            }
            return pod.zoneMeets(zone);
        }

        /**
         * The zones of {@code zones} that {@code pod}'s zone spread constraints allow a new node in, those with the
         * fewest matching pods first, as Karpenter places a node to keep the spread; all of them, as given, for a pod
         * without such a constraint.
         */
        List<String> preferred(PendingPod pod, List<String> zones) {
            if (pod.zoneSpread().isEmpty()) {
                return zones;
            }
            return zones.stream()
                    .filter(zone -> allows(pod, zone, zones))
                    .sorted(Comparator.comparingLong((String zone) -> pod.zoneSpread().stream()
                            .mapToLong(spread -> matching(pod, spread, zone)).sum()))
                    .toList();
        }

        /** The pods in {@code zone} that {@code spread} matches, on nodes {@code pod} could run on. */
        private long matching(PendingPod pod, ZoneSpread spread, String zone) {
            return counts.computeIfAbsent(pod, p -> new HashMap<>()).computeIfAbsent(spread, k -> new HashMap<>())
                    .computeIfAbsent(zone, z -> pods.getOrDefault(z, List.of()).stream()
                            .filter(other -> spread.selector().matches(other.pod().namespace(), other.pod().labels()))
                            .filter(other -> pod.fits(other.nodeLabels(), List.of())).count());
        }
    }

    /** A pod on a node, with what its own anti-affinity keeps off that node. */
    record BoundPod(String namespace, Map<String, String> labels, List<PodTerm> antiAffinity) {

        /** Whether the pod and this one can't share a node, by either one's required anti-affinity. */
        boolean conflicts(PendingPod pod) {
            return pod.antiAffinity().stream().anyMatch(t -> t.matches(namespace, labels))
                    || antiAffinity.stream().anyMatch(t -> t.matches(pod.namespace(), pod.labels()));
        }
    }

    /**
     * A node Auto Mode launched for a pool, joined or still joining, with the CPU and memory its pods request: a
     * pending pod it has room for is left to the scheduler rather than given another node.
     */
    record PoolNode(String instanceId, NodePool pool, CatalogInstanceType instanceType, String zone,
                    long freeCpuMillis, long freeMemoryBytes, int freePods, boolean schedulable,
                    List<Taint> nodeTaints, List<BoundPod> pods) {

        /** A node whose pods carry no labels and no anti-affinity that could keep a pending pod off it. */
        PoolNode(String instanceId, NodePool pool, CatalogInstanceType instanceType, String zone, long freeCpuMillis,
                 long freeMemoryBytes, int freePods, boolean schedulable, List<Taint> nodeTaints) {
            this(instanceId, pool, instanceType, zone, freeCpuMillis, freeMemoryBytes, freePods, schedulable,
                    nodeTaints, List.of());
        }

        /**
         * A node still joining, with its pods' requests: it has what a node of its instance type offers pods
         * ({@link EksNodeCapacity#allocatable}), as no kubelet has said yet, all its pod slots, and no taints but its
         * pool's.
         */
        PoolNode(String instanceId, NodePool pool, CatalogInstanceType instanceType, String zone, long usedCpuMillis,
                 long usedMemoryBytes) {
            this(instanceId, pool, instanceType, zone,
                    EksNodeCapacity.allocatable(instanceType).cpuMillis() - usedCpuMillis,
                    EksNodeCapacity.allocatable(instanceType).memoryBytes() - usedMemoryBytes, MAX_PODS, true,
                    List.of());
        }

        /** The taints a pod must tolerate there: the pool's and any the node carries besides. */
        List<Taint> taints() {
            List<Taint> all = new ArrayList<>(pool.taints());
            nodeTaints.stream().filter(t -> !all.contains(t)).forEach(all::add);
            return all;
        }
    }

    /** The pending pods no pool node has room for, and the nodes whose room the others are counting on. */
    record Room(List<PendingPod> left, Set<String> counted) {
    }

    /** A node to launch: its pool, instance type, zone (null when no subnet's zone is known) and labels, and its pods. */
    record Launch(NodePool pool, CatalogInstanceType instanceType, String zone, Map<String, String> labels,
                  List<PendingPod> pods) {
    }

    /** An instance type in a zone, the two things a launch picks for its pool. */
    private record Placement(CatalogInstanceType type, String zone) {
    }

    /**
     * The labels a node of {@code type} in {@code pool} carries, as Auto Mode's nodes do (measured): architecture,
     * OS, instance type, capacity type, the {@code eks.amazonaws.com/instance-*} attributes, its pool, the compute
     * type, its zone when known, and the pool's own labels.
     */
    static Map<String, String> labels(CatalogInstanceType type, NodePool pool, String zone) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("kubernetes.io/arch", architecture(type));
        labels.put("kubernetes.io/os", "linux");
        labels.put("node.kubernetes.io/instance-type", type.instanceType);
        labels.put("karpenter.sh/capacity-type", "on-demand");
        String family = type.instanceType.substring(0, type.instanceType.indexOf('.'));
        Matcher parts = FAMILY.matcher(family);
        if (parts.matches()) {
            labels.put(LABEL_PREFIX + "category", parts.group(1));
            labels.put(LABEL_PREFIX + "generation", parts.group(2));
        }
        labels.put(LABEL_PREFIX + "family", family);
        labels.put(LABEL_PREFIX + "size", type.instanceType.substring(type.instanceType.indexOf('.') + 1));
        labels.put(LABEL_PREFIX + "cpu", String.valueOf(type.vcpu));
        labels.put(LABEL_PREFIX + "memory", String.valueOf(type.memoryMib));
        labels.put(NODEPOOL_LABEL, pool.name());
        labels.put(COMPUTE_TYPE_LABEL, "auto");
        if (zone != null) {
            labels.put(ZONE_LABEL, zone);
        }
        labels.putAll(pool.labels());
        return labels;
    }

    static String architecture(CatalogInstanceType type) {
        return type.supportedArchitectures.contains("arm64") ? "arm64" : "amd64";
    }

    /**
     * Whether a node with {@code labels} meets every requirement of {@code pool} that names a label Floci gives
     * its nodes; a requirement on another label (an attribute Floci doesn't model, such as a CPU manufacturer or
     * GPU count) is left out.
     */
    static boolean poolAllows(NodePool pool, Map<String, String> labels) {
        return pool.requirements().stream()
                .filter(r -> labels.containsKey(r.key()) || MODELLED_LABELS.contains(r.key()))
                .allMatch(r -> r.matches(labels));
    }

    /**
     * The nodes to launch for {@code pods}: each pod goes to the first pool, by weight then name, that has an
     * instance type, in a zone of its NodeClass's subnets ({@code zonesByNodeClass}), that its requirements allow,
     * the pod's constraints accept and its requests fit. Each pool gets one node, of the smallest such type that
     * fits all of its pods, or else the largest pod; those left over get one on a later pass. Pods no pool can take
     * are left out. A pool whose NodeClass's zones aren't known launches nodes with no zone label.
     */
    static List<Launch> plan(List<NodePool> pools, List<PendingPod> pods, List<CatalogInstanceType> types,
                             Map<String, List<String>> zonesByNodeClass) {
        return plan(pools, pods, types, zonesByNodeClass, List.of());
    }

    /**
     * As above; with the cluster's DaemonSet pods, as {@link #daemonPods} reads them: a node is sized for its
     * waiting pods and the DaemonSet pods that would run on it too, as Karpenter sizes it.
     */
    static List<Launch> plan(List<NodePool> pools, List<PendingPod> pods, List<CatalogInstanceType> types,
                             Map<String, List<String>> zonesByNodeClass, List<PendingPod> daemons) {
        return plan(pools, pods, types, zonesByNodeClass, daemons, null);
    }

    /** As above; with the region the nodes join in, whose label DaemonSets may select on. */
    static List<Launch> plan(List<NodePool> pools, List<PendingPod> pods, List<CatalogInstanceType> types,
                             Map<String, List<String>> zonesByNodeClass, List<PendingPod> daemons, String region) {
        return plan(pools, pods, types, zonesByNodeClass, daemons, region, Map.of());
    }

    /**
     * As above; with the capacity each pool's nodes already have, joined or joining, by pool name: no pool gets a node
     * that would take it past its {@code limits}, as Karpenter counts them, and a pod goes to the next pool that
     * could take it.
     */
    static List<Launch> plan(List<NodePool> pools, List<PendingPod> pods, List<CatalogInstanceType> types,
                             Map<String, List<String>> zonesByNodeClass, List<PendingPod> daemons, String region,
                             Map<String, Capacity> used) {
        return plan(pools, pods, types, zonesByNodeClass, daemons, region, used, Zones.none());
    }

    /**
     * As above; with where the cluster's pods run by zone: a pod with a zone spread constraint gets its node in a
     * zone the constraint allows, the one with the fewest matching pods first, as Karpenter places one to keep the
     * spread, and the pods of a pool that spread over zones get a node in each. A pod no zone of a pool allows goes to
     * the next pool, or waits.
     */
    static List<Launch> plan(List<NodePool> pools, List<PendingPod> pods, List<CatalogInstanceType> types,
                             Map<String, List<String>> zonesByNodeClass, List<PendingPod> daemons, String region,
                             Map<String, Capacity> used, Zones zones) {
        Zones placed = zones.copy();
        List<NodePool> ordered = pools.stream()
                .sorted(Comparator.comparingInt(NodePool::weight).reversed().thenComparing(NodePool::name))
                .toList();
        List<CatalogInstanceType> sized = types.stream()
                .filter(t -> t.vcpu >= MIN_VCPUS && t.instanceType.contains("."))
                .sorted(Comparator.comparingInt((CatalogInstanceType t) -> t.vcpu)
                        .thenComparingInt(t -> t.memoryMib).thenComparing(t -> t.instanceType))
                .toList();
        // By pool, then by the zone a spreading pod was given (null for the pool's others), each group one node.
        Map<String, Map<String, List<PendingPod>>> byPool = new LinkedHashMap<>();
        // By pool, then zone: the labels of the node a spreading group gets, which its counted pods share, so they
        // count on the type that holds the whole group as it grows.
        Map<String, Map<String, Map<String, String>>> groupNodeLabels = new HashMap<>();
        for (PendingPod pod : pods) {
            for (NodePool pool : ordered) {
                List<String> placesIn = placed.preferred(pod, zonesOf(pool, zonesByNodeClass));
                if (placesIn.isEmpty()) {
                    continue;
                }
                Optional<Placement> placement = candidate(pool, sized, placesIn, pod, pod.cpuMillis(),
                        pod.memoryBytes(), daemons, region, used);
                if (placement.isPresent()) {
                    String zone = pod.zoneSpread().isEmpty() ? null : placement.get().zone();
                    List<PendingPod> group = byPool.computeIfAbsent(pool.name(), k -> new LinkedHashMap<>())
                            .computeIfAbsent(zone, k -> new ArrayList<>());
                    if (zone != null) {
                        // A spreading pod joins its zone's node only while one node holds them all: counted there, a
                        // pod the node couldn't take would send the next one to another zone for nothing. It waits
                        // for the next pass, which counts the pods placed by then.
                        Optional<Placement> whole = placeAll(pool, append(group, pod), List.of(zone), sized, daemons,
                                region, used);
                        if (!group.isEmpty() && whole.isEmpty()) {
                            break;
                        }
                        Map<String, String> nodeLabels = groupNodeLabels.computeIfAbsent(pool.name(),
                                k -> new HashMap<>()).computeIfAbsent(zone, k -> new HashMap<>());
                        nodeLabels.clear();
                        nodeLabels.putAll(labels(whole.orElse(placement.get()).type(), pool, zone));
                        placed.add(zone, pod, nodeLabels);
                    }
                    group.add(pod);
                    break;
                }
            }
        }
        List<Launch> launches = new ArrayList<>();
        // Each node planned counts against its pool's limits before the next, as the pool's nodes already do.
        Map<String, Capacity> planned = new HashMap<>(used);
        for (NodePool pool : ordered) {
            for (Map.Entry<String, List<PendingPod>> zoned : byPool.getOrDefault(pool.name(), Map.of()).entrySet()) {
                for (Launch launch : launch(pool, zoned.getValue(), zoned.getKey() != null ? List.of(zoned.getKey())
                        : zonesOf(pool, zonesByNodeClass), sized, daemons, region, planned)) {
                    launches.add(launch);
                    planned.merge(pool.name(), Capacity.of(launch.instanceType()), Capacity::plus);
                }
            }
        }
        return launches;
    }

    /**
     * The type and zone of one node, in one of {@code placesIn}, for all of {@code group}: sized for the group's
     * requests by its largest pod, every pod accepting the type. None when no type holds them all.
     */
    private static Optional<Placement> placeAll(NodePool pool, List<PendingPod> group, List<String> placesIn,
                                                List<CatalogInstanceType> sized, List<PendingPod> daemons,
                                                String region, Map<String, Capacity> used) {
        return candidate(pool, sized, placesIn, largest(group), group.stream().mapToLong(PendingPod::cpuMillis).sum(),
                group.stream().mapToLong(PendingPod::memoryBytes).sum(), daemons, region, used)
                .filter(p -> group.stream().allMatch(pod -> pod.fits(labels(p.type(), pool, p.zone()), pool.taints())));
    }

    private static PendingPod largest(List<PendingPod> group) {
        return group.stream().max(Comparator.comparingLong(PendingPod::cpuMillis)
                .thenComparingLong(PendingPod::memoryBytes)).orElseThrow();
    }

    private static List<PendingPod> append(List<PendingPod> group, PendingPod pod) {
        List<PendingPod> all = new ArrayList<>(group);
        all.add(pod);
        return all;
    }

    /** A node for {@code group}, pods of {@code pool}, in one of {@code placesIn}: none when no type fits. */
    private static List<Launch> launch(NodePool pool, List<PendingPod> group, List<String> placesIn,
                                       List<CatalogInstanceType> sized, List<PendingPod> daemons, String region,
                                       Map<String, Capacity> used) {
        PendingPod largest = largest(group);
        Optional<Placement> placement = placeAll(pool, group, placesIn, sized, daemons, region, used)
                .or(() -> candidate(pool, sized, placesIn, largest, largest.cpuMillis(), largest.memoryBytes(),
                        daemons, region, used));
        return placement.map(p -> List.of(new Launch(pool, p.type(), p.zone(),
                labels(p.type(), pool, p.zone()), List.copyOf(group)))).orElse(List.of());
    }

    /**
     * The pods none of the pools' nodes has room for: each pod takes room on the first schedulable node whose
     * labels and taints, the pool's and the node's own, it accepts, that has a pod slot left, whose free CPU and
     * memory fit its requests, and where no pod, one there or one counted on it before, shares it against either's
     * required anti-affinity on {@code kubernetes.io/hostname},
     * as Karpenter counts its nodes, those still joining among them, before it launches another. A cordoned node
     * has no room.
     */
    static Room withoutRoom(List<PendingPod> pods, List<PoolNode> nodes) {
        return withoutRoom(pods, nodes, Zones.none());
    }

    /**
     * As above; with where the cluster's pods run by zone: a node has room for a pod only in a zone its zone spread
     * constraints allow, as the scheduler places it. Each pod placed is counted in {@code zones}, so a launch after
     * this sees the pods counted on nodes still joining.
     */
    static Room withoutRoom(List<PendingPod> pods, List<PoolNode> nodes, Zones zones) {
        long[] freeCpu = new long[nodes.size()];
        long[] freeMemory = new long[nodes.size()];
        int[] freePods = new int[nodes.size()];
        List<List<BoundPod>> onNode = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++) {
            PoolNode node = nodes.get(i);
            onNode.add(new ArrayList<>(node.pods()));
            freeCpu[i] = node.freeCpuMillis();
            freeMemory[i] = node.freeMemoryBytes();
            freePods[i] = node.freePods();
        }
        List<PendingPod> left = new ArrayList<>();
        Set<String> counted = new HashSet<>();
        for (PendingPod pod : pods) {
            boolean placed = false;
            for (int i = 0; i < nodes.size() && !placed; i++) {
                PoolNode node = nodes.get(i);
                if (node.schedulable() && freePods[i] > 0 && freeCpu[i] >= pod.cpuMillis()
                        && freeMemory[i] >= pod.memoryBytes()
                        && pod.fits(labels(node.instanceType(), node.pool(), node.zone()), node.taints())
                        && onNode.get(i).stream().noneMatch(other -> other.conflicts(pod))
                        && zones.allows(pod, node.zone(), List.of())) {
                    zones.add(node.zone(), pod, labels(node.instanceType(), node.pool(), node.zone()));
                    freeCpu[i] -= pod.cpuMillis();
                    freeMemory[i] -= pod.memoryBytes();
                    freePods[i]--;
                    onNode.get(i).add(pod.bound());
                    counted.add(node.instanceId());
                    placed = true;
                }
            }
            if (!placed) {
                left.add(pod);
            }
        }
        return new Room(left, counted);
    }

    /**
     * The zones {@code pool} can launch a node in: those of its NodeClass's subnets that its zone requirements allow,
     * so a zone spread counts only zones a node can go to; a single null when the NodeClass's zones aren't known.
     */
    private static List<String> zonesOf(NodePool pool, Map<String, List<String>> zonesByNodeClass) {
        List<String> zones = zonesByNodeClass.getOrDefault(pool.nodeClass(), List.of());
        if (zones.isEmpty()) {
            return Collections.singletonList(null);
        }
        List<Requirement> zoneRequirements = pool.requirements().stream()
                .filter(r -> ZONE_LABEL.equals(r.key())).toList();
        return zones.stream().filter(zone -> zoneRequirements.stream()
                .allMatch(r -> r.matches(Map.of(ZONE_LABEL, zone)))).toList();
    }

    private static Optional<Placement> candidate(NodePool pool, List<CatalogInstanceType> sized, List<String> zones,
                                                 PendingPod pod, long cpuMillis, long memoryBytes,
                                                 List<PendingPod> daemons, String region,
                                                 Map<String, Capacity> used) {
        Capacity poolUsed = used.getOrDefault(pool.name(), Capacity.NONE);
        for (CatalogInstanceType type : sized) {
            if (!poolUsed.plus(Capacity.of(type)).within(pool.limits())) {
                continue;
            }
            for (String zone : zones) {
                Map<String, String> labels = labels(type, pool, zone);
                long[] daemon = daemonRequests(daemons, withRegion(labels, region), pool.taints());
                // Sized by what the node offers pods once its kubelet reserves its share, as Karpenter sizes it.
                EksNodeCapacity.Allocatable offered = EksNodeCapacity.allocatable(type);
                if (offered.cpuMillis() < cpuMillis + daemon[0] || offered.memoryBytes() < memoryBytes + daemon[1]) {
                    continue;
                }
                if (poolAllows(pool, labels) && pod.fits(labels, pool.taints())) {
                    return Optional.of(new Placement(type, zone));
                }
            }
        }
        return Optional.empty();
    }

    /** A node's labels with the {@code topology.kubernetes.io/region} it joins with, when the region is known. */
    static Map<String, String> withRegion(Map<String, String> labels, String region) {
        if (region == null) {
            return labels;
        }
        Map<String, String> all = new LinkedHashMap<>(labels);
        all.put(REGION_LABEL, region);
        return all;
    }

    /**
     * The CPU (millicores) and memory (bytes) the DaemonSet pods that would run on a node of {@code labels} and
     * {@code taints} request: those whose node selector, required node affinity and tolerations accept it.
     */
    static long[] daemonRequests(List<PendingPod> daemons, Map<String, String> labels, List<Taint> taints) {
        long[] total = new long[2];
        for (PendingPod daemon : daemons) {
            if (daemon.fits(labels, taints)) {
                total[0] += daemon.cpuMillis();
                total[1] += daemon.memoryBytes();
            }
        }
        return total;
    }

    /**
     * The pod each DaemonSet of {@code kubectl get daemonsets -A -o json} runs on a node, with its template's
     * requests, node selector, required node affinity and tolerations, read as {@link #unschedulablePods} reads a
     * pod's; one none of whose affinity terms a new node could match is left out. The DaemonSet controller lets its pods onto
     * an unschedulable node, which Floci's nodes don't need.
     */
    static List<PendingPod> daemonPods(JsonNode list) {
        List<PendingPod> daemons = new ArrayList<>();
        for (JsonNode item : list.path("items")) {
            JsonNode spec = item.path("spec").path("template").path("spec");
            Optional<NodeAsk> ask = nodeAsk(spec, false);
            if (ask.isEmpty()) {
                continue;
            }
            long[] requests = requests(spec);
            daemons.add(new PendingPod(JsonNodes.asText(item.path("metadata").path("namespace")),
                    JsonNodes.asText(item.path("metadata").path("name")), requests[0], requests[1], ask.get().nodeSelector(),
                    ask.get().affinityTerms(), ask.get().tolerations()));
        }
        return daemons;
    }

    /** What a pod spec asks of its node: its node selector, required node affinity terms and tolerations. */
    private record NodeAsk(Map<String, String> nodeSelector, List<List<Requirement>> affinityTerms,
                           List<Toleration> tolerations) {
    }

    /**
     * What a pod spec asks of a node Auto Mode launches, or empty when no such node could take it. The required node
     * affinity terms are alternatives: one with {@code matchFields}, which names nodes and so none Auto Mode
     * launches, or with no expressions, which Kubernetes matches with no node, is no alternative for a new node, and
     * a spec all of whose terms are such asks for none. With {@code refuseMatchFields}, a spec with any
     * {@code matchFields} term asks for none, as Karpenter refuses a pending pod with one ("node selector term with
     * matchFields is not supported") rather than read its other terms.
     */
    private static Optional<NodeAsk> nodeAsk(JsonNode spec, boolean refuseMatchFields) {
        JsonNode termList = spec.path("affinity").path("nodeAffinity")
                .path("requiredDuringSchedulingIgnoredDuringExecution").path("nodeSelectorTerms");
        List<List<Requirement>> terms = new ArrayList<>();
        for (JsonNode term : termList) {
            if (refuseMatchFields && !term.path("matchFields").isEmpty()) {
                return Optional.empty();
            }
            if (term.path("matchFields").isEmpty() && !term.path("matchExpressions").isEmpty()) {
                terms.add(requirements(term.path("matchExpressions")));
            }
        }
        if (!termList.isEmpty() && terms.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> selector = new LinkedHashMap<>();
        spec.path("nodeSelector").properties().forEach(e -> selector.put(e.getKey(), JsonNodes.asText(e.getValue())));
        List<Toleration> tolerations = new ArrayList<>();
        spec.path("tolerations").forEach(t -> tolerations.add(new Toleration(JsonNodes.asText(t.path("key"), ""),
                JsonNodes.asText(t.path("operator"), "Equal"), JsonNodes.asText(t.path("value"), ""), JsonNodes.asText(t.path("effect"), ""))));
        return Optional.of(new NodeAsk(selector, List.copyOf(terms), List.copyOf(tolerations)));
    }

    /** A CPU quantity as Kubernetes writes it: whole cores as a number, else millicores ({@code 1780m}). */
    static String cpuQuantity(long millis) {
        return millis % 1000 == 0 ? String.valueOf(millis / 1000) : millis + "m";
    }

    /** A memory quantity as a node's capacity gives it, in kibibytes ({@code 3858672Ki}), or bytes when not whole. */
    static String memoryQuantity(long bytes) {
        return bytes % 1024 == 0 ? bytes / 1024 + "Ki" : String.valueOf(bytes);
    }

    /** A pool's {@code limits}: {@code cpu}, {@code memory} and {@code nodes}, each unlimited when it doesn't say. */
    static Capacity limits(JsonNode limits) {
        return new Capacity(
                limits.hasNonNull("cpu") ? cpuMillis(JsonNodes.asText(limits.path("cpu"))) : Long.MAX_VALUE,
                limits.hasNonNull("memory") ? bytes(JsonNodes.asText(limits.path("memory"))) : Long.MAX_VALUE,
                limits.hasNonNull("nodes") ? count(JsonNodes.asText(limits.path("nodes"))) : Long.MAX_VALUE);
    }

    /** The NodePools of {@code kubectl get nodepools -o json}. */
    static List<NodePool> nodePools(JsonNode list) {
        List<NodePool> pools = new ArrayList<>();
        for (JsonNode item : list.path("items")) {
            // A pool being deleted launches nothing more and its nodes go, as Karpenter treats it.
            if (item.path("metadata").has("deletionTimestamp")) {
                continue;
            }
            JsonNode template = item.path("spec").path("template");
            Map<String, String> labels = new LinkedHashMap<>();
            template.path("metadata").path("labels").properties()
                    .forEach(e -> labels.put(e.getKey(), JsonNodes.asText(e.getValue())));
            List<Taint> taints = new ArrayList<>();
            template.path("spec").path("taints").forEach(t -> taints.add(new Taint(JsonNodes.asText(t.path("key")),
                    JsonNodes.asText(t.path("value"), ""), JsonNodes.asText(t.path("effect")))));
            JsonNode disruption = item.path("spec").path("disruption");
            pools.add(new NodePool(JsonNodes.asText(item.path("metadata").path("name")),
                    nodeClassName(item),
                    requirements(template.path("spec").path("requirements")), List.copyOf(taints), labels,
                    JsonNodes.asInt(item.path("spec").path("weight"), 0), consolidateAfter(JsonNodes.asText(disruption.path("consolidateAfter"), "0s")),
                    budgets(disruption, "Empty"), limits(item.path("spec").path("limits")),
                    budgets(disruption, "Underutilized"),
                    !"WhenEmpty".equals(JsonNodes.asText(disruption.path("consolidationPolicy"), "WhenEmptyOrUnderutilized"))));
        }
        return pools;
    }

    /**
     * The {@code nodes} values of a pool's disruption budgets that cover {@code reason} ({@code Empty} or
     * {@code Underutilized}): a budget naming reasons covers only those, one without covers every reason. A budget
     * with a schedule applies only in its window, which Floci doesn't model; the others always do.
     */
    private static List<String> budgets(JsonNode disruption, String reason) {
        List<String> budgets = new ArrayList<>();
        disruption.path("budgets").forEach(b -> {
            boolean covers = !b.has("reasons") || b.path("reasons").isEmpty();
            for (JsonNode named : b.path("reasons")) {
                covers |= reason.equals(JsonNodes.asText(named));
            }
            if (covers && JsonNodes.asText(b.path("schedule"), "").isEmpty() && !JsonNodes.asText(b.path("nodes"), "").isEmpty()) {
                budgets.add(JsonNodes.asText(b.path("nodes")));
            }
        });
        return List.copyOf(budgets);
    }

    /**
     * The pods of {@code kubectl get pods -A -o json} the scheduler marked unschedulable and a new node could take.
     * As Karpenter does, a DaemonSet's pods are left out, as are pods with a required node affinity term that pins
     * named nodes ({@code matchFields}), which Karpenter refuses, and pods whose terms are all empty, which match no
     * node (see {@link #nodeAsk}).
     */
    static List<PendingPod> unschedulablePods(JsonNode list) {
        return unschedulablePods(list, ClaimedVolumes.NONE);
    }

    /**
     * As above; with what the pods' bound claims ask of a node ({@code volumes}): a pod must also meet each bound
     * volume's node affinity, and a pod with a volume no new node could take is left out.
     */
    static List<PendingPod> unschedulablePods(JsonNode list, ClaimedVolumes volumes) {
        List<PendingPod> pods = new ArrayList<>();
        for (JsonNode item : list.path("items")) {
            if (placeable(item)) {
                pod(item, volumes).ifPresent(pods::add);
            }
        }
        return pods;
    }

    /**
     * Whether a pod Floci places ({@link #unschedulablePods}) or could move off its node ({@link #workloadPods}) uses
     * a claim, so the cluster's claims and volumes need reading.
     */
    static boolean claimsVolumes(JsonNode list) {
        for (JsonNode item : list.path("items")) {
            if ((placeable(item) || isWorkload(item)) && !claimNames(JsonNodes.asText(item.path("metadata").path("name")),
                    item.path("spec")).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Whether a pod is one to place: pending, not bound to a node, marked unschedulable, and not a DaemonSet's. */
    private static boolean placeable(JsonNode item) {
        if (!"Pending".equals(JsonNodes.asText(item.path("status").path("phase")))
                || !JsonNodes.asText(item.path("spec").path("nodeName"), "").isEmpty()) {
            return false;
        }
        boolean unschedulable = false;
        for (JsonNode condition : item.path("status").path("conditions")) {
            unschedulable |= "PodScheduled".equals(JsonNodes.asText(condition.path("type")))
                    && "False".equals(JsonNodes.asText(condition.path("status")))
                    && "Unschedulable".equals(JsonNodes.asText(condition.path("reason")));
        }
        if (!unschedulable) {
            return false;
        }
        for (JsonNode owner : item.path("metadata").path("ownerReferences")) {
            if ("DaemonSet".equals(JsonNodes.asText(owner.path("kind")))) {
                return false;
            }
        }
        return true;
    }

    /**
     * A pod of {@code kubectl get pods -A -o json} as one to place: its requests and what it asks of a node, its
     * required node affinity together with that of each volume bound to its claims, or none when it pins named nodes,
     * its terms match no node (see {@link #nodeAsk}) or a volume of its no new node could take.
     */
    private static Optional<PendingPod> pod(JsonNode item, ClaimedVolumes volumes) {
        JsonNode spec = item.path("spec");
        Optional<NodeAsk> ask = nodeAsk(spec, true);
        if (ask.isEmpty()) {
            return Optional.empty();
        }
        String namespace = JsonNodes.asText(item.path("metadata").path("namespace"));
        String name = JsonNodes.asText(item.path("metadata").path("name"));
        List<List<List<Requirement>>> volumeTerms = volumes.termsOf(namespace, name, spec);
        if (volumeTerms.stream().anyMatch(List::isEmpty)) {
            return Optional.empty();
        }
        long[] requests = requests(spec);
        return Optional.of(new PendingPod(namespace, name, requests[0], requests[1], ask.get().nodeSelector(),
                ask.get().affinityTerms(), ask.get().tolerations(), podLabels(item), antiAffinity(item),
                zoneSpread(item), volumeTerms));
    }

    /**
     * A pod's topology spread constraints on {@code topology.kubernetes.io/zone} that the scheduler enforces
     * ({@code whenUnsatisfiable: DoNotSchedule}, the default), counting pods of its own namespace; those that only
     * prefer a spread ({@code ScheduleAnyway}), and those on another topology key, aren't modelled. One without a
     * label selector counts no pod.
     */
    private static List<ZoneSpread> zoneSpread(JsonNode item) {
        List<ZoneSpread> spreads = new ArrayList<>();
        String own = JsonNodes.asText(item.path("metadata").path("namespace"));
        for (JsonNode constraint : item.path("spec").path("topologySpreadConstraints")) {
            JsonNode selector = constraint.path("labelSelector");
            if (!ZONE_LABEL.equals(JsonNodes.asText(constraint.path("topologyKey")))
                    || !"DoNotSchedule".equals(JsonNodes.asText(constraint.path("whenUnsatisfiable"), "DoNotSchedule"))
                    || selector.isMissingNode() || selector.isNull()) {
                continue;
            }
            Map<String, String> matchLabels = new LinkedHashMap<>();
            selector.path("matchLabels").properties().forEach(e -> matchLabels.put(e.getKey(), JsonNodes.asText(e.getValue())));
            spreads.add(new ZoneSpread(new PodTerm(matchLabels, requirements(selector.path("matchExpressions")),
                    Set.of(own)), Math.max(1, JsonNodes.asInt(constraint.path("maxSkew"), 1))));
        }
        return List.copyOf(spreads);
    }

    /**
     * The workload pods bound to a node, as {@link #workloadPods} reads them, and whether one of them keeps the node:
     * annotated {@code karpenter.sh/do-not-disrupt: "true"}, or one no other node could take (it pins named nodes).
     */
    record NodeWorkload(List<PendingPod> pods, boolean kept) {
    }

    /**
     * The workload pods of {@code kubectl get pods -A -o json} bound to each node, the same ones
     * {@link #nodesWithWorkloads} counts: those that haven't finished and that aren't a DaemonSet's or a static pod's
     * mirror.
     */
    static Map<String, NodeWorkload> workloadPods(JsonNode list) {
        return workloadPods(list, ClaimedVolumes.NONE);
    }

    /**
     * As above; with what the pods' bound claims ask of a node ({@code volumes}), so a pod counts as fitting only on a
     * node its volumes could be attached to, and one with a volume no new node could take keeps its node.
     */
    static Map<String, NodeWorkload> workloadPods(JsonNode list, ClaimedVolumes volumes) {
        Map<String, List<PendingPod>> pods = new LinkedHashMap<>();
        Set<String> kept = new HashSet<>();
        for (JsonNode item : list.path("items")) {
            String node = JsonNodes.asText(item.path("spec").path("nodeName"), "");
            if (!isWorkload(item)) {
                continue;
            }
            List<PendingPod> onNode = pods.computeIfAbsent(node, k -> new ArrayList<>());
            Optional<PendingPod> pod = pod(item, volumes);
            pod.ifPresent(onNode::add);
            if (pod.isEmpty() || "true".equals(JsonNodes.asText(item.path("metadata").path("annotations").path(DO_NOT_DISRUPT)))) {
                kept.add(node);
            }
        }
        Map<String, NodeWorkload> byNode = new LinkedHashMap<>();
        pods.forEach((node, onNode) -> byNode.put(node, new NodeWorkload(List.copyOf(onNode), kept.contains(node))));
        return byNode;
    }

    /**
     * The pods the PodDisruptionBudgets of {@code kubectl get pdb -A -o json} allow no disruption of now
     * ({@code status.disruptionsAllowed} 0), each budget as the selector of its namespace's pods it covers; an empty
     * selector covers every pod of its namespace, one without a selector none.
     */
    static List<PodTerm> blockingDisruptionBudgets(JsonNode list) {
        List<PodTerm> terms = new ArrayList<>();
        for (JsonNode item : list.path("items")) {
            JsonNode selector = item.path("spec").path("selector");
            if (JsonNodes.asInt(item.path("status").path("disruptionsAllowed"), 1) > 0 || selector.isMissingNode()
                    || selector.isNull()) {
                continue;
            }
            Map<String, String> matchLabels = new LinkedHashMap<>();
            selector.path("matchLabels").properties().forEach(e -> matchLabels.put(e.getKey(), JsonNodes.asText(e.getValue())));
            terms.add(new PodTerm(matchLabels, requirements(selector.path("matchExpressions")),
                    Set.of(JsonNodes.asText(item.path("metadata").path("namespace")))));
        }
        return List.copyOf(terms);
    }

    /** The pods of {@code kubectl get pods -A -o json} bound to each node that haven't finished. */
    static Map<String, List<BoundPod>> boundPodsByNode(JsonNode list) {
        Map<String, List<BoundPod>> byNode = new LinkedHashMap<>();
        for (JsonNode item : list.path("items")) {
            String node = JsonNodes.asText(item.path("spec").path("nodeName"), "");
            String phase = JsonNodes.asText(item.path("status").path("phase"));
            if (node.isEmpty() || "Succeeded".equals(phase) || "Failed".equals(phase)) {
                continue;
            }
            byNode.computeIfAbsent(node, k -> new ArrayList<>()).add(new BoundPod(
                    JsonNodes.asText(item.path("metadata").path("namespace")), podLabels(item), antiAffinity(item)));
        }
        return byNode;
    }

    private static Map<String, String> podLabels(JsonNode item) {
        Map<String, String> labels = new LinkedHashMap<>();
        item.path("metadata").path("labels").properties().forEach(e -> labels.put(e.getKey(), JsonNodes.asText(e.getValue())));
        return labels;
    }

    /**
     * A pod's required anti-affinity terms on {@code kubernetes.io/hostname}, the ones a node's pods decide; those on
     * another topology key, a zone's say, aren't modelled. A term without a label selector matches no pod.
     */
    private static List<PodTerm> antiAffinity(JsonNode item) {
        List<PodTerm> terms = new ArrayList<>();
        String own = JsonNodes.asText(item.path("metadata").path("namespace"));
        for (JsonNode term : item.path("spec").path("affinity").path("podAntiAffinity")
                .path("requiredDuringSchedulingIgnoredDuringExecution")) {
            JsonNode selector = term.path("labelSelector");
            if (!HOSTNAME_LABEL.equals(JsonNodes.asText(term.path("topologyKey"))) || selector.isMissingNode()
                    || selector.isNull()) {
                continue;
            }
            Map<String, String> matchLabels = new LinkedHashMap<>();
            selector.path("matchLabels").properties().forEach(e -> matchLabels.put(e.getKey(), JsonNodes.asText(e.getValue())));
            Set<String> named = new HashSet<>();
            term.path("namespaces").forEach(n -> named.add(JsonNodes.asText(n)));
            if (named.isEmpty()) {
                named.add(own);
            }
            // A namespaceSelector, which Floci can't evaluate without the namespaces' labels, is read as all of them.
            Set<String> namespaces = term.has("namespaceSelector") ? null : Set.copyOf(named);
            terms.add(new PodTerm(matchLabels, requirements(selector.path("matchExpressions")), namespaces));
        }
        return List.copyOf(terms);
    }

    /**
     * The nodes of {@code kubectl get pods -A -o json} that run a workload: a pod bound to them that hasn't finished
     * and that isn't a DaemonSet's or a static pod's mirror, which Karpenter doesn't count either.
     */
    static Set<String> nodesWithWorkloads(JsonNode list) {
        Set<String> nodes = new HashSet<>();
        for (JsonNode item : list.path("items")) {
            if (isWorkload(item)) {
                nodes.add(JsonNodes.asText(item.path("spec").path("nodeName")));
            }
        }
        return nodes;
    }

    private static boolean isWorkload(JsonNode item) {
        String node = JsonNodes.asText(item.path("spec").path("nodeName"), "");
        String phase = JsonNodes.asText(item.path("status").path("phase"));
        if (node.isEmpty() || "Succeeded".equals(phase) || "Failed".equals(phase)) {
            return false;
        }
        for (JsonNode owner : item.path("metadata").path("ownerReferences")) {
            if ("DaemonSet".equals(JsonNodes.asText(owner.path("kind"))) || "Node".equals(JsonNodes.asText(owner.path("kind")))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The status of an object's condition {@code type} (a node's or a NodeClaim's {@code status.conditions}),
     * {@code Unknown} when it says none, or {@code null} when it has no such condition.
     */
    static String conditionStatus(JsonNode object, String type) {
        JsonNode condition = condition(object, type);
        return condition.isMissingNode() ? null : JsonNodes.asText(condition.path("status"), "Unknown");
    }

    /** An object's condition {@code type} of its {@code status.conditions}, a missing node when it has none. */
    static JsonNode condition(JsonNode object, String type) {
        for (JsonNode condition : object.path("status").path("conditions")) {
            if (type.equals(JsonNodes.asText(condition.path("type")))) {
                return condition;
            }
        }
        return MissingNode.getInstance();
    }

    /**
     * Adds a status condition to {@code conditions} with the fields Karpenter's conditions have, as a NodeClaim's and
     * a NodePool's {@code status.conditions} hold them.
     */
    static ObjectNode addCondition(ArrayNode conditions, String type, String status, String reason, String message,
                                   String lastTransitionTime) {
        ObjectNode condition = conditions.addObject();
        condition.put("type", type);
        condition.put("status", status);
        condition.put("reason", reason);
        condition.put("message", message);
        condition.put("lastTransitionTime", lastTransitionTime);
        return condition;
    }

    /** A NodePool's {@code spec.template.spec.nodeClassRef.name}, {@code default} when it names none. */
    static String nodeClassName(JsonNode pool) {
        return JsonNodes.asText(pool.path("spec").path("template").path("spec").path("nodeClassRef").path("name"),
                "default");
    }

    /**
     * The CPU (millicores) and memory (bytes) the pods of {@code kubectl get pods -A -o json} bound to each node
     * request, and how many they are, those that finished left out.
     */
    static Map<String, long[]> requestsByNode(JsonNode list) {
        Map<String, long[]> byNode = new LinkedHashMap<>();
        for (JsonNode item : list.path("items")) {
            String node = JsonNodes.asText(item.path("spec").path("nodeName"), "");
            String phase = JsonNodes.asText(item.path("status").path("phase"));
            if (node.isEmpty() || "Succeeded".equals(phase) || "Failed".equals(phase)) {
                continue;
            }
            long[] requests = requests(item.path("spec"));
            long[] total = byNode.computeIfAbsent(node, k -> new long[3]);
            total[0] += requests[0];
            total[1] += requests[1];
            total[2]++;
        }
        return byNode;
    }

    /**
     * A pod spec's CPU (millicores) and memory (bytes) requests as the scheduler counts them: its containers' and
     * sidecars' sum, or what its init containers need at once when that is larger, plus the pod's overhead.
     */
    private static long[] requests(JsonNode spec) {
        long[] total = new long[2];
        for (JsonNode container : spec.path("containers")) {
            JsonNode requests = container.path("resources").path("requests");
            total[0] += cpuMillis(JsonNodes.asText(requests.path("cpu"), ""));
            total[1] += bytes(JsonNodes.asText(requests.path("memory"), ""));
        }
        // Init containers run in order. A sidecar (restartPolicy Always) keeps running from its start, alongside the
        // init containers after it and the app's; any other one runs alone with the sidecars started before it.
        long[] sidecars = new long[2];
        long[] init = new long[2];
        for (JsonNode container : spec.path("initContainers")) {
            JsonNode requests = container.path("resources").path("requests");
            long cpu = cpuMillis(JsonNodes.asText(requests.path("cpu"), ""));
            long memory = bytes(JsonNodes.asText(requests.path("memory"), ""));
            boolean sidecar = "Always".equals(JsonNodes.asText(container.path("restartPolicy")));
            init[0] = Math.max(init[0], sidecars[0] + cpu);
            init[1] = Math.max(init[1], sidecars[1] + memory);
            if (sidecar) {
                sidecars[0] += cpu;
                sidecars[1] += memory;
            }
        }
        total[0] = Math.max(total[0] + sidecars[0], init[0]) + cpuMillis(JsonNodes.asText(spec.path("overhead").path("cpu"), ""));
        total[1] = Math.max(total[1] + sidecars[1], init[1]) + bytes(JsonNodes.asText(spec.path("overhead").path("memory"), ""));
        return total;
    }

    private static List<Requirement> requirements(JsonNode list) {
        List<Requirement> requirements = new ArrayList<>();
        for (JsonNode r : list) {
            List<String> values = new ArrayList<>();
            r.path("values").forEach(v -> values.add(JsonNodes.asText(v)));
            requirements.add(new Requirement(JsonNodes.asText(r.path("key")), JsonNodes.asText(r.path("operator")), List.copyOf(values)));
        }
        return List.copyOf(requirements);
    }

    /**
     * A CPU quantity in millicores: {@code 100m}, {@code 1}, {@code 0.5}, {@code 2e3}, {@code 1k}; rounded up, as
     * Kubernetes does; 0 for none or one Floci can't read.
     */
    static long cpuMillis(String quantity) {
        BigDecimal value = quantity(quantity);
        return value == null ? 0 : rounded(value.movePointRight(3));
    }

    /**
     * A memory quantity in bytes: {@code 64Mi}, {@code 1G}, {@code 128974848}, {@code 1e9}, {@code 1.5Gi}; rounded
     * up; 0 for none or one Floci can't read.
     */
    static long bytes(String quantity) {
        BigDecimal value = quantity(quantity);
        return value == null ? 0 : rounded(value);
    }

    /** A count given as a quantity, as a pool's {@code limits.nodes} may be: {@code 10}, {@code 1k}; rounded up. */
    static long count(String quantity) {
        BigDecimal value = quantity(quantity);
        return value == null ? 0 : rounded(value);
    }

    /**
     * A Kubernetes quantity in its base unit, with any of its suffixes: decimal ({@code n}, {@code u}, {@code m},
     * {@code k}, {@code M}, {@code G}, {@code T}, {@code P}, {@code E}), binary ({@code Ki} to {@code Ei}) or an
     * exponent; {@code null} for one Floci can't read.
     */
    static BigDecimal quantity(String quantity) {
        Matcher m = QUANTITY.matcher(quantity.trim());
        if (!m.matches()) {
            return null;
        }
        BigDecimal number = new BigDecimal(m.group(1));
        return switch (m.group(2)) {
            case "" -> number;
            case "n" -> number.movePointLeft(9);
            case "u" -> number.movePointLeft(6);
            case "m" -> number.movePointLeft(3);
            case "k" -> number.movePointRight(3);
            case "M" -> number.movePointRight(6);
            case "G" -> number.movePointRight(9);
            case "T" -> number.movePointRight(12);
            case "P" -> number.movePointRight(15);
            case "E" -> number.movePointRight(18);
            case "Ki" -> number.multiply(BigDecimal.valueOf(1L << 10));
            case "Mi" -> number.multiply(BigDecimal.valueOf(1L << 20));
            case "Gi" -> number.multiply(BigDecimal.valueOf(1L << 30));
            case "Ti" -> number.multiply(BigDecimal.valueOf(1L << 40));
            case "Pi" -> number.multiply(BigDecimal.valueOf(1L << 50));
            case "Ei" -> number.multiply(BigDecimal.valueOf(1L << 60));
            default -> null;
        };
    }

    /** Rounded up, as Kubernetes rounds a quantity, and held at {@code Long.MAX_VALUE}. */
    private static long rounded(BigDecimal value) {
        BigDecimal up = value.setScale(0, RoundingMode.CEILING);
        return up.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) >= 0 ? Long.MAX_VALUE : up.longValue();
    }

    /**
     * A Kubernetes duration such as {@code 30s}, {@code 5m} or {@code 1h30m}; null for {@code Never}.
     *
     * @throws IllegalArgumentException for a value it can't read, such as {@code 500ms}
     */
    static Duration duration(String value) {
        if ("Never".equals(value)) {
            return null;
        }
        try {
            return Duration.parse("PT" + value.toUpperCase(Locale.ROOT));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Not a Kubernetes duration: " + value, e);
        }
    }

    /** A pool's {@code consolidateAfter}, as {@link #duration} reads it; null for {@code Never}. */
    static Duration consolidateAfter(String value) {
        try {
            return duration(value);
        } catch (IllegalArgumentException expected) {
            // The NodePool schema refuses such a value (500ms, say, which duration doesn't read); one that got
            // through waits the 30 seconds of Auto Mode's built-in pools.
            return Duration.ofSeconds(30);
        }
    }
}
