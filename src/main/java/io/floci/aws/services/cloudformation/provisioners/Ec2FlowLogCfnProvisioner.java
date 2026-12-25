package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.ec2.model.FlowLog;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::EC2::FlowLog}, backed by {@link FlowLogService}.
 * Ref and {@code Fn::GetAtt [Flow, Id]} both yield the {@code fl-} id, matching AWS. {@code Tags}
 * live in the EC2 tag store, as a {@code CreateFlowLogs} TagSpecification's do, and an update
 * reconciles the keys the template owns on the reused log, keeping tags added outside the stack, as
 * AWS does. What an update changes is recorded in {@link CfnRollback#FLOW_LOG_UPDATE_SNAPSHOT_ATTR},
 * so a stack update that fails on a later resource puts the touched keys back, or deletes a log the
 * update recreated because the stack's own was gone.
 */
@ApplicationScoped
public class Ec2FlowLogCfnProvisioner implements CfnResourceProvisioner {

    /** AWS's default when MaxAggregationInterval is omitted (10 minutes). */
    private static final int DEFAULT_MAX_AGGREGATION_INTERVAL = 600;

    /** The defaults createFlowLog applies when the template omits these, kept in step with it. */
    private static final String DEFAULT_RESOURCE_TYPE = "VPC";
    private static final String DEFAULT_TRAFFIC_TYPE = "ALL";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT_ATTR = CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR;

    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociEc2FlowLogTagKeys";

    private final FlowLogService flowLogService;
    private final Ec2Service ec2Service;

    @Inject
    public Ec2FlowLogCfnProvisioner(FlowLogService flowLogService, Ec2Service ec2Service) {
        this.flowLogService = flowLogService;
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::FlowLog");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // An update re-invokes provision with the prior physical id. Creating unconditionally
        // would leave a second flow log on every update and orphan the first, which then outlives
        // the stack, since delete only knows the id recorded last.
        String region = ctx.region();
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        // Every tag rule CreateTags applies (reserved keys, lengths, the count limit) is checked
        // before anything is created, so a bad tag fails the resource before a log exists.
        Ec2Service.validateNewResourceTags(Ec2Tags.validatedTags(desiredTags));
        // The ownership record this deployment replaces, kept in the rollback snapshot, since the
        // rollback walker keeps the attempted resource's attributes.
        String priorTagKeys = r.getAttributes().get(TAG_KEYS_ATTR);
        String existingId = r.getPhysicalId();
        if (existingId != null && !existingId.isBlank()) {
            FlowLog existing = flowLogService.describeFlowLogs(ctx.region(), List.of(existingId))
                    .stream().findFirst().orElse(null);
            if (existing != null) {
                // Every property except Tags is createOnly, so only the tags change on the reused
                // log and a change to any other property is a replacement. Reusing regardless would
                // report the stack complete while DescribeFlowLogs kept serving the old config.
                requireUnchanged(existing, props, ctx);
                r.getAttributes().put("Id", existingId);
                // Only the keys the last deployment wrote are the stack's to remove.
                Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
                CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                    snapshotTags(r, region, existingId, owned, desiredTags, priorTagKeys);
                    Ec2Tags.reconcileOwned(ec2Service, region, existingId, owned, desiredTags);
                });
                Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
                return;
            }
        }
        JsonNode options = destinationOptionsBlock(props, ctx);
        FlowLog fl = flowLogService.createFlowLog(ctx.region(),
                ctx.resolveOptional(props, "ResourceId"),
                ctx.resolveOptional(props, "ResourceType"),
                ctx.resolveOptional(props, "TrafficType"),
                ctx.resolveOptional(props, "LogDestinationType"),
                ctx.resolveOptional(props, "LogDestination"),
                ctx.resolveOptional(props, "LogGroupName"),
                ctx.resolveOptional(props, "DeliverLogsPermissionArn"),
                ctx.resolveOptional(props, "LogFormat"),
                maxAggregationInterval(props, ctx),
                ctx.resolveOptional(options, "FileFormat"),
                ctx.resolveOptionalBoolean(options, "HiveCompatiblePartitions"),
                ctx.resolveOptionalBoolean(options, "PerHourPartition"));
        String flowLogId = fl.getFlowLogId();
        r.setPhysicalId(flowLogId);
        r.getAttributes().put("Id", flowLogId);
        // A tag write that still fails deletes the new log rather than leaving it outside the stack.
        CfnRollback.guarded(r, ctx, true, () -> flowLogService.deleteFlowLogs(region, List.of(flowLogId)),
                () -> { }, () -> Ec2Tags.reconcileOwned(ec2Service, region, flowLogId, Set.of(), desiredTags));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
        if (ctx.isUpdate()) {
            // The stack's log was removed outside it, so a rollback deletes this one and names the
            // prior id again rather than keeping the failed update's log.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
            ObjectNode created = (ObjectNode) CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
            created.put("tagKeys", priorTagKeys);
            r.getAttributes().put(SNAPSHOT_ATTR, created.toString());
        }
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

    /**
     * Undoes what the failed update recorded: deletes a log it recreated, or puts back the tag keys
     * it touched on the reused one. Without a snapshot the update changed nothing.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null && CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "Id",
                (id, region) -> flowLogService.deleteFlowLogs(region, List.of(id)))) {
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
            return true;
        }
        undoInPlace(resource);
        return true;
    }

    /**
     * Records what the update is about to change on a reused log, only when a value or the owned key
     * set changes, so an unchanged reuse leaves no snapshot.
     */
    private void snapshotTags(StackResource r, String region, String flowLogId, Set<String> owned,
                              Map<String, String> desiredTags, String priorTagKeys) {
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, flowLogId);
        if (!Ec2Tags.changesOwned(owned, desiredTags, currentTags)) {
            return;
        }
        ObjectNode prior = MAPPER.createObjectNode();
        prior.put("region", region);
        prior.put("flowLogId", flowLogId);
        Ec2Tags.snapshotOwned(prior, owned, desiredTags, currentTags, priorTagKeys);
        r.getAttributes().put(SNAPSHOT_ATTR, prior.toString());
    }

    /**
     * Puts the touched keys of a reused log and its ownership record back from the snapshot. The
     * snapshot is removed only after the restore succeeds, so a failed one keeps it for the rollback
     * walker's retry.
     */
    private void undoInPlace(StackResource r) {
        JsonNode prior = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        Ec2Tags.restoreOwned(ec2Service, JsonNodes.asText(prior.path("region")), JsonNodes.asText(prior.path("flowLogId")), r,
                TAG_KEYS_ATTR, prior);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    /**
     * Rejects a change to any createOnly property. AWS replaces the flow log for these, and this
     * provisioner has no replacement path, so reporting is better than reusing a log whose
     * configuration no longer matches the template.
     */
    private void requireUnchanged(FlowLog existing, JsonNode props, ProvisionContext ctx) {
        // Compared as effective values on both sides. createFlowLog defaults ResourceType,
        // TrafficType and LogDestinationType when the template omits them, so a re-apply of an
        // unchanged template reads null here against a stored default. Defaulting the requested
        // side the same way keeps a no-op update a no-op, while a genuine add, drop or change
        // still differs. Other properties without a create-time default stay null on both sides.
        rejectIfChanged("ResourceId", existing.getResourceId(),
                ctx.resolveOptional(props, "ResourceId"));
        rejectIfChanged("ResourceType", existing.getResourceType(),
                orDefault(ctx.resolveOptional(props, "ResourceType"), DEFAULT_RESOURCE_TYPE));
        rejectIfChanged("TrafficType", existing.getTrafficType(),
                orDefault(ctx.resolveOptional(props, "TrafficType"), DEFAULT_TRAFFIC_TYPE));
        String destination = ctx.resolveOptional(props, "LogDestination");
        String groupName = ctx.resolveOptional(props, "LogGroupName");
        rejectIfChanged("LogDestinationType", existing.getLogDestinationType(),
                FlowLogService.effectiveLogDestinationType(ctx.resolveOptional(props, "LogDestinationType"),
                        destination, groupName));
        rejectIfChanged("LogDestination", existing.getLogDestination(), destination);
        rejectIfChanged("LogGroupName",
                FlowLogService.effectiveLogGroupName(existing.getLogDestination(), existing.getLogGroupName()),
                FlowLogService.effectiveLogGroupName(destination, groupName));
        rejectIfChanged("DeliverLogsPermissionArn", existing.getDeliverLogsPermissionArn(),
                ctx.resolveOptional(props, "DeliverLogsPermissionArn"));
        rejectIfChanged("LogFormat", existing.getLogFormat(), ctx.resolveOptional(props, "LogFormat"));
        // Only an s3 log stored before its options were kept has none to compare, so any template
        // reuses it. A non-s3 log stores none unless sent, so its absence is a real default.
        if (!"s3".equals(existing.getLogDestinationType()) || existing.getDestinationFileFormat() != null) {
            JsonNode options = destinationOptionsBlock(props, ctx);
            rejectIfChanged("DestinationOptions", destinationOptions(existing.getDestinationFileFormat(),
                            existing.getHiveCompatiblePartitions(), existing.getPerHourPartition()),
                    destinationOptions(ctx.resolveOptional(options, "FileFormat"),
                            ctx.resolveOptionalBoolean(options, "HiveCompatiblePartitions"),
                            ctx.resolveOptionalBoolean(options, "PerHourPartition")));
        }
        int requestedInterval = maxAggregationInterval(props, ctx);
        // A log stored with 0, never a valid interval, was created before an intrinsic was resolved here,
        // so there is no interval to compare.
        if (existing.getMaxAggregationInterval() != 0 && requestedInterval != existing.getMaxAggregationInterval()) {
            throw new AwsException("ValidationError",
                    "Updating MaxAggregationInterval requires resource replacement, which is not supported.", 400);
        }
    }

    private static int maxAggregationInterval(JsonNode props, ProvisionContext ctx) {
        Integer interval = ctx.resolveOptionalInt(props, "MaxAggregationInterval");
        return interval != null ? interval : DEFAULT_MAX_AGGREGATION_INTERVAL;
    }

    /** The DestinationOptions block, resolved whole first because an intrinsic such as Fn::If can supply it. */
    private static JsonNode destinationOptionsBlock(JsonNode props, ProvisionContext ctx) {
        JsonNode block = ctx.engine().resolvePropertyShape(props == null ? null : props.get("DestinationOptions"));
        if (block != null && !block.isNull() && !block.isMissingNode()) {
            // A call left unresolved, such as a Ref to a String parameter, is judged by what it yields.
            if (CloudFormationTemplateEngine.callsIntrinsic(block)) {
                block = ctx.engine().resolveNode(block);
            }
            CfnPropertyTypes.requireType("DestinationOptions", block, JsonNodeType.OBJECT);
        }
        return block;
    }

    /** The three options with createFlowLog's defaults applied, so omitted and default compare equal. */
    private static String destinationOptions(String fileFormat, Boolean hive, Boolean perHour) {
        return FlowLogService.effectiveFileFormat(fileFormat) + "/" + Boolean.TRUE.equals(hive) + "/"
                + Boolean.TRUE.equals(perHour);
    }

    private static String orDefault(String requested, String fallback) {
        return requested == null || requested.isBlank() ? fallback : requested;
    }

    /**
     * Both sides are the effective value, so an absent one means genuinely absent rather than
     * unknown. Adding a property, dropping one, and altering one all read as changes.
     */
    private void rejectIfChanged(String property, String existing, String requested) {
        String a = existing == null || existing.isBlank() ? null : existing;
        String b = requested == null || requested.isBlank() ? null : requested;
        if (Objects.equals(a, b)) {
            return;
        }
        throw new AwsException("ValidationError",
                "Updating " + property + " requires resource replacement, which is not supported.", 400);
    }

    /** Without this the flow log outlives its stack and keeps showing up in DescribeFlowLogs. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        flowLogService.deleteFlowLogs(region, List.of(physicalId));
    }
}
