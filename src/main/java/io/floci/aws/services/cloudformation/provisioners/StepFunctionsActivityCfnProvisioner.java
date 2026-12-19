package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::StepFunctions::Activity} through the Step Functions service, so the activity's
 * workers poll it with GetActivityTask as they would one made by CreateActivity. {@code Ref} and the
 * {@code Arn} attribute are the activity's ARN, and {@code Name} is its name. {@code Name} and
 * {@code EncryptionConfiguration} are create-only, so a change to either makes a new activity and the old
 * one is deleted once the update commits. {@code Tags} update in place: only the keys the previous template
 * or this one sets are the stack's to change or remove, so a tag added outside the stack stays.
 */
@ApplicationScoped
public class StepFunctionsActivityCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::StepFunctions::Activity";
    static final String SNAPSHOT_ATTR = "__FlociStepFunctionsActivityUpdateSnapshot";
    static final String TAG_KEYS_ATTR = "__FlociStepFunctionsActivityTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StepFunctionsService stepFunctions;

    @Inject
    public StepFunctionsActivityCfnProvisioner(StepFunctionsService stepFunctions) {
        this.stepFunctions = stepFunctions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            throw CfnPropertyTypes.modelValidation("#: required key [Name] not found)");
        }
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        JsonNode encryption = props != null && props.hasNonNull("EncryptionConfiguration")
                ? StepFunctionsCfnProvisioner.encryptionConfiguration(
                        ctx.engine().resolveNode(props.get("EncryptionConfiguration")))
                : null;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean replaces = ctx.isUpdate() && ctx.changes(TYPE, props).requiresReplacement();
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no activity.
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        Activity prior = ctx.isUpdate() && !replaces && !stub ? findActivity(ctx.priorPhysicalId()) : null;
        if (prior != null) {
            r.setPhysicalId(prior.getActivityArn());
            updateTagsInPlace(r, ctx, prior, tags);
        } else {
            if (replaces && name.equals(attributesBefore.get("Name"))) {
                throw CfnExceptions.customNamedReplacement(name);
            }
            Activity created;
            try {
                created = stepFunctions.createActivity(name, ctx.region(), tags, encryption);
            } catch (RuntimeException failure) {
                if (replaces && !stub) {
                    // The replacement was never made, so the activity the update started from is untouched.
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                }
                throw failure;
            }
            r.setPhysicalId(created.getActivityArn());
            if (ctx.isUpdate() && !replaces && !stub) {
                // The activity the update started from is gone, so this one is the update's to undo.
                CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
            }
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("Name", name);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    /** The activity an update starts from, or null when it was deleted outside the stack. */
    private Activity findActivity(String arn) {
        try {
            return stepFunctions.describeActivity(arn);
        } catch (AwsException e) {
            if ("ActivityDoesNotExist".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The tags the stack owns are snapshotted first, so a later resource's failure rolls them back, and a
     * failure here puts them back before it propagates.
     */
    private void updateTagsInPlace(StackResource r, ProvisionContext ctx, Activity prior, Map<String, String> desired) {
        String arn = prior.getActivityArn();
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("arn", arn);
        Ec2Tags.snapshotOwned(snapshot, owned, desired, new HashMap<>(prior.getTags()),
                r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreTags(snapshot),
                () -> reconcileTags(arn, Ec2Tags.touched(owned, desired), desired));
    }

    private void restoreTags(JsonNode snapshot) {
        List<String> touched = new ArrayList<>();
        snapshot.path("touched").forEach(key -> touched.add(JsonNodes.asText(key)));
        reconcileTags(JsonNodes.asText(snapshot.path("arn")), touched, CfnRollback.snapshotTags(snapshot));
    }

    private void reconcileTags(String arn, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> stepFunctions.untagResource(arn, dropped),
                added -> stepFunctions.tagResource(arn, added));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions activity", physicalId,
                () -> stepFunctions.deleteActivity(physicalId), "ActivityDoesNotExist");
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

    /** Keeps the tag snapshot of an in-place undo that failed, for ContinueUpdateRollback to retry. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, and an in-place update from the tag snapshot
     * taken before it. The snapshot survives a failed restore for ContinueUpdateRollback to retry.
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
        // An activity the update created because the prior one was gone is deleted instead.
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "Arn",
                (createdId, region) -> delete(TYPE, createdId, region))) {
            return true;
        }
        restoreTags(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
