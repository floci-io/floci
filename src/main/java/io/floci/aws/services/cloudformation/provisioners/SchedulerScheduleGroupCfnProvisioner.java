package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.scheduler.model.ScheduleGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for {@code AWS::Scheduler::ScheduleGroup}. The engine decides
 * replacement from the create-only {@code Name} property. In-place updates reconcile tags
 * on the existing group and keep its name as {@code Ref}.
 */
@ApplicationScoped
public class SchedulerScheduleGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Scheduler::ScheduleGroup";
    private static final String SNAPSHOT_ATTR = "__FlociSchedulerGroupUpdateSnapshot";
    private static final Logger LOG = Logger.getLogger(SchedulerScheduleGroupCfnProvisioner.class);

    private final SchedulerService schedulerService;

    @Inject
    public SchedulerScheduleGroupCfnProvisioner(SchedulerService schedulerService) {
        this.schedulerService = schedulerService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
            r.getAttributes().remove(SNAPSHOT_ATTR);
        }
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        boolean priorIsStub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "Name"),
                r.getLogicalId(), 64, false, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        // Preserve live tags when a present property still cannot resolve to a tag list.
        boolean hasTagsProperty = props != null && props.has("Tags");
        JsonNode tagsNode = hasTagsProperty ? ctx.engine().resolveNode(props.get("Tags")) : null;
        boolean tagsAreResolvable = !hasTagsProperty || (tagsNode != null && tagsNode.isArray());
        Map<String, String> tags = new HashMap<>();
        if (hasTagsProperty && tagsAreResolvable) {
            for (JsonNode tag : tagsNode) {
                String key = ctx.engine().resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, ctx.engine().resolve(tag.path("Value")));
                }
            }
        }

        ScheduleGroup group;
        if (ctx.isUpdate() && !change.replaces() && !priorIsStub) {
            group = schedulerService.getScheduleGroup(name, ctx.region());
            Map<String, String> current = group.getTags();
            ObjectNode snapshot = JsonNodeFactory.instance.objectNode().put("region", ctx.region());
            Set<String> managedKeys = new HashSet<>();
            if (tagsAreResolvable && !tags.equals(current)) {
                managedKeys.addAll(current.keySet());
                managedKeys.addAll(tags.keySet());
            }
            // An empty snapshot also records that an in-place update had nothing to undo.
            CfnRollback.putTagSnapshot(snapshot, managedKeys, current);
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
            if (!managedKeys.isEmpty()) {
                reconcileTags(name, ctx.region(), managedKeys, tags);
            }
        } else {
            group = schedulerService.createScheduleGroup(name, tags, ctx.region());
        }
        r.setPhysicalId(group.getName());
        r.getAttributes().put("Arn", group.getArn());
        if (group.getCreationDate() != null) {
            r.getAttributes().put("CreationDate", group.getCreationDate().toString());
        }
        if (group.getLastModificationDate() != null) {
            r.getAttributes().put("LastModificationDate", group.getLastModificationDate().toString());
        }
        if (group.getState() != null) {
            r.getAttributes().put("State", group.getState());
        }
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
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

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        reconcileTags(resource.getPhysicalId(), JsonNodes.asText(snapshot.path("region")),
                CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    private void reconcileTags(String name, String region, Collection<String> keys, Map<String, String> tags) {
        CfnRollback.reconcileTags(keys, tags,
                stale -> schedulerService.untagScheduleGroup(name, region, stale),
                desired -> schedulerService.tagScheduleGroup(name, region, desired));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            schedulerService.deleteScheduleGroup(physicalId, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Schedule group already gone, treating as deleted: {0}", physicalId);
        }
    }
}
