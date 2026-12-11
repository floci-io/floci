package io.floci.aws.services.emr;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The {@code aws.emr} events AWS sends to the default EventBridge bus as a cluster or a step changes
 * state, "EMR Cluster State Change" and "EMR Step Status Change": the detail of the Management Guide's
 * examples, with the severity and message its "Monitoring Amazon EMR events" tables give each state; and
 * as an instance group or fleet starts and ends a resize, "EMR Instance Group State Change" and "EMR
 * Instance Fleet State Change", with the fields of their EventBridge schemas, which the guide gives no
 * example of.
 * {@link EmrService} queues an event while it holds the cluster and publishes the queue once it does
 * not, so a rule's target that calls EMR never waits on the call that made the change, and events go
 * out in the order their changes were made.
 */
@ApplicationScoped
public class EmrEventPublisher {

    static final String SOURCE = "aws.emr";
    static final String CLUSTER_STATE_CHANGE = "EMR Cluster State Change";
    static final String STEP_STATUS_CHANGE = "EMR Step Status Change";
    static final String INSTANCE_GROUP_STATE_CHANGE = "EMR Instance Group State Change";
    static final String INSTANCE_FLEET_STATE_CHANGE = "EMR Instance Fleet State Change";
    // The guide's examples, and an event recorded from AWS, write times to the minute: "at 2016-12-16 21:00 UTC".
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);
    // The termination reasons the table reports as INFO; it reports every other one as CRITICAL.
    private static final Set<String> ROUTINE_TERMINATIONS = Set.of("USER_REQUEST", "ALL_STEPS_COMPLETED");

    /** One event, its detail written while the cluster was held. */
    public record Event(String detailType, String detail) {}

    /** A queued event, with the Region and account of the call that made the change. */
    private record Queued(Event event, String region, String accountId) {}

    private final EventBridgeService eventBridgeService;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;
    private final Queue<Queued> queued = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean publishing = new AtomicBoolean();

    @Inject
    public EmrEventPublisher(EventBridgeService eventBridgeService, ObjectMapper objectMapper,
                             RegionResolver regionResolver) {
        this.eventBridgeService = eventBridgeService;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    /**
     * {@code cluster} entering {@code state} at {@code at}: STARTING, WAITING, TERMINATED or
     * TERMINATED_WITH_ERRORS.
     */
    Event clusterStateChange(EmrCluster cluster, String state, Instant at) {
        boolean terminated = EmrClusterLifecycle.isTerminated(state);
        String code = cluster.getStateChangeReasonCode();
        // The examples' reason is a JSON string: {"code":""} for a WAITING cluster, and the reason's code
        // and message for a terminated one.
        ObjectNode reason = objectMapper.createObjectNode().put("code", terminated && code != null ? code : "");
        if (terminated && cluster.getStateChangeMessage() != null) {
            reason.put("message", cluster.getStateChangeMessage());
        }
        ObjectNode detail = objectMapper.createObjectNode();
        boolean routine = code != null && ROUTINE_TERMINATIONS.contains(code);
        detail.put("severity", terminated && !routine ? "CRITICAL" : "INFO");
        detail.put("stateChangeReason", reason.toString());
        detail.put("name", cluster.getName());
        detail.put("clusterId", cluster.getId());
        detail.put("state", state);
        detail.put("message", clusterMessage(cluster, state, at));
        return new Event(CLUSTER_STATE_CHANGE, detail.toString());
    }

    /**
     * {@code step} of {@code cluster} entering {@code state}: PENDING, RUNNING, COMPLETED, CANCELLED or
     * FAILED.
     */
    Event stepStatusChange(EmrCluster cluster, EmrStep step, String state) {
        return stepEvent(cluster, step, state, switch (state) {
            case "CANCELLED" -> "WARN";
            case "FAILED" -> "ERROR";
            default -> "INFO";
        }, stepMessage(cluster, step, state));
    }

    /**
     * {@code step} of {@code cluster} going CANCEL_PENDING, cancelled at {@code at}: WARN, as the guide's step events
     * table has it.
     */
    Event stepCancelPending(EmrCluster cluster, EmrStep step, Instant at) {
        return stepEvent(cluster, step, "CANCEL_PENDING", "WARN", "Step " + named(step) + " in Amazon EMR cluster "
                + named(cluster) + " was cancelled at " + time(at) + " and is pending cancellation.");
    }

    private Event stepEvent(EmrCluster cluster, EmrStep step, String state, String severity, String message) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("severity", severity);
        detail.put("actionOnFailure", step.getActionOnFailure());
        detail.put("stepId", step.getId());
        detail.put("name", step.getName());
        detail.put("clusterId", cluster.getId());
        detail.put("state", state);
        detail.put("message", message);
        return new Event(STEP_STATUS_CHANGE, detail.toString());
    }

    /**
     * {@code group} of {@code cluster} going RESIZING at {@code at}, from the instances it runs to those it asks for:
     * the guide's "From RUNNING to RESIZING" event, INFO.
     */
    Event instanceGroupResizing(EmrCluster cluster, EmrInstanceGroup group, Instant at) {
        return instanceGroupEvent(cluster, group, "A resize for instance group " + group.getId()
                + " in Amazon EMR cluster " + named(cluster) + " started at " + time(at)
                + ". It is resizing from an instance count of " + group.getRunningInstanceCount() + " to "
                + group.getRequestedInstanceCount() + ".");
    }

    /**
     * {@code group} of {@code cluster} RUNNING again at {@code at}, its resize done: the guide's "From RESIZING to
     * Running" event, INFO.
     */
    Event instanceGroupResized(EmrCluster cluster, EmrInstanceGroup group, Instant started, Instant at) {
        return instanceGroupEvent(cluster, group, "The resizing operation for instance group " + group.getId()
                + " in Amazon EMR cluster " + named(cluster) + " is complete. It now has an instance count of "
                + group.getRunningInstanceCount() + ". The resize started at " + time(started) + " and took "
                + Duration.between(started, at).toMinutes() + " minutes to complete.");
    }

    // The detail of an instance group event, in the group's state now, with the fields its schema gives.
    private Event instanceGroupEvent(EmrCluster cluster, EmrInstanceGroup group, String message) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("severity", "INFO");
        detail.put("clusterId", cluster.getId());
        detail.put("instanceGroupId", group.getId());
        detail.put("instanceGroupType", group.getInstanceGroupType());
        detail.put("instanceType", group.getInstanceType());
        detail.put("market", group.getMarket());
        if (group.getBidPrice() != null) {
            detail.put("bidPrice", group.getBidPrice());
        }
        detail.put("requestedInstanceCount", group.getRequestedInstanceCount());
        detail.put("runningInstanceCount", group.getRunningInstanceCount());
        detail.put("state", group.getState());
        detail.put("message", message);
        return new Event(INSTANCE_GROUP_STATE_CHANGE, detail.toString());
    }

    /**
     * {@code fleet} of {@code cluster} going RESIZING at {@code at}, from the capacity it has to its targets: the
     * guide's resize started event, INFO.
     */
    Event instanceFleetResizing(EmrCluster cluster, EmrInstanceFleet fleet, Instant at) {
        return instanceFleetEvent(cluster, fleet, "A resize for instance fleet " + fleet.getId()
                + " in Amazon EMR cluster " + named(cluster) + " started at " + time(at)
                + ". The instance fleet is resizing from an On-Demand capacity of "
                + fleet.getProvisionedOnDemandCapacity() + " to a target of " + fleet.getTargetOnDemandCapacity()
                + ", and from a Spot capacity of " + fleet.getProvisionedSpotCapacity() + " to a target of "
                + fleet.getTargetSpotCapacity() + ".");
    }

    /** {@code fleet} of {@code cluster} RUNNING again at {@code at}, its resize done: the guide's event, INFO. */
    Event instanceFleetResized(EmrCluster cluster, EmrInstanceFleet fleet, Instant started, Instant at) {
        return instanceFleetEvent(cluster, fleet, "The resizing operation for instance fleet " + fleet.getId()
                + " in Amazon EMR cluster " + named(cluster) + " is complete. The resize started at " + time(started)
                + " and took " + Duration.between(started, at).toMinutes() + " minutes. The instance fleet now has "
                + "On-Demand capacity of " + fleet.getProvisionedOnDemandCapacity() + " and Spot capacity of "
                + fleet.getProvisionedSpotCapacity() + ". Target On-Demand capacity was "
                + fleet.getTargetOnDemandCapacity() + " and target Spot capacity was " + fleet.getTargetSpotCapacity()
                + ".");
    }

    // The detail of an instance fleet event, in the fleet's state now, with the fields its schema gives.
    private Event instanceFleetEvent(EmrCluster cluster, EmrInstanceFleet fleet, String message) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("severity", "INFO");
        detail.put("clusterId", cluster.getId());
        detail.put("instanceFleetId", fleet.getId());
        detail.put("instanceFleetType", fleet.getInstanceFleetType());
        detail.put("targetOnDemandCapacity", fleet.getTargetOnDemandCapacity());
        detail.put("targetSpotCapacity", fleet.getTargetSpotCapacity());
        detail.put("provisionedOnDemandCapacity", fleet.getProvisionedOnDemandCapacity());
        detail.put("provisionedSpotCapacity", fleet.getProvisionedSpotCapacity());
        detail.put("state", fleet.getState());
        detail.put("message", message);
        return new Event(INSTANCE_FLEET_STATE_CHANGE, detail.toString());
    }

    /**
     * Queues {@code event} for {@code region}'s default bus in the calling account. {@link EmrService}
     * queues while it holds the cluster, so the queue keeps the order the changes were made in.
     */
    void queue(Event event, String region) {
        queued.add(new Queued(event, region, regionResolver.getAccountId()));
    }

    /**
     * Publishes the queued events in order, naming no resources, as the examples do; called once the
     * caller no longer holds the cluster. One call publishes at a time: a call made while an event is
     * delivered, such as a rule's target calling EMR back, on this thread or another, leaves its events
     * queued behind the rest and returns, and the call already publishing sends them after.
     */
    void publishQueued() {
        while (!queued.isEmpty() && publishing.compareAndSet(false, true)) {
            try {
                Queued next;
                while ((next = queued.poll()) != null) {
                    publish(next);
                }
            } finally {
                publishing.set(false);
            }
        }
    }

    private void publish(Queued queued) {
        // In the account and Region of the call that queued it, whichever call's thread publishes it.
        RequestScopes.runAs(queued.accountId(), queued.region(), () -> eventBridgeService.publishServiceEvent(
                SOURCE, queued.event().detailType(), queued.event().detail(), null, queued.region()));
    }

    private static String clusterMessage(EmrCluster cluster, String state, Instant at) {
        String named = named(cluster);
        return switch (state) {
            case "STARTING" -> "Amazon EMR cluster " + named + " was requested at " + time(at)
                    + " and is being created.";
            case "WAITING" -> cluster.getSteps().isEmpty()
                    ? "Amazon EMR cluster " + named + " was created at " + time(at) + " and is ready for use."
                    : "Amazon EMR cluster " + named + " finished running all pending steps at " + time(at) + ".";
            case "TERMINATED" -> "Amazon EMR Cluster " + named + " has terminated at " + time(at)
                    + " with a reason of " + cluster.getStateChangeReasonCode() + ".";
            case "TERMINATED_WITH_ERRORS" -> "Amazon EMR Cluster " + named + " has terminated with errors at "
                    + time(at) + " with a reason of " + cluster.getStateChangeReasonCode() + ".";
            default -> throw new IllegalArgumentException("No cluster event for state " + state);
        };
    }

    private static String stepMessage(EmrCluster cluster, EmrStep step, String state) {
        String stepNamed = named(step);
        String clusterNamed = named(cluster);
        return switch (state) {
            case "PENDING" -> "Step " + stepNamed + " was added to Amazon EMR cluster " + clusterNamed + " at "
                    + time(step.getCreationDateTime()) + " and is pending execution.";
            case "RUNNING" -> "Step " + stepNamed + " in Amazon EMR cluster " + clusterNamed + " started running at "
                    + time(step.getStartDateTime()) + ".";
            case "COMPLETED" -> "Step " + stepNamed + " in Amazon EMR cluster " + clusterNamed
                    + " completed execution at " + time(step.getEndDateTime()) + ". The step started running at "
                    + time(step.getStartDateTime())
                    + " and took " + Duration.between(step.getStartDateTime(), step.getEndDateTime()).toMinutes()
                    + " minutes to complete.";
            case "CANCELLED" -> "Cancellation request has succeeded for cluster step " + stepNamed
                    + " in Amazon EMR cluster " + clusterNamed + " at " + time(step.getEndDateTime())
                    + ", and the step is now cancelled.";
            case "FAILED" -> "Step " + stepNamed + " in Amazon EMR cluster " + clusterNamed + " failed at "
                    + time(step.getEndDateTime()) + ".";
            default -> throw new IllegalArgumentException("No step event for state " + state);
        };
    }

    // "StepID (StepName)", as the guide's tables write a step.
    private static String named(EmrStep step) {
        return step.getId() + " (" + step.getName() + ")";
    }

    // "ClusterId (ClusterName)", as the guide's tables write a cluster.
    private static String named(EmrCluster cluster) {
        return cluster.getId() + " (" + cluster.getName() + ")";
    }

    private static String time(Instant instant) {
        return TIME.format(instant);
    }
}
