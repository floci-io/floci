package io.floci.aws.services.emr;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * How managed scaling resizes a cluster's core and task nodes for its load, within its ManagedScalingPolicy's
 * ComputeLimits, as the Management Guide's "Using managed scaling in Amazon EMR" and "Understanding Amazon EMR node
 * allocation strategy and scenarios" have it. "If the cluster does not have any load, then Amazon EMR cancels the
 * addition of new instances from a previous evaluation and performs scale-down operations. If the cluster has a heavy
 * load, Amazon EMR cancels the removal of instances and performs scale-up operations."
 *
 * <p>Scaling up, "Amazon EMR scales core nodes until the core units reach the maximum allowed limit. All the remaining
 * capacity is added to task nodes", and "scales the cluster by using the On-Demand Instances until the On-Demand units
 * reach the maximum allowed limit. All the remaining capacity is added using Spot Instances"; and with the On-Demand
 * limit at 0, where "the core instance group must use the Spot purchasing option", "If there is no Spot Instance in the
 * task instance group, Amazon EMR managed scaling creates a task group using Spot Instances when needed". Scaling down,
 * "managed scaling removes task nodes and then removes core nodes until it achieves the desired scale-down target
 * capacity", and "never scales down the cluster below the minimum constraints". "Total requested units will always stay
 * at or below your policy's max compute."
 *
 * <p>Floci's readings, where the guide gives no rule: how many nodes the load wants is as many as the memory YARN's
 * pending containers ask for fills at the memory an active NodeManager has; nodes are added to the first group or fleet
 * the order above allows, and removed from the last first; a node of a fleet is one of its units, and in vCPUs counts
 * those of the fleet's first instance type, which Floci gives its instances; a cluster with an instance type whose
 * vCPUs are not known is not scaled in vCPUs; core nodes stay at the copies HDFS keeps under a maximum below them, as
 * EMR "will not allow clusters to scale core nodes below dfs.replication" and documents no error for such a policy; the
 * task group of Spot Instances a cluster of instance groups gets is created where nodes are to be added that no group
 * it has can take, has no name, and runs its core group's instance type, which the guide does not name; and the
 * UtilizationPerformanceIndex of an ADVANCED ScalingStrategy, for which the guide gives no formula, changes nothing.
 */
final class EmrManagedScaling {

    private static final String VCPU = "VCPU";

    private EmrManagedScaling() {
    }

    /**
     * A ManagedScalingPolicy's ComputeLimits: "If this parameter is not specified, it defaults to the value of
     * MaximumCapacityUnits", for the On-Demand limit and the maximum core nodes alike.
     */
    record Limits(String unitType, int minimum, int maximum, int maximumOnDemand, int maximumCore) {

        static Limits of(String policy) {
            JsonNode limits = EmrService.SNAPSHOT_MAPPER.readTree(policy).path("ComputeLimits");
            int maximum = JsonNodes.asInt(limits.path("MaximumCapacityUnits"), 0);
            return new Limits(JsonNodes.asText(limits.path("UnitType"), "Instances"),
                    JsonNodes.asInt(limits.path("MinimumCapacityUnits"), 0), maximum,
                    JsonNodes.asInt(limits.path("MaximumOnDemandCapacityUnits"), maximum),
                    JsonNodes.asInt(limits.path("MaximumCoreCapacityUnits"), maximum));
        }
    }

    /** What a cluster's load asks of managed scaling: whether it has any, and how many nodes it wants added. */
    record Demand(boolean load, int nodesWanted) {

        /**
         * From whether Floci has work of the cluster in hand, and what YARN has of it, null where no YARN is asked:
         * load where either has work, and where YARN's containers wait, as many nodes as the memory they ask for fills
         * at the memory an active NodeManager has, one where none is active, less those requested and not yet active
         * in YARN ({@code nodesStarting}), which will take some of it.
         */
        static Demand of(boolean working, ClusterStorage.YarnDemand yarn, int nodesStarting) {
            if (yarn == null) {
                return new Demand(working, 0);
            }
            boolean waiting = yarn.containersPending() > 0 || yarn.pendingMB() > 0;
            boolean load = working || waiting || yarn.appsPending() + yarn.appsRunning() > 0;
            if (!waiting) {
                return new Demand(load, 0);
            }
            long perNode = yarn.activeNodes() > 0 ? yarn.totalMB() / yarn.activeNodes() : 0;
            long nodes = perNode > 0 ? Math.max(1, Math.ceilDiv(yarn.pendingMB(), perNode)) : 1;
            return new Demand(load, (int) Math.min(Integer.MAX_VALUE, Math.max(0, nodes - nodesStarting)));
        }
    }

