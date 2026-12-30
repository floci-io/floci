package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The replacement lifecycle for provisioners whose replacing update simply creates the new entity
 * and leaves the displaced one to be dealt with later: deleted once the stack update commits, the
 * shape CloudFormation gives every replacement (DELETE_IN_PROGRESS on the old physical id after
 * UPDATE_COMPLETE_CLEANUP_IN_PROGRESS, three attempts, {@code UpdateReplacePolicy: Retain} keeps it),
 * or put back when a later resource fails the update and it rolls back.
 *
 * <p>The record on the resource lists every entity owed a delete, not only the one this update
 * displaced: a replacement whose rollback could not delete it stays listed, so a retried rollback,
 * the next committed update or the stack delete removes it instead of it being forgotten. The prior
 * entity's id and attributes are kept beside the list only while this update's replacement can
 * still be rolled back.
 *
 * <p>{@code PipesCfnProvisioner} carries its own richer record because it also snapshots the
 * entity's configuration for in-place rollback; this is the plain version for types without one.
 * A provisioner calls {@link #record} at the end of a successful {@code provision} and delegates
 * the cleanup hooks and {@link #rollback} here. For an {@code engine} row in {@code replacement-policy.tsv},
 * the dispatcher makes that call once the provisioner returns from an update.
 */
public final class ReplacementCleanup {

    private static final Logger LOG = Logger.getLogger(ReplacementCleanup.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int MAX_ATTEMPTS = 3;

    /** Deletes a displaced entity; the caller's own idempotent delete arm. */
    @FunctionalInterface
    interface Deleter {
        void delete(String resourceType, String physicalId, String region);
    }

    private ReplacementCleanup() {
    }

    /**
     * Records the entity this update displaced when the provision left the resource with a new
     * physical id. Call after the new entity exists, with the attributes the resource carried
     * before {@code provision} overwrote them: they are what {@link #rollback} puts back. A
     * provision that replaced nothing drops the rollback fields but keeps any entity an earlier
     * failed rollback left owed a delete. A dispatcher stub's id is never listed, because a stub
     * created nothing, but a stub migration that kept the stub's id still keeps the rollback fields,
     * because the entity under that id is the one this update created.
     */
    static void record(StackResource r, ProvisionContext ctx, Map<String, String> attributesBeforeProvision) {
        record(r, ctx, attributesBeforeProvision,
                ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId()));
    }

    /**
     * Records a replacement the provisioner decided on, for a type whose replacement can keep its
     * physical id. One that kept it is rolled back by restoring the prior attributes and displaces
     * nothing: as on AWS, the old entity is not deleted when the physical id did not change.
     */
    static void record(StackResource r, ProvisionContext ctx, Map<String, String> attributesBeforeProvision,
                       boolean replaced) {
        record(r, ctx, attributesBeforeProvision, replaced, true);
    }

    /**
     * Records a replacement the provisioner decided on, spelling out whether this update created the
     * entity under the new physical id. {@code replacementCreated} is false when that entity already
     * existed and the provision only took it over, the way us-east-1's idempotent {@code CreateBucket}
     * answers for a bucket the account already owns. The prior entity is still displaced, so a
     * committed update deletes it, but {@link #rollback} points the resource back without deleting an
     * entity this update never created.
     */
    static void record(StackResource r, ProvisionContext ctx, Map<String, String> attributesBeforeProvision,
                       boolean replaced, boolean replacementCreated) {
        ObjectNode cleanup = readOrEmpty(r);
        cleanup.remove("priorPhysicalId");
        cleanup.remove("undeletedReplacement");
        cleanup.remove("priorAttributes");
        cleanup.put("region", ctx.region());
        String prior = ctx.priorPhysicalId();
        boolean priorIsStub = CfnResourceDispatcher.isStub(prior, attributesBeforeProvision);
        if (ctx.isUpdate() && (replaced || priorIsStub)) {
            cleanup.put("priorPhysicalId", prior);
            ObjectNode priorAttributes = cleanup.putObject("priorAttributes");
            attributesBeforeProvision.forEach((key, value) -> {
                if (restoredOnRevert(key) && value != null) {
                    priorAttributes.put(key, value);
                }
            });
            if (!priorIsStub && !prior.equals(r.getPhysicalId())) {
                addDisplaced(cleanup, prior, r.getResourceType(), ctx.region(), true);
            }
        }
        if (replaced && !replacementCreated) {
            cleanup.put("replacementPreexisting", true);
        } else {
            cleanup.remove("replacementPreexisting");
        }
        write(r, cleanup);
    }

    /**
     * Undoes this update's replacement when a later resource failed the stack update: the resource
     * names the prior entity again, with the attributes it had, and the replacement is deleted. The
     * prior entity was displaced, never changed, so nothing is written to it. A stub migration that
     * kept the stub's id still has its entity deleted, because the restored stub created nothing.
     *
     * <p>The prior leaves the delete list before the replacement's delete is attempted: it is
     * standing again, and a resource still owing its delete would put it on the next cleanup's list.
     * A replacement whose delete fails is listed in its place, never retained (a failed update
     * created it), so the next committed update or the stack delete removes it, and the failure
     * propagates so the stack reports it. A retry (CloudFormation {@code ContinueUpdateRollback})
     * re-attempts that failed delete. Returns false when this update replaced nothing, which
     * leaves the engine's handling of in-place updates unchanged.
     *
     * <p>A replacement this update did not create is left standing: the resource points back to the
     * prior entity, and the entity under the new id, whether another resource created it or it was
     * already owned, is never touched by a rollback this update did not make.
     */
    static boolean rollback(StackResource r, Deleter deleter) {
        ObjectNode cleanup = read(r);
        String undeleted = cleanup == null ? null : JsonNodes.asText(cleanup.path("undeletedReplacement"), null);
        if (undeleted != null) {
            JsonNode owed = null;
            for (JsonNode entry : cleanup.path("displaced")) {
                if (undeleted.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                    owed = entry;
                }
            }
            if (owed == null) {
                cleanup.remove("undeletedReplacement");
                write(r, cleanup);
                return true;
            }
            return deleteReplacement(r, cleanup, deleter, JsonNodes.asText(owed.path("resourceType"), r.getResourceType()),
                    undeleted);
        }
        if (cleanup == null || JsonNodes.asText(cleanup.path("priorPhysicalId"), null) == null) {
            return false;
        }
        String prior = JsonNodes.asText(cleanup.path("priorPhysicalId"));
        String replacement = r.getPhysicalId();
        r.setPhysicalId(prior);
        Iterator<String> keys = r.getAttributes().keySet().iterator();
        while (keys.hasNext()) {
            if (restoredOnRevert(keys.next())) {
                keys.remove();
            }
        }
        cleanup.path("priorAttributes").properties().iterator()
                .forEachRemaining(e -> r.getAttributes().put(e.getKey(), JsonNodes.asText(e.getValue())));
        boolean replacementPreexisting = JsonNodes.asBoolean(cleanup.path("replacementPreexisting"), false);
        cleanup.remove("priorPhysicalId");
        cleanup.remove("priorAttributes");
        cleanup.remove("replacementPreexisting");
        removeDisplaced(cleanup, prior);
        write(r, cleanup);
        if (replacementPreexisting) {
            return true;
        }
        if (prior.equals(replacement) && !CfnResourceDispatcher.isStub(prior, r.getAttributes())) {
            return true;
        }
        return deleteReplacement(r, cleanup, deleter, r.getResourceType(), replacement);
    }

    /**
     * Whether a revert puts back the prior value of an attribute: the public ones, and the hidden
     * {@link CfnRollback#USES_ATTR_PREFIX} ones, which describe the entity as the public ones do.
     * So are the {@code __Floci...TagKeys} records of the tag keys the stack owns, which name the
     * live entity's tags as {@link Ec2Tags#recordKeys} writes them. So is an ECR repository's
     * {@link CfnRollback#ECR_EMPTY_ON_DELETE_ATTR}, which decides how the stack deletes it. Other {@code __Floci} keys are
     * rollback bookkeeping that outlives the revert.
     */
    private static boolean restoredOnRevert(String key) {
        return !key.startsWith("__Floci") || key.startsWith(CfnRollback.USES_ATTR_PREFIX)
                || key.endsWith("TagKeys") || key.equals(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR);
    }

    /**
     * Whether {@link #rollback} points {@code r} back without deleting the entity under its new id, which the update
     * took over rather than created.
     */
    public static boolean keepsReplacementOnRollback(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup != null && JsonNodes.asBoolean(cleanup.path("replacementPreexisting"), false);
    }

    /** Deletes a rolled-back replacement; one whose delete throws stays owed and named for the retry. */
    private static boolean deleteReplacement(StackResource r, ObjectNode cleanup, Deleter deleter,
                                             String resourceType, String replacement) {
        try {
            deleter.delete(resourceType, replacement, region(cleanup));
        } catch (RuntimeException deleteFailure) {
            addDisplaced(cleanup, replacement, resourceType, region(cleanup), false);
            cleanup.put("undeletedReplacement", replacement);
            write(r, cleanup);
            throw deleteFailure;
        }
        removeDisplaced(cleanup, replacement);
        cleanup.remove("undeletedReplacement");
        write(r, cleanup);
        return true;
    }

    /**
     * Ends the retry a failed rollback left for the replacement it could not delete. Only
     * ContinueUpdateRollback retries that delete, and a new update reaches the resource only once
     * one skipped it, so a provisioner calls this as an update starts: otherwise rolling back an
     * attempt that failed before {@link #record} would retry the earlier delete instead of undoing
     * the attempt. The replacement stays listed, so the next committed update or the stack delete
     * still removes it.
     */
    static void endRollbackRetry(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup != null && cleanup.remove("undeletedReplacement") != null) {
            write(r, cleanup);
        }
    }

    /** Current rollback work, distinct from deletes a skipped earlier attempt still owes. */
    static boolean hasRollbackState(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup != null && (JsonNodes.asText(cleanup.path("priorPhysicalId"), null) != null
                || JsonNodes.asText(cleanup.path("undeletedReplacement"), null) != null);
    }

    static boolean hasReplacement(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup != null && cleanup.path("displaced").size() > 0;
    }

    /** Whether the resource with these attributes still owes the entity of this id a delete. */
    static boolean owesDelete(Map<String, String> attributes, String physicalId) {
        if (attributes == null) {
            return false;
        }
        StackResource resource = new StackResource();
        resource.setAttributes(new HashMap<>(attributes));
        return owedPhysicalIds(resource).contains(physicalId);
    }

    /** The physical ids still owed a delete. */
    static Set<String> owedPhysicalIds(StackResource r) {
        Set<String> owed = new HashSet<>();
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return owed;
        }
        for (JsonNode entry : cleanup.path("displaced")) {
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId != null) {
                owed.add(physicalId);
            }
        }
        return owed;
    }

    /**
     * The entity the cleanup is working on, or null when none is owed or {@code UpdateReplacePolicy:
     * Retain} keeps it. The engine announces one physical id per resource, so a resource owing more
     * than one names the one with the fewest attempts, the same entity {@link #complete} reports,
     * so the progress and failure events of one cleanup name the same thing.
     */
    static String cleanupPhysicalId(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return null;
        }
        JsonNode next = nextOwed(cleanup.path("displaced"), liveEntityId(r), "Retain".equals(r.getUpdateReplacePolicy()));
        return next == null ? null : JsonNodes.asText(next.path("physicalId"), null);
    }

    /**
     * The owed entry with the fewest attempts, ties by list order: the one the engine's retries are
     * still for. Skips the resource's live entity, which a stub has none of, and, under Retain, the
     * entities a committed replacement displaced.
     */
    private static JsonNode nextOwed(JsonNode displaced, String currentPhysicalId, boolean retain) {
        JsonNode next = null;
        for (JsonNode entry : displaced) {
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId == null || physicalId.equals(currentPhysicalId)
                    || (retain && JsonNodes.asBoolean(entry.path("retainable"), false))) {
                continue;
            }
            if (next == null || JsonNodes.asInt(entry.path("cleanupAttempts"), 0) < JsonNodes.asInt(next.path("cleanupAttempts"), 0)) {
                next = entry;
            }
        }
        return next;
    }

    /**
     * Drops what the cleanup is done with: the record when nothing is owed any more, and otherwise
     * only the entries that used up their attempts. The engine calls this once the resource's
     * cleanup either completed or gave up, and giving up on one entity must not forget another
     * that still has attempts left; that one stays owed for the next committed update or the
     * stack delete.
     */
    static void clear(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        ArrayNode displaced = cleanup.withArray("displaced");
        ArrayNode kept = MAPPER.createArrayNode();
        for (JsonNode entry : displaced) {
            if (JsonNodes.asInt(entry.path("cleanupAttempts"), 0) < MAX_ATTEMPTS) {
                kept.add(entry);
            }
        }
        cleanup.set("displaced", kept);
        cleanup.remove("priorPhysicalId");
        cleanup.remove("priorAttributes");
        write(r, cleanup);
    }

    private static void drop(StackResource r) {
        r.getAttributes().remove(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
    }

    /**
     * One delete attempt for every entity still owed one. An entity whose delete succeeds leaves
     * the list; one whose delete throws keeps its attempt count and last failure, so the caller's
     * retries continue where this one stopped and no entity is left untried because another kept
     * failing. The result reports the lowest attempt count among what remains: the engine retries
     * while that is below three, so it stops only once every remaining entity has used up its own
     * attempts. {@code UpdateReplacePolicy: Retain} keeps the entity a committed replacement
     * displaced, not a replacement a failed update created.
     */
    static UpdateCleanupResult complete(StackResource r, Deleter deleter) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return UpdateCleanupResult.notApplicable();
        }
        boolean retain = "Retain".equals(r.getUpdateReplacePolicy());
        String liveEntityId = liveEntityId(r);
        ArrayNode displaced = cleanup.withArray("displaced");
        ArrayNode remaining = MAPPER.createArrayNode();
        for (JsonNode node : displaced) {
            ObjectNode entry = (ObjectNode) node;
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId == null || physicalId.equals(liveEntityId)
                    || (retain && JsonNodes.asBoolean(entry.path("retainable"), false))) {
                continue;
            }
            int entryAttempts = JsonNodes.asInt(entry.path("cleanupAttempts"), 0);
            if (entryAttempts < MAX_ATTEMPTS) {
                try {
                    deleter.delete(JsonNodes.asText(entry.path("resourceType"), r.getResourceType()), physicalId,
                            JsonNodes.asText(entry.path("region"), null));
                    continue;
                } catch (RuntimeException deleteFailure) {
                    entryAttempts++;
                    entry.put("cleanupAttempts", entryAttempts);
                    entry.put("cleanupFailureReason", deleteFailure.getMessage());
                    LOG.warnv(deleteFailure, "Attempt {0} to delete replaced {1} of {2} failed",
                            entryAttempts, physicalId, r.getLogicalId());
                }
            }
            remaining.add(entry);
        }
        cleanup.set("displaced", remaining);
        write(r, cleanup);
        if (remaining.isEmpty()) {
            return new UpdateCleanupResult(true, true, firstDisplaced(displaced), 0, null);
        }
        // The result names the entity with the fewest attempts, the one the engine's retries are
        // still for and the one cleanupPhysicalId announced, so both events point at the same thing.
        JsonNode next = nextOwed(remaining, liveEntityId, retain);
        return new UpdateCleanupResult(true, false, JsonNodes.asText(next.path("physicalId"), null),
                JsonNodes.asInt(next.path("cleanupAttempts"), 0), JsonNodes.asText(next.path("cleanupFailureReason"), null));
    }

    private static String liveEntityId(StackResource r) {
        return CfnResourceDispatcher.isStub(r.getPhysicalId(), r.getAttributes()) ? null : r.getPhysicalId();
    }

    private static String firstDisplaced(ArrayNode displaced) {
        return displaced.isEmpty() ? null : JsonNodes.asText(displaced.get(0).path("physicalId"), null);
    }

    /**
     * Lists an entity this provision created and could not remove after a later step failed, so
     * the next committed update or the stack delete removes it instead of nothing ever trying
     * again. Never retainable: a failed update created it.
     */
    public static void recordOrphan(StackResource r, String physicalId, String resourceType, String region) {
        ObjectNode cleanup = readOrEmpty(r);
        if (region != null) {
            cleanup.put("region", region);
        }
        addDisplaced(cleanup, physicalId, resourceType, region, false);
        write(r, cleanup);
    }

    /**
     * Carries the entities {@code from} owes a delete onto {@code into}, keeping their attempt
     * counts and regions and skipping ids {@code into} already lists or owns. The engine calls this
     * through {@code mergeFailedUpdateResourceTracking} when it restores the previous resource
     * after a failed update, so an orphan the attempt recorded is not lost with the attempt.
     */
    public static void mergeDisplaced(StackResource into, StackResource from) {
        ObjectNode source = read(from);
        if (source == null || source.path("displaced").size() == 0) {
            return;
        }
        ObjectNode target = readOrEmpty(into);
        if (JsonNodes.asText(target.path("region"), null) == null && JsonNodes.asText(source.path("region"), null) != null) {
            target.put("region", JsonNodes.asText(source.path("region")));
        }
        ArrayNode displaced = target.withArray("displaced");
        for (JsonNode entry : source.path("displaced")) {
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId == null || physicalId.equals(into.getPhysicalId())) {
                continue;
            }
            boolean present = false;
            for (JsonNode existing : displaced) {
                if (physicalId.equals(JsonNodes.asText(existing.path("physicalId"), null))) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                displaced.add(entry.deepCopy());
            }
        }
        write(into, target);
    }

    private static void addDisplaced(ObjectNode cleanup, String physicalId, String resourceType, String region,
                                     boolean retainable) {
        ArrayNode displaced = cleanup.withArray("displaced");
        for (JsonNode entry : displaced) {
            if (physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                return;
            }
        }
        ObjectNode entry = displaced.addObject();
        entry.put("physicalId", physicalId);
        entry.put("resourceType", resourceType);
        entry.put("region", region);
        entry.put("retainable", retainable);
        entry.put("cleanupAttempts", 0);
    }

    private static void removeDisplaced(ObjectNode cleanup, String physicalId) {
        ArrayNode displaced = cleanup.withArray("displaced");
        List<JsonNode> kept = new ArrayList<>();
        for (JsonNode entry : displaced) {
            if (!physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                kept.add(entry);
            }
        }
        displaced.removeAll();
        kept.forEach(displaced::add);
    }

    private static String region(ObjectNode cleanup) {
        return JsonNodes.asText(cleanup.path("region"), null);
    }

    private static void write(StackResource r, ObjectNode cleanup) {
        if (cleanup.path("displaced").size() == 0 && JsonNodes.asText(cleanup.path("priorPhysicalId"), null) == null) {
            drop(r);
            return;
        }
        r.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, cleanup.toString());
    }

    private static ObjectNode readOrEmpty(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup == null ? MAPPER.createObjectNode() : cleanup;
    }

    private static ObjectNode read(StackResource r) {
        String raw = r.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            return node.isObject() ? (ObjectNode) node : null;
        } catch (JacksonException e) {
            LOG.warnv("Unreadable replacement cleanup record on {0}, dropping it: {1}", r.getLogicalId(), e.getMessage());
            drop(r);
            return null;
        }
    }
}
