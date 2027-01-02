package io.floci.aws.core.storage;

import io.quarkus.runtime.ShutdownEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class MemoryRunDirectoryTest {

    @Test
    void aRunThatKeepsItsRecordsUsesTheDirectoryItself(@TempDir Path directory) throws IOException {
        assertEquals(directory, MemoryRunDirectory.of(directory, false));
        assertEquals(Optional.of(directory), MemoryRunDirectory.existing(directory, false));

        assertFalse(Files.exists(directory.resolve("@memory")));
    }

    // Catches: every start leaving a directory behind, or failing where it cannot make one.
    @Test
    void aLookForFilesCreatesNothing(@TempDir Path directory) {
        assertEquals(Optional.empty(), MemoryRunDirectory.existing(directory, true));
        assertFalse(Files.exists(directory.resolve("@memory")));

        Path own = MemoryRunDirectory.of(directory, true);
        assertEquals(directory.resolve("@memory/1"), own);
        assertEquals(own, MemoryRunDirectory.of(directory, true));
        assertEquals(Optional.of(own), MemoryRunDirectory.existing(directory, true));
    }

    @Test
    void aRunLeavesTheDirectoryOfOneThatStillRuns(@TempDir Path directory) throws IOException {
        Path all = Files.createDirectory(directory.resolve("@memory"));
        try (FileChannel other = FileChannel.open(all.resolve("1.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {
            assertNotNull(other.tryLock());

            assertEquals(all.resolve("2"), MemoryRunDirectory.of(directory, true));
        }
    }

    // Catches: a directory that no later run in this process can have, so that each one leaves another.
    @Test
    void aStoppedRunGivesItsDirectoryBack(@TempDir Path directory) throws IOException {
        Path own = MemoryRunDirectory.of(directory, true);

        new MemoryRunDirectory().release(new ShutdownEvent());

        try (FileChannel next = FileChannel.open(own.resolveSibling("1.lock"), StandardOpenOption.WRITE);
             FileLock lock = next.tryLock()) {
            assertNotNull(lock);
        }
    }

    // Catches: two runs that can lock nothing, as on a filesystem without locks, writing to one directory.
    @Test
    void aRunThatCanLockNothingHasADirectoryNoOtherRunHas(@TempDir Path directory) throws IOException {
        Path all = directory.resolve("@memory");
        Files.createDirectories(all.resolve("1.lock"));

        Path own = MemoryRunDirectory.of(directory, true);
        assertEquals(own, MemoryRunDirectory.of(directory, true));
        new MemoryRunDirectory().release(new ShutdownEvent());
        Path next = MemoryRunDirectory.of(directory, true);

        assertEquals(all, own.getParent());
        assertNotEquals(all.resolve("1"), own);
        assertNotEquals(own, next);
    }

    // Catches: a run that falls back to the directory another one has locked, once it can lock no further one.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRunLeavesALockedDirectoryAloneWhereItCanLockNoOther(boolean allTaken, @TempDir Path directory)
            throws IOException {
        Path all = Files.createDirectory(directory.resolve("@memory"));
        Path taken = all.resolve("1.lock");
        try (FileChannel other = FileChannel.open(taken, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            assertNotNull(other.tryLock());
            if (allTaken) {
                for (int number = 2; number <= 1000; number++) {
                    Files.createSymbolicLink(all.resolve(number + ".lock"), taken);
                }
            } else {
                Files.createDirectory(all.resolve("2.lock"));
            }

            Path own = MemoryRunDirectory.of(directory, true);

            assertEquals(all, own.getParent());
            assertFalse(own.getFileName().toString().matches("[0-9]+"), own.toString());
        }
    }

    @Test
    void aPathThatHoldsNoDirectoryIsNoReasonToFail(@TempDir Path directory) throws IOException {
        Path file = Files.createFile(directory.resolve("file"));

        assertEquals(file.resolve("@memory"), MemoryRunDirectory.of(file, true).getParent());
    }
}