    /**
     * Resizes the cluster's core and task instance groups, or fleets, in place, as managed scaling would for its
     * {@code demand} within {@code limits}: brought within the limits first, whatever the load; then nodes added where
     * the load wants them, removed down to the minimum where there is none, and kept where it has load and wants none;
     * then brought up to the minimum. Core nodes are never fewer than {@code coreFloor}: "Amazon EMR will not allow
     * clusters to scale core nodes below dfs.replication". With an On-Demand limit of 0, a cluster of instance groups
     * whose core group is of Spot Instances and with no task group of them gets one where nodes are added to it, which
     * {@code addGroup} adds to the cluster, as AddInstanceGroups would. True where it changed.
     */
    static boolean resize(EmrCluster cluster, Limits limits, Demand demand, Function<String, Optional<Integer>> vcpus,
                          int coreFloor, Consumer<EmrInstanceGroup> addGroup) {
        List<Slot> slots = slots(cluster, VCPU.equals(limits.unitType()), vcpus, limits.maximumOnDemand() == 0);
        if (slots.isEmpty()) {
            return false;
        }
        Capacity capacity = new Capacity(slots, limits, coreFloor);
        capacity.removeOver(Slot::core, Capacity::core, limits.maximumCore());
        capacity.removeOver(Slot::onDemand, Capacity::onDemand, limits.maximumOnDemand());
        capacity.removeOver(slot -> true, Capacity::total, limits.maximum());
        if (demand.nodesWanted() > 0) {
            capacity.add(demand.nodesWanted(), Long.MAX_VALUE);
        } else if (!demand.load()) {
            capacity.removeDownTo(limits.minimum());
        }
        capacity.add(Long.MAX_VALUE, limits.minimum());
        boolean changed = false;
        for (Slot slot : slots) {
            if (slot.apply()) {
                changed = true;
                if (slot.created) {
                    addGroup.accept(slot.group);
                }
            }
        }
        return changed;
    }

