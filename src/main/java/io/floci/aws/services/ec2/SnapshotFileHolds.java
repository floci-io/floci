package io.floci.aws.services.ec2;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The snapshot files copies read without a hard-link pin, on storage that allows none, by who reads each: a CopySnapshot
 * copy, or a volume made from the snapshot. A DeleteSnapshot meanwhile leaves the file to the last of them. Its own lock
 * is taken last and held for no other.
 */
final class SnapshotFileHolds {

    private final Map<String, String> snapshotIdsByHolder = new HashMap<>();
    private final Set<String> deletedWhileHeld = new HashSet<>();

    /** {@code holder} reads snapshot {@code snapshotId}'s file until {@link #release}. */
    synchronized void hold(String holder, String snapshotId) {
        snapshotIdsByHolder.put(holder, snapshotId);
    }

    /** Whether snapshot {@code snapshotId}'s file is read: if so its delete is left to the last reader. */
    synchronized boolean deferDelete(String snapshotId) {
        if (!snapshotIdsByHolder.containsValue(snapshotId)) {
            return false;
        }
        deletedWhileHeld.add(snapshotId);
        return true;
    }

    /**
     * Ends {@code holder}'s read, if it has one.
     *
     * @return the snapshot whose file is now to be deleted, its snapshot deleted and no one else reading it, or null
     */
    synchronized String release(String holder) {
        String snapshotId = snapshotIdsByHolder.remove(holder);
        if (snapshotId == null || snapshotIdsByHolder.containsValue(snapshotId)
                || !deletedWhileHeld.remove(snapshotId)) {
            return null;
        }
        return snapshotId;
    }

    /** The snapshots whose file is still there for its last reader, though they were deleted. */
    synchronized Set<String> deletedWhileHeld() {
        return Set.copyOf(deletedWhileHeld);
    }

    /** Forgets every read: a reset ends the copies and deletes the files itself, but for the seeded ones. */
    synchronized void clear() {
        snapshotIdsByHolder.clear();
        deletedWhileHeld.clear();
    }
}
