package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * A provisioner that takes a snapshot of what an update in place changes, in one attribute of the resource, and undoes
 * the update from it. A replacement is undone through its cleanup record. A provisioner declares its own
 * {@link #rollbackUpdate}, as {@code rollback-policy.tsv} asks of it.
 */
interface CfnSnapshotUndo extends CfnResourceProvisioner {

    /** The {@code __Floci} attribute the snapshot is kept in. */
    String snapshotAttribute();

    /** Writes back what {@code snapshot} holds. */
    void restore(StackResource resource, JsonNode snapshot);

    /** A committed update needs its snapshot no longer, also where it replaced nothing and has nothing to clean up. */
    @Override
    default UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(snapshotAttribute());
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    default void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(snapshotAttribute());
        ReplacementCleanup.clear(resource);
    }

    @Override
    default void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, snapshotAttribute());
    }

    /**
     * What {@link #rollbackUpdate} does. With neither a replacement nor a snapshot the update changed nothing; with
     * both, an update of a stub took over what was there already, or an earlier rollback still owed the delete of its
     * replacement.
     */
    default boolean undoUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        restoreSnapshot(resource);
        return true;
    }

    /** The snapshot is spent only once it was written back, so that a restore that fails can be tried again. */
    default void restoreSnapshot(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, snapshotAttribute());
        if (snapshot == null) {
            return;
        }
        try {
            restore(resource, snapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the update snapshot " + snapshotAttribute() + " for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(snapshotAttribute());
    }
}