    // The capacity the cluster can scale, in the order nodes are added: core before task, and of each, On-Demand
    // before Spot, in the order the cluster lists them, and last, where it is to have Spot Instances only, a task group
    // of them to create for a cluster of instance groups that has none; none where an instance type's vCPUs are needed
    // and not known.
    private static List<Slot> slots(EmrCluster cluster, boolean inVcpus, Function<String, Optional<Integer>> vcpus,
                                    boolean spotOnly) {
        List<Slot> slots = new ArrayList<>();
        if ("INSTANCE_FLEET".equals(cluster.getInstanceCollectionType())) {
            for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
                boolean core = "CORE".equals(fleet.getInstanceFleetType());
                if ((core || "TASK".equals(fleet.getInstanceFleetType()))
                        && !EmrClusterMetrics.ended(fleet.getState())) {
                    List<String> types = fleet.getInstanceTypes();
                    Integer each = unitsEach(inVcpus, types == null || types.isEmpty() ? null : types.getFirst(),
                            vcpus);
                    if (each == null) {
                        return List.of();
                    }
                    slots.add(new Slot(core, true, each, null, fleet));
                    slots.add(new Slot(core, false, each, null, fleet));
                }
            }
        } else {
            for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
                boolean core = "CORE".equals(group.getInstanceGroupType());
                if ((core || "TASK".equals(group.getInstanceGroupType()))
                        && !EmrClusterMetrics.ended(group.getState())) {
                    Integer each = unitsEach(inVcpus, group.getInstanceType(), vcpus);
                    if (each == null) {
                        return List.of();
                    }
                    slots.add(new Slot(core, !"SPOT".equals(group.getMarket()), each, group, null));
                }
            }
            Slot spotTasks = spotOnly ? spotTaskGroup(slots) : null;
            if (spotTasks != null) {
                slots.add(spotTasks);
            }
        }
        slots.sort(Comparator.comparing((Slot slot) -> !slot.core()).thenComparing(slot -> !slot.onDemand()));
        return slots;
    }

    // A task group of Spot Instances to create, with no nodes yet, of the instance type of the first core group and
    // counting its units, where that group is of Spot Instances, as "To enable this scenario in a cluster composed of
    // instance groups, the core instance group must use the Spot purchasing option", and no task group is; null
    // otherwise.
    private static Slot spotTaskGroup(List<Slot> slots) {
        Slot core = null;
        for (Slot slot : slots) {
            if (!slot.core && !slot.onDemand) {
                return null;
            }
            if (slot.core && core == null) {
                core = slot;
            }
        }
        if (core == null || core.onDemand) {
            return null;
        }
        EmrInstanceGroup group = new EmrInstanceGroup();
        group.setInstanceGroupType("TASK");
        group.setMarket("SPOT");
        group.setInstanceType(core.group.getInstanceType());
        group.setRequestedInstanceCount(0);
        Slot slot = new Slot(false, false, core.unitsEach, group, null);
        slot.created = true;
        return slot;
    }

    // The units a node of that instance type counts: one, or in vCPUs its type's, null where those are not known.
    private static Integer unitsEach(boolean inVcpus, String instanceType,
                                     Function<String, Optional<Integer>> vcpus) {
        if (!inVcpus) {
            return 1;
        }
        return instanceType == null ? null : vcpus.apply(instanceType).filter(count -> count > 0).orElse(null);
    }

    // The units of the cluster's slots, which nodes are added to and removed from within the limits. Each slot takes
    // or gives up as many nodes at once as the limits allow: adding never makes room, and removing never makes more go,
    // so a slot that takes no more, or gives up no more, stays so, and taking them one at a time comes to the same.
    private record Capacity(List<Slot> slots, Limits limits, int coreFloor) {

        long total() {
            return units(slot -> true);
        }

        long core() {
            return units(Slot::core);
        }

        long onDemand() {
            return units(Slot::onDemand);
        }

        private long units(Predicate<Slot> which) {
            return slots.stream().filter(which).mapToLong(slot -> (long) slot.nodes * slot.unitsEach()).sum();
        }

        // Up to that many nodes more, of the first slots they fit, until the units reach {@code until}: within the
        // maximum, the maximum core units for core nodes, and the On-Demand limit for On-Demand ones.
        void add(long nodes, long until) {
            long added = 0;
            for (Slot slot : slots) {
                long each = slot.unitsEach();
                long room = Math.min((limits.maximum() - total()) / each, Integer.MAX_VALUE - slot.nodes);
                if (slot.core()) {
                    room = Math.min(room, (limits.maximumCore() - core()) / each);
                }
                if (slot.onDemand()) {
                    room = Math.min(room, (limits.maximumOnDemand() - onDemand()) / each);
                }
                long taken = Math.max(0, Math.min(Math.min(room, Math.ceilDiv(until - total(), each)), nodes - added));
                slot.nodes += (int) taken;
                added += taken;
            }
        }

        // Nodes fewer, of the last slots {@code which} takes first, until what {@code units} counts is no more than
        // {@code limit}, or none may go.
        void removeOver(Predicate<Slot> which, ToLongFunction<Capacity> units, long limit) {
            for (int i = slots.size() - 1; i >= 0; i--) {
                Slot slot = slots.get(i);
                long over = units.applyAsLong(this) - limit;
                if (over > 0 && which.test(slot)) {
                    slot.nodes -= (int) Math.min(Math.ceilDiv(over, slot.unitsEach()), mayGo(slot));
                }
            }
        }

        // Nodes fewer, of the last slots first, as long as the units stay at least {@code minimum}.
        void removeDownTo(long minimum) {
            for (int i = slots.size() - 1; i >= 0; i--) {
                Slot slot = slots.get(i);
                long fewer = Math.min((total() - minimum) / slot.unitsEach(), mayGo(slot));
                slot.nodes -= (int) Math.max(0, fewer);
            }
        }

        // How many of the slot's nodes may go: all of a task slot's, and of a core one's as many as leave the core
        // nodes at the floor.
        private long mayGo(Slot slot) {
            if (!slot.core()) {
                return slot.nodes;
            }
            long coreNodes = slots.stream().filter(Slot::core).mapToLong(each -> each.nodes).sum();
            return Math.max(0, Math.min(slot.nodes, coreNodes - coreFloor));
        }
    }

    // An instance group's nodes, or a fleet's On-Demand or Spot units, each node of it worth unitsEach units.
    private static final class Slot {

        private final boolean core;
        private final boolean onDemand;
        private final int unitsEach;
        private final EmrInstanceGroup group;
        private final EmrInstanceFleet fleet;
        private final int before;
        private int nodes;
        // Whether its group is one to create, which the cluster gets where nodes are added to it.
        private boolean created;

        Slot(boolean core, boolean onDemand, int unitsEach, EmrInstanceGroup group, EmrInstanceFleet fleet) {
            this.core = core;
            this.onDemand = onDemand;
            this.unitsEach = unitsEach;
            this.group = group;
            this.fleet = fleet;
            this.before = group != null ? group.getRequestedInstanceCount()
                    : onDemand ? fleet.getTargetOnDemandCapacity() : fleet.getTargetSpotCapacity();
            this.nodes = before;
        }

        boolean core() {
            return core;
        }

        boolean onDemand() {
            return onDemand;
        }

        int unitsEach() {
            return unitsEach;
        }

        // Its nodes requested, and running, as a resize by ModifyInstanceGroups or ModifyInstanceFleet sets them;
        // true where they changed.
        boolean apply() {
            if (nodes == before) {
                return false;
            }
            if (group != null) {
                group.setRequestedInstanceCount(nodes);
                group.setRunningInstanceCount(nodes);
            } else if (onDemand) {
                fleet.setTargetOnDemandCapacity(nodes);
                fleet.setProvisionedOnDemandCapacity(nodes);
            } else {
                fleet.setTargetSpotCapacity(nodes);
                fleet.setProvisionedSpotCapacity(nodes);
            }
            return true;
        }
    }
}
