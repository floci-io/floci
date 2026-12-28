package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions {@code AWS::Logs::LogGroup}. */
@ApplicationScoped
public class LogsCfnProvisioner implements CfnResourceProvisioner {

    static final String SNAPSHOT_ATTR = "__FlociLogGroupUpdateSnapshot";
    private static final String TYPE = "AWS::Logs::LogGroup";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int LOG_GROUP_NAME_MAX_LENGTH = 512;
    private static final String DEFAULT_LOG_GROUP_CLASS = "STANDARD";

    private final CloudWatchLogsService logsService;

    public LogsCfnProvisioner(CloudWatchLogsService logsService) {
        this.logsService = logsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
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

    /** Keeps the snapshot of an in-place undo that failed, for ContinueUpdateRollback to retry. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, a group the update created because the prior one
     * was gone is deleted, and an in-place update is put back from its snapshot.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (createdId, region) -> delete(TYPE, createdId, region))) {
            return true;
        }
        restore(snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        String explicitName = ctx.resolveOptional(props, "LogGroupName");
        boolean hasExplicitName = explicitName != null && !explicitName.isBlank();
        String priorPhysicalId = ctx.priorPhysicalId();

        // LogGroupName is create-only, so the engine's change decides whether this update replaces
        // the group. A named group cannot be replaced under the same name.
        boolean replaces = ctx.isUpdate() && priorPhysicalId != null
                && ctx.changes(TYPE, props).requiresReplacement();
        if (replaces && hasExplicitName && explicitName.equals(priorPhysicalId)) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        }

        String name;
        if (hasExplicitName) {
            name = explicitName;
        } else if (priorPhysicalId != null && !replaces) {
            // No explicit name and no replacement: keep the prior name across updates instead of
            // generating a fresh random one each time, so the log group is reconciled in place.
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), LOG_GROUP_NAME_MAX_LENGTH, false);
        }

        Integer retentionInDays = null;
        String retention = ctx.resolveOptional(props, "RetentionInDays");
        if (retention != null && !retention.isBlank()) {
            try {
                retentionInDays = Integer.valueOf(retention.trim());
            } catch (NumberFormatException ignored) {
                // leave unset
            }
        }
        String kmsKeyId = ctx.resolveOptionalWritten(props, "KmsKeyId");
        Set<String> dropped = ctx.changes(r.getResourceType(), props).dropped();
        boolean dropKmsKey = kmsKeyId == null && dropped.contains("KmsKeyId");
        Boolean deletionProtection = ctx.resolveOptionalBoolean(props, "DeletionProtectionEnabled");
        if (deletionProtection == null && dropped.contains("DeletionProtectionEnabled")) {
            deletionProtection = false;
        }
        Map<String, String> tags = new HashMap<>();
        JsonNode tagsNode = props != null ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = ctx.engine().resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, ctx.engine().resolve(tag.path("Value")));
                }
            }
        }

        // Reconcile in place when the name is unchanged and the group is still there; otherwise this is
        // either a first create or a replacement, both of which need a fresh createLogGroup call. A
        // replacement leaves the old group alone: ReplacementCleanup deletes it once the stack update
        // commits, or the new one when the update rolls back.
        // An omitted or AWS::NoValue class is null, the STANDARD default; a blank written in the template is no class.
        String logGroupClass = ctx.resolveOptionalWritten(props, "LogGroupClass");
        CloudWatchLogsService.validateLogGroupClass(logGroupClass);
        boolean keepsName = priorPhysicalId != null && priorPhysicalId.equals(name);
        LogGroup current = keepsName ? findLogGroup(name, ctx.region()) : null;
        if (current != null) {
            requireUnchangedClass(current, logGroupClass);
            updateInPlace(r, ctx, current, retentionInDays, kmsKeyId, dropKmsKey, tags, deletionProtection);
        } else {
            logsService.createLogGroup(name, retentionInDays, tags, Boolean.TRUE.equals(deletionProtection), kmsKeyId,
                    logGroupClass, ctx.region());
        }

        // Ref returns the log group name; GetAtt Arn is arn:aws:logs:<region>:<account>:log-group:<name>:*
        r.setPhysicalId(name);
        if (keepsName && current == null) {
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
        // Written by earlier versions to tell a rename from a no-op; the engine decides that now.
        r.getAttributes().remove("FlociLogGroupNameMode");
        r.getAttributes().put("Arn", AwsArnUtils.Arn
                .of("logs", ctx.region(), ctx.accountId(), "log-group:" + name + ":*").toString());
    }

    /** The log group named exactly {@code name}, or null when there is none. */
    private LogGroup findLogGroup(String name, String region) {
        return logsService.describeLogGroups(name, region).stream()
                .filter(group -> name.equals(group.getLogGroupName()))
                .findFirst()
                .orElse(null);
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, LogGroup group, Integer retentionInDays,
                               String kmsKeyId, boolean dropKmsKey, Map<String, String> tags,
                               Boolean deletionProtection) {
        ObjectNode snapshot = snapshot(group, ctx.region());
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot),
                () -> reconcileLogGroup(group.getLogGroupName(), retentionInDays, kmsKeyId, dropKmsKey, tags,
                        deletionProtection, ctx.region()));
    }

    /** What an in-place update can change on {@code group}, for {@link #restore} to put back. */
    private static ObjectNode snapshot(LogGroup group, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", group.getLogGroupName());
        snapshot.put("region", region);
        snapshot.put("retentionInDays", group.getRetentionInDays());
        snapshot.put("kmsKeyId", group.getKmsKeyId());
        snapshot.put("deletionProtectionEnabled", group.isDeletionProtectionEnabled());
        CfnRollback.putTagSnapshot(snapshot, group.getTags().keySet(), group.getTags());
        return snapshot;
    }

    private void restore(JsonNode snapshot) {
        JsonNode retention = snapshot.path("retentionInDays");
        reconcileLogGroup(CfnRollback.snapshotText(snapshot, "name"), retention.isNull() ? null : retention.intValue(),
                CfnRollback.snapshotText(snapshot, "kmsKeyId"), true, CfnRollback.snapshotTags(snapshot),
                snapshot.path("deletionProtectionEnabled").booleanValue(),
                CfnRollback.snapshotText(snapshot, "region"));
    }

    /**
     * A log group's class is set when it is created: the resource reference says updates to {@code LogGroupClass}
     * are not supported, so an update that asks the same group for another class fails before anything changes.
     * An omitted class is {@code STANDARD}, the default {@code CreateLogGroup} gives.
     */
    private static void requireUnchangedClass(LogGroup group, String logGroupClass) {
        String requested = logGroupClass != null ? logGroupClass : DEFAULT_LOG_GROUP_CLASS;
        String current = group.getLogGroupClass() != null ? group.getLogGroupClass() : DEFAULT_LOG_GROUP_CLASS;
        if (!requested.equals(current)) {
            throw new AwsException("ValidationError", "AWS::Logs::LogGroup cannot change the LogGroupClass of log group "
                    + group.getLogGroupName() + " from " + current + " to " + requested, 400);
        }
    }

    private void reconcileLogGroup(String name, Integer retentionInDays, String kmsKeyId,
                                   boolean dropKmsKey, Map<String, String> tags, Boolean deletionProtection,
                                   String region) {
        if (retentionInDays != null) {
            logsService.putRetentionPolicy(name, retentionInDays, region);
        } else {
            logsService.deleteRetentionPolicy(name, region);
        }
        if (kmsKeyId != null) {
            logsService.associateKmsKey(name, kmsKeyId, region);
        } else if (dropKmsKey) {
            logsService.disassociateKmsKey(name, region);
        }
        Map<String, String> existingTags = logsService.listTagsLogGroup(name, region);
        List<String> tagsToRemove = existingTags.keySet().stream()
                .filter(key -> !tags.containsKey(key))
                .toList();
        if (!tagsToRemove.isEmpty()) {
            logsService.untagLogGroup(name, tagsToRemove, region);
        }
        if (!tags.isEmpty()) {
            logsService.tagLogGroup(name, tags, region);
        }
        if (deletionProtection != null) {
            logsService.putLogGroupDeletionProtection(name, deletionProtection, region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("log group", physicalId,
                () -> logsService.deleteLogGroup(physicalId, region), "ResourceNotFoundException");
    }
}
