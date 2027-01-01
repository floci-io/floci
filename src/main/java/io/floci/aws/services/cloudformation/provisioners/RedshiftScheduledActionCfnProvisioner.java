package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.model.ScheduledAction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::Redshift::ScheduledAction} through the Redshift scheduled action service, so the
 * sweep pauses, resumes, or resizes the cluster as it does for an action made by CreateScheduledAction. {@code Ref} is
 * the action's name, and {@code State} and {@code NextInvocations} are read as the resource is provisioned.
 * {@code ScheduledActionName} is create-only, so a new name makes a new action and the old one is deleted
 * once the update commits. Every other property updates in place through ModifyScheduledAction, which leaves
 * a member the template no longer sets as it was, as AWS's resource handler does. A rolled-back update puts
 * the prior action back.
 */
@ApplicationScoped
public class RedshiftScheduledActionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Redshift::ScheduledAction";
    private static final Set<String> CLUSTER_ONLY_PROPERTIES = Set.of("ClusterIdentifier");
    private static final Set<String> RESIZE_CLUSTER_PROPERTIES = Set.of(
            "ClusterIdentifier", "ClusterType", "NodeType", "NumberOfNodes", "Classic");
    static final String SNAPSHOT_ATTR = "__FlociRedshiftScheduledActionUpdateSnapshot";
    private static final int NEXT_INVOCATIONS = 5;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RedshiftScheduledActionService scheduledActions;

    @Inject
    public RedshiftScheduledActionCfnProvisioner(RedshiftScheduledActionService scheduledActions) {
        this.scheduledActions = scheduledActions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(TYPE, Set.of("NextInvocations"));
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        String name = ctx.resolveOptional(props, "ScheduledActionName");
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", "ScheduledActionName is required.", 400);
        }
        // Read before anything changes, so a template that cannot be read changes nothing.
        ScheduledAction request = new ScheduledAction();
        request.setScheduledActionName(name);
        request.setIamRole(ctx.resolveOptional(props, "IamRole"));
        request.setSchedule(ctx.resolveOptional(props, "Schedule"));
        request.setDescription(ctx.resolveOptional(props, "ScheduledActionDescription"));
        request.setStartTime(timestamp(props, "StartTime", ctx));
        request.setEndTime(timestamp(props, "EndTime", ctx));
        applyTargetAction(request, props, ctx);
        Boolean enable = ctx.resolveOptionalBoolean(props, "Enable");
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no action.
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        // The name is required, so none is ever generated: the change only says whether the update replaces.
        NamedChange change = ctx.changes(TYPE, props, name, resource.getLogicalId(), 0, false,
                UnaryOperator.identity(), stub);
        ScheduledAction action = ctx.isUpdate() && !stub && !change.replaces()
                ? modify(resource, request, enable)
                : create(request, enable);
        resource.setPhysicalId(action.getScheduledActionName());
        putAttributes(resource, action);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private ScheduledAction create(ScheduledAction request, Boolean enable) {
        if (enable != null) {
            request.setEnabled(enable);
        }
        return scheduledActions.createScheduledAction(request);
    }

    /** The action as it stands is snapshotted first, so a later resource's failure can put it back. */
    private ScheduledAction modify(StackResource resource, ScheduledAction request, Boolean enable) {
        // An action deleted outside the stack fails here with ScheduledActionNotFound, as on AWS.
        ScheduledAction prior = scheduledActions.describeScheduledActions(request.getScheduledActionName(),
                null, null, null, null, List.of(), List.of(), null, null).items().getFirst();
        resource.getAttributes().put(SNAPSHOT_ATTR, MAPPER.valueToTree(prior).toString());
        if (Objects.equals(request.getSchedule(), prior.getSchedule())) {
            // ModifyScheduledAction restarts the count for any schedule it is given, and a stack update
            // that leaves the schedule alone must not skip an invocation that came due since the last sweep.
            request.setSchedule(null);
        }
        return scheduledActions.modifyScheduledAction(request, enable);
    }

    /**
     * {@code TargetAction} is a union: its one member names the action, and that member's cluster the target.
     * Which actions are supported is the service's to say.
     */
    private static void applyTargetAction(ScheduledAction request, JsonNode props, ProvisionContext ctx) {
        JsonNode target = ctx.resolvedProperty(props, "TargetAction");
        if (target == null) {
            return;
        }
        if (!target.isObject() || target.size() != 1) {
            throw new AwsException("InvalidScheduledAction", "TargetAction must set exactly one member.", 400);
        }
        Map.Entry<String, JsonNode> member = target.properties().iterator().next();
        String type = member.getKey();
        JsonNode body = member.getValue();
        if (body == null || !body.isObject()) {
            throw new AwsException("ValidationError", "TargetAction." + type + " must be an object.", 400);
        }
        if (ScheduledAction.RESIZE_CLUSTER.equals(type)) {
            requireOnlyProperties(body, RESIZE_CLUSTER_PROPERTIES, "TargetAction.ResizeCluster");
        } else if (ScheduledAction.PAUSE_CLUSTER.equals(type) || ScheduledAction.RESUME_CLUSTER.equals(type)) {
            requireOnlyProperties(body, CLUSTER_ONLY_PROPERTIES, "TargetAction." + type);
        }
        String cluster = ctx.resolveOptional(body, "ClusterIdentifier");
        if (cluster == null || cluster.isBlank()) {
            throw new AwsException("ValidationError",
                    "TargetAction." + type + ".ClusterIdentifier is required.", 400);
        }
        request.setTargetActionType(type);
        request.setClusterIdentifier(cluster);
        if (ScheduledAction.RESIZE_CLUSTER.equals(type)) {
            request.setResizeClusterType(optionalNonBlank(ctx.resolveOptional(body, "ClusterType")));
            request.setResizeNodeType(optionalNonBlank(ctx.resolveOptional(body, "NodeType")));
            request.setResizeNumberOfNodes(ctx.resolveOptionalInt(body, "NumberOfNodes"));
            request.setResizeClassic(ctx.resolveOptionalBoolean(body, "Classic"));
        }
    }

    private static void requireOnlyProperties(JsonNode body, Set<String> allowed, String location) {
        for (String key : body.propertyNames()) {
            if (!allowed.contains(key)) {
                throw new AwsException("ValidationError",
                        "Unsupported property '" + key + "' in " + location + ".", 400);
            }
        }
    }

    private static String optionalNonBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** A timestamp as AWS's resource handler reads it, with {@code Instant.parse}; null when the property is absent. */
    private static Instant timestamp(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptionalWritten(props, name);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("ValidationError",
                    name + " must be an ISO 8601 UTC timestamp such as 2026-11-20T10:00:00Z.", 400);
        }
    }

    private void putAttributes(StackResource resource, ScheduledAction action) {
        ArrayNode invocations = MAPPER.createArrayNode();
        scheduledActions.upcomingInvocations(action, NEXT_INVOCATIONS)
                .forEach(invocation -> invocations.add(invocation.toString()));
        resource.getAttributes().put("State", action.isEnabled() ? "ACTIVE" : "DISABLED");
        resource.getAttributes().put("NextInvocations", invocations.toString());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Redshift scheduled action", physicalId,
                () -> scheduledActions.deleteScheduledAction(physicalId), "ScheduledActionNotFound");
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /** A replacement is undone through the cleanup record, and an in-place update from the snapshot taken before it. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        ScheduledAction restored = scheduledActions.restoreScheduledAction(
                MAPPER.convertValue(snapshot, ScheduledAction.class));
        putAttributes(resource, restored);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
