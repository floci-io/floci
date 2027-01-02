package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotFileHoldsTest {

    private final SnapshotFileHolds holds = new SnapshotFileHolds();

    @Test
    void aFileNoOneReadsIsDeletedAtOnce() {
        holds.hold("vol-1", "snap-other");

        assertFalse(holds.deferDelete("snap-1"));
    }

    @Test
    void aDeletedFileGoesWithTheLastOfItsReaders() {
        holds.hold("vol-1", "snap-1");
        holds.hold("snap-2", "snap-1");

        assertTrue(holds.deferDelete("snap-1"));
        assertNull(holds.release("vol-1"));
        assertEquals(Set.of("snap-1"), holds.deletedWhileHeld());
        assertEquals("snap-1", holds.release("snap-2"));
        assertEquals(Set.of(), holds.deletedWhileHeld());
        assertNull(holds.release("snap-2"));
    }

    @Test
    void aFileStillThereIsNotDeletedWhenItsReadersEnd() {
        holds.hold("vol-1", "snap-1");

        assertNull(holds.release("vol-1"));
        assertNull(holds.release("vol-never-held"));
        assertFalse(holds.deferDelete("snap-1"));
    }

    @Test
    void aResetForgetsEveryRead() {
        holds.hold("vol-1", "snap-1");
        holds.deferDelete("snap-1");

        holds.clear();

        assertNull(holds.release("vol-1"));
        assertFalse(holds.deferDelete("snap-1"));
    }
}
