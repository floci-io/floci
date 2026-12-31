package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.scheduler.EcsTargetShape;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.scheduler.model.AwsVpcConfiguration;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions schedules through the same Scheduler service used by its REST API.
 * The CloudFormation engine decides replacement from the create-only {@code Name} property.
 * An in-place change to {@code GroupName} moves the schedule and keeps its name as {@code Ref}.
 */
@ApplicationScoped
public class SchedulerScheduleCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Scheduler::Schedule";
    private static final Logger LOG = Logger.getLogger(SchedulerScheduleCfnProvisioner.class);
    private static final String GROUP_ATTR = "FlociSchedulerGroupName";
    private static final String NAME_REPLACEMENT_ATTR = "__FlociSchedulerNameReplacement";
    private static final String SNAPSHOT_ATTR = "__FlociSchedulerUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
            .build();

    private final SchedulerService schedulerService;

    @Inject
    public SchedulerScheduleCfnProvisioner(SchedulerService schedulerService) {
        this.schedulerService = schedulerService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        readCleanup(resource);
        if (ctx.isUpdate()) {
            // The rollbackUpdate calls below restore a snapshot; only ContinueUpdateRollback retries
            // the delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(resource);
        }
        if (ctx.isUpdate() && resource.getAttributes().containsKey(SNAPSHOT_ATTR)) {
            try {
                rollbackUpdate(resource);
                ctx = ctx.withPriorPhysicalId(resource.getPhysicalId());
                resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
                resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
            } catch (RuntimeException failure) {
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, failure.getMessage());
                throw new IllegalStateException("Could not finish the previous schedule update rollback", failure);
            }
        }
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());
        String explicitName = optional(props, "Name", ctx);
        if (explicitName != null && explicitName.isBlank()) {
            throw validation("Name must not be blank");
        }
        boolean priorIsStub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        NamedChange change = ctx.changes(TYPE, props, explicitName, resource.getLogicalId(),
                64, false, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        String explicitGroup = optional(props, "GroupName", ctx);
        if (explicitGroup != null && explicitGroup.isBlank()) {
            throw validation("GroupName must not be blank");
        }
        String group = explicitGroup == null ? "default" : explicitGroup;
        ScheduleRequest request = request(props, name, group, ctx);
        String priorGroup = attributesBefore.getOrDefault(GROUP_ATTR, "default");
        boolean inPlace = ctx.isUpdate() && !change.replaces() && !priorIsStub;
        boolean sameAddress = inPlace && priorGroup.equals(group);
        boolean groupMove = inPlace && !sameAddress;

        Schedule schedule;
        ObjectNode moveSnapshot = null;
        if (sameAddress) {
            Schedule current = schedulerService.getSchedule(name, group, ctx.region());
            snapshot(resource, current, ctx.region(), null, null);
            try {
                schedule = schedulerService.updateSchedule(request, ctx.region());
            } catch (RuntimeException failure) {
                restoreAfterFailure(resource, failure);
                throw failure;
            }
        } else if (groupMove) {
            Schedule current = schedulerService.getSchedule(name, priorGroup, ctx.region());
            moveSnapshot = snapshot(resource, current, ctx.region(), name, group);
            ScheduleRequest paused = requestFrom(current);
            paused.setState("DISABLED");
            try {
                // Keep a moving schedule from firing at both addresses while the stack update
                // waits for its other resources. The original is restored if creation fails.
                schedulerService.updateSchedule(paused, ctx.region());
                schedule = schedulerService.createSchedule(request, ctx.region());
            } catch (RuntimeException failure) {
                restoreAfterFailure(resource, failure);
                throw failure;
            }
        } else {
            schedule = schedulerService.createSchedule(request, ctx.region());
        }
        if (!sameAddress) {
            retireDisplaced(resource, address(schedule.getGroupName(), schedule.getName()));
        }
        resource.setPhysicalId(schedule.getName());
        resource.getAttributes().put("Arn", schedule.getArn());
        resource.getAttributes().put(GROUP_ATTR, schedule.getGroupName());
        resource.getAttributes().put(NAME_REPLACEMENT_ATTR, Boolean.toString(change.replaces()));

        // Ref is the name, but deletion needs both name and group. The cleanup helper's private
        // identity includes the group so a group move with an unchanged Ref is still tracked.
        String priorIdentity = null;
        if (ctx.isUpdate()) {
            priorIdentity = priorIsStub
                    ? ctx.priorPhysicalId() : address(priorGroup, ctx.priorPhysicalId());
        }
        ProvisionContext cleanupContext = ctx.withPriorPhysicalId(priorIdentity);
        ReplacementCleanup.record(cleanupResource(resource), cleanupContext, attributesBefore,
                change.replaces() || groupMove);
        if (moveSnapshot != null) {
            moveSnapshot.put("destinationCreated", true);
            resource.getAttributes().put(SNAPSHOT_ATTR, moveSnapshot.toString());
        }
    }

    private static ObjectNode snapshot(StackResource resource, Schedule current, String region,
                                       String destinationName, String destinationGroup) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("request", MAPPER.valueToTree(requestFrom(current)));
        if (destinationName != null) {
            snapshot.put("destinationName", destinationName);
            snapshot.put("destinationGroup", destinationGroup);
            snapshot.put("destinationCreated", false);
        }
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        return snapshot;
    }

    private static ScheduleRequest request(JsonNode props, String name, String group, ProvisionContext ctx) {
        ScheduleRequest request = new ScheduleRequest();
        request.setName(name);
        request.setGroupName(group);
        String expression = optional(props, "ScheduleExpression", ctx);
        if (expression == null || expression.isBlank()) {
            throw validation("requires ScheduleExpression");
        }
        request.setScheduleExpression(expression);
        request.setFlexibleTimeWindow(requiredObject(props, "FlexibleTimeWindow", FlexibleTimeWindow.class, ctx,
                UnaryOperator.identity()));
        request.setTarget(requiredObject(props, "Target", Target.class, ctx,
                target -> EcsTargetShape.toApi(target, Set.of("Base", "Weight"))));
        request.setDescription(optional(props, "Description", ctx));
        request.setScheduleExpressionTimezone(optional(props, "ScheduleExpressionTimezone", ctx));
        String state = optional(props, "State", ctx);
        if (state != null && !Set.of("ENABLED", "DISABLED").contains(state)) {
            throw validation("State must be ENABLED or DISABLED");
        }
        request.setState(state);
        request.setKmsKeyArn(optional(props, "KmsKeyArn", ctx));
        request.setStartDate(date(props, "StartDate", ctx));
        request.setEndDate(date(props, "EndDate", ctx));
        return request;
    }

    private static <T> T requiredObject(JsonNode props, String property, Class<T> type, ProvisionContext ctx,
                                        UnaryOperator<JsonNode> toApi) {
        JsonNode resolved = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get(property));
        if (resolved == null || !resolved.isObject()) {
            throw validation("requires an object for " + property);
        }
        try {
            return MAPPER.treeToValue(toApi.apply(resolved), type);
        } catch (JacksonException e) {
            throw validation("has invalid or unsupported " + property + " properties: " + e.getOriginalMessage());
        }
    }

    private static String optional(JsonNode props, String property, ProvisionContext ctx) {
        JsonNode resolved = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get(property));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        if (!resolved.isValueNode()) {
            throw validation("requires a scalar for " + property);
        }
        return JsonNodes.asText(resolved);
    }

    private static Instant date(JsonNode props, String property, ProvisionContext ctx) {
        String value = optional(props, property, ctx);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw validation(property + " must be a UTC date-time");
        }
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationError", TYPE + " " + message, 400);
    }

    private static ScheduleRequest requestFrom(Schedule schedule) {
        ScheduleRequest request = new ScheduleRequest();
        request.setName(schedule.getName());
        request.setGroupName(schedule.getGroupName());
        request.setScheduleExpression(schedule.getScheduleExpression());
        request.setScheduleExpressionTimezone(schedule.getScheduleExpressionTimezone());
        request.setFlexibleTimeWindow(schedule.getFlexibleTimeWindow());
        request.setTarget(MAPPER.convertValue(schedule.getTarget(), Target.class));
        request.setDescription(schedule.getDescription());
        request.setState(schedule.getState());
        request.setActionAfterCompletion(schedule.getActionAfterCompletion());
        request.setKmsKeyArn(schedule.getKmsKeyArn());
        request.setStartDate(schedule.getStartDate());
        request.setEndDate(schedule.getEndDate());
        return withoutLegacyForms(request);
    }

    /**
     * Earlier versions stored missing security groups as an empty list, took a blank timezone as UTC and kept the
     * template's names in the lists of an ECS target.
     */
    private static ScheduleRequest withoutLegacyForms(ScheduleRequest request) {
        String timezone = request.getScheduleExpressionTimezone();
        if (timezone != null && timezone.isBlank()) {
            request.setScheduleExpressionTimezone(null);
        }
        EcsParameters ecs = request.getTarget() == null ? null : request.getTarget().getEcsParameters();
        if (ecs == null) {
            return request;
        }
        ecs.setCapacityProviderStrategy(EcsTargetShape.toApi(ecs.getCapacityProviderStrategy()));
        ecs.setPlacementConstraints(EcsTargetShape.toApi(ecs.getPlacementConstraints()));
        ecs.setPlacementStrategy(EcsTargetShape.toApi(ecs.getPlacementStrategy()));
        if (ecs.getNetworkConfiguration() != null) {
            AwsVpcConfiguration vpc = ecs.getNetworkConfiguration().getAwsvpcConfiguration();
            if (vpc != null && vpc.getSecurityGroups() != null && vpc.getSecurityGroups().isEmpty()) {
                vpc.setSecurityGroups(null);
            }
        }
        return request;
    }

    private void restoreAfterFailure(StackResource resource, RuntimeException failure) {
        try {
            rollbackUpdate(resource);
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
        } catch (RuntimeException restoreFailure) {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, restoreFailure.getMessage());
            if (restoreFailure != failure) {
                failure.addSuppressed(restoreFailure);
            }
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        readCleanup(resource);
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            deleteAddress(address(resource.getAttributes().getOrDefault(GROUP_ATTR, "default"),
                    resource.getPhysicalId()), region);
        }
        UpdateCleanupResult result = ReplacementCleanup.complete(cleanupResource(resource),
                (type, id, cleanupRegion) -> deleteAddress(id, cleanupRegion));
        if (result.applicable() && !result.complete()) {
            throw new IllegalStateException(result.failureReason());
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void deleteAddress(String physicalId, String region) {
        validateAddress(physicalId);
        int separator = physicalId.indexOf('/');
        String group = physicalId.substring(0, separator);
        String name = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("Scheduler schedule", physicalId,
                () -> schedulerService.deleteSchedule(name, group, region), "ResourceNotFoundException");
    }

    private static String address(String group, String name) {
        return group + "/" + name;
    }

    private static StackResource cleanupResource(StackResource resource) {
        StackResource cleanup = new StackResource();
        cleanup.setLogicalId(resource.getLogicalId());
        cleanup.setResourceType(resource.getResourceType());
        cleanup.setPhysicalId(address(resource.getAttributes().getOrDefault(GROUP_ATTR, "default"),
                resource.getPhysicalId()));
        cleanup.setAttributes(resource.getAttributes());
        // GroupName is mutable on CloudFormation. Retain applies to a name replacement only,
        // otherwise a group move would leave the old schedule firing indefinitely.
        if (Boolean.parseBoolean(resource.getAttributes().get(NAME_REPLACEMENT_ATTR))) {
            cleanup.setUpdateReplacePolicy(resource.getUpdateReplacePolicy());
        }
        return cleanup;
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        readCleanup(resource);
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        readCleanup(resource);
        return ReplacementCleanup.cleanupPhysicalId(cleanupResource(resource));
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        readCleanup(resource);
        if ("UPDATE_FAILED".equals(resource.getStatus()) && retainsFailedUpdateState(resource)) {
            throw new IllegalStateException("Schedule rollback is still pending; its original configuration "
                    + "cannot be discarded by another resource's update cleanup");
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        UpdateCleanupResult result = ReplacementCleanup.complete(cleanupResource(resource),
                (type, id, region) -> deleteAddress(id, region));
        if (!result.applicable() || result.complete()) {
            resource.getAttributes().remove(NAME_REPLACEMENT_ATTR);
        }
        return result;
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        readCleanup(resource);
        UpdateCleanupResult result = ReplacementCleanup.complete(cleanupResource(resource),
                (type, id, region) -> deleteAddress(id, region));
        return result;
    }

    @Override
    public void clearDeleteCleanup(StackResource resource) {
        readCleanup(resource);
        ReplacementCleanup.clear(resource);
        if (!ReplacementCleanup.hasReplacement(resource)) {
            resource.getAttributes().remove(NAME_REPLACEMENT_ATTR);
        }
    }

    @Override
    public void clearUpdate(StackResource resource) {
        readCleanup(resource);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(NAME_REPLACEMENT_ATTR);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        readCleanup(previous);
        ObjectNode source = readCleanup(attempted);
        if (source != null) {
            String currentAddress = cleanupResource(previous).getPhysicalId();
            for (JsonNode entry : source.path("displaced")) {
                String physicalId = JsonNodes.asText(entry.path("physicalId"));
                if (physicalId.equals(currentAddress)) {
                    continue;
                }
                // The attempted update can recreate an address whose earlier cleanup was exhausted.
                // Preserve that attempt's current retry record when the engine restores the old resource.
                retireDisplaced(previous, physicalId);
            }
        }
        ReplacementCleanup.mergeDisplaced(cleanupResource(previous), cleanupResource(attempted));
    }

    private static ObjectNode readCleanup(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
        if (raw == null) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (!node.isObject() || (node.has("displaced") && !node.path("displaced").isArray())) {
                throw new IllegalStateException("Invalid schedule replacement cleanup");
            }
            String legacyStubAddress = null;
            String legacyStubId = null;
            if (node.has("priorPhysicalId") != node.has("priorAttributes")) {
                throw new IllegalStateException("Invalid schedule replacement cleanup");
            }
            if (node.has("priorPhysicalId")) {
                JsonNode priorId = node.path("priorPhysicalId");
                JsonNode priorAttributes = node.path("priorAttributes");
                if (!priorId.isString() || !priorAttributes.isObject()) {
                    throw new IllegalStateException("Invalid schedule replacement cleanup");
                }
                Map<String, String> priorValues = new HashMap<>();
                priorAttributes.properties().iterator().forEachRemaining(entry -> {
                    if (entry.getKey().startsWith("__Floci") || !entry.getValue().isString()) {
                        throw new IllegalStateException("Invalid schedule replacement cleanup");
                    }
                    priorValues.put(entry.getKey(), entry.getValue().stringValue(null));
                });
                boolean ownStubArn = resource.getLogicalId().equals(
                        CfnResourceDispatcher.stubLogicalId(priorValues.get("Arn")));
                boolean priorStub = ownStubArn && CfnResourceDispatcher.isStub(priorId.stringValue(null), priorValues);
                if (!priorStub && priorId.stringValue(null).startsWith("default/")) {
                    String candidate = priorId.stringValue(null).substring("default/".length());
                    if (ownStubArn && CfnResourceDispatcher.isStub(candidate, priorValues)) {
                        legacyStubAddress = priorId.stringValue(null);
                        legacyStubId = candidate;
                        priorStub = true;
                    }
                }
                if (!priorStub) {
                    if (!isValidAddress(priorId.stringValue(null))) {
                        throw new IllegalStateException("Invalid schedule replacement cleanup");
                    }
                    String priorGroup = priorId.stringValue(null).substring(0, priorId.stringValue(null).indexOf('/'));
                    JsonNode recordedGroup = priorAttributes.path(GROUP_ATTR);
                    if (recordedGroup.isMissingNode() ? !"default".equals(priorGroup)
                            : !recordedGroup.isString() || !priorGroup.equals(recordedGroup.stringValue(null))) {
                        throw new IllegalStateException("Invalid schedule replacement cleanup");
                    }
                }
            }
            for (JsonNode entry : node.path("displaced")) {
                JsonNode id = entry.path("physicalId");
                JsonNode type = entry.path("resourceType");
                JsonNode region = entry.path("region");
                JsonNode retainable = entry.path("retainable");
                JsonNode attempts = entry.path("cleanupAttempts");
                JsonNode failure = entry.path("cleanupFailureReason");
                boolean legacyStubEntry = id.isString() && id.stringValue(null).equals(legacyStubAddress);
                if (!entry.isObject() || !id.isString()
                        || (!legacyStubEntry && !isValidAddress(id.stringValue(null)))
                        || (!type.isMissingNode() && (!type.isString() || !TYPE.equals(type.stringValue(null))))
                        || (!region.isMissingNode() && !region.isNull() && !region.isString())
                        || (!retainable.isMissingNode() && !retainable.isBoolean())
                        || (!attempts.isMissingNode() && (!attempts.isIntegralNumber()
                        || !JsonNodes.canConvertToInt(attempts) || JsonNodes.intValue(attempts) < 0))
                        || (!failure.isMissingNode() && !failure.isNull() && !failure.isString())) {
                    throw new IllegalStateException("Invalid schedule replacement cleanup");
                }
            }
            if (legacyStubAddress != null) {
                ((ObjectNode) node).put("priorPhysicalId", legacyStubId);
                ArrayNode remaining = MAPPER.createArrayNode();
                for (JsonNode entry : node.path("displaced")) {
                    if (!legacyStubAddress.equals(JsonNodes.asText(entry.path("physicalId")))) {
                        remaining.add(entry);
                    }
                }
                ((ObjectNode) node).set("displaced", remaining);
                resource.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, node.toString());
            }
            return (ObjectNode) node;
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read schedule replacement cleanup", e);
        }
    }

    private static void validateAddress(String physicalId) {
        if (!isValidAddress(physicalId)) {
            throw new IllegalStateException("Invalid schedule address");
        }
    }

    private static boolean isValidAddress(String physicalId) {
        if (physicalId == null) {
            return false;
        }
        int separator = physicalId.indexOf('/');
        return separator > 0
                && SchedulerService.isValidName(physicalId.substring(0, separator))
                && SchedulerService.isValidName(physicalId.substring(separator + 1));
    }

    private static void retireDisplaced(StackResource resource, String physicalId) {
        ObjectNode cleanup = readCleanup(resource);
        if (cleanup == null) {
            return;
        }
        ArrayNode remaining = MAPPER.createArrayNode();
        for (JsonNode entry : cleanup.path("displaced")) {
            if (!physicalId.equals(JsonNodes.asText(entry.path("physicalId")))) {
                remaining.add(entry);
            }
        }
        cleanup.set("displaced", remaining);
        if (remaining.isEmpty() && !cleanup.has("priorPhysicalId")) {
            resource.getAttributes().remove(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
        } else {
            resource.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, cleanup.toString());
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        readCleanup(resource);
        JsonNode snapshot = readSnapshot(resource);
        if (snapshot != null && JsonNodes.asBoolean(snapshot.path("destinationCreated"), false)) {
            // Disable the move's destination before restoring an enabled original, even if deleting
            // the destination fails. The cleanup helper retains that disabled orphan's address.
            pauseDestination(snapshot);
        }
        StackResource cleanup = cleanupResource(resource);
        RuntimeException cleanupFailure = null;
        try {
            ReplacementCleanup.rollback(cleanup, (type, id, region) -> deleteAddress(id, region));
        } catch (RuntimeException failure) {
            cleanupFailure = failure;
        } finally {
            String restoredAddress = cleanup.getPhysicalId();
            resource.setPhysicalId(restoredAddress.substring(restoredAddress.indexOf('/') + 1));
        }
        if (snapshot != null) {
            try {
                ScheduleRequest request = MAPPER.treeToValue(snapshot.get("request"), ScheduleRequest.class);
                schedulerService.updateSchedule(withoutLegacyForms(request),
                        JsonNodes.asText(snapshot.path("region")));
                resource.getAttributes().remove(SNAPSHOT_ATTR);
            } catch (RuntimeException restoreFailure) {
                if (cleanupFailure != null && cleanupFailure != restoreFailure) {
                    restoreFailure.addSuppressed(cleanupFailure);
                }
                throw new IllegalStateException("Could not restore schedule update snapshot", restoreFailure);
            }
        }
        if (cleanupFailure != null) {
            throw cleanupFailure;
        }
        return true;
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    private static JsonNode readSnapshot(StackResource resource) {
        String raw = resource.getAttributes().get(SNAPSHOT_ATTR);
        if (raw == null) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read schedule update snapshot", e);
        }
    }

    private void pauseDestination(JsonNode snapshot) {
        String name = JsonNodes.asText(snapshot.path("destinationName"));
        String group = JsonNodes.asText(snapshot.path("destinationGroup"));
        String region = JsonNodes.asText(snapshot.path("region"));
        try {
            ScheduleRequest request = requestFrom(schedulerService.getSchedule(name, group, region));
            request.setState("DISABLED");
            schedulerService.updateSchedule(request, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Schedule move destination {0}/{1} already gone during rollback", group, name);
        }
    }

}
