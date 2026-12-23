package io.floci.aws.core.storage;

import io.floci.core.storage.StorageException;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PartitionedStorageReleaseTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @EnumSource(PartitionedFileStorage.Mode.class)
    void releaseClosesAndFencesAllDiskMutations(PartitionedFileStorage.Mode mode) throws Exception {
        PartitionedFileStorage<String> backend = open(mode);
        backend.putEntry("table", "seed", "value");
        backend.flush();
        backend.putEntry("table", "unflushed", "pending");
        Map<String, String> before = files();
        assertTrue(backend.stopWorkers());
        assertTrue(backend.workersStopped());
        assertEquals(before, files(), "release must not flush dirty state or truncate the journal");
        assertThrows(StorageException.class, () -> backend.put("other", Map.of("k", "v")));
        assertThrows(StorageException.class, () -> backend.putEntry("table", "k", "v"));
        assertThrows(StorageException.class, backend::load);
        assertThrows(StorageException.class, backend::checkpoint);
        backend.removeEntry("table", "seed");
        backend.delete("table");
        backend.clear();
        backend.flush();
        backend.shutdown();
        assertTrue(backend.stopWorkers());
        assertEquals(before, files(), "old handles must never mutate released files");
        PartitionedFileStorage<String> reopened = open(mode);
        try {
            reopened.putEntry("new", "fresh", "must-survive");
        } finally {
            reopened.shutdown();
        }
        backend.flush();
        backend.shutdown();
        PartitionedFileStorage<String> restarted = open(mode);
        try {
            assertEquals("must-survive", restarted.get("new").orElseThrow().get("fresh"));
        } finally {
            restarted.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(PartitionedFileStorage.Mode.class)
    void gracefulShutdownStillPersistsPendingChanges(PartitionedFileStorage.Mode mode) {
        PartitionedFileStorage<String> backend = open(mode);
        backend.putEntry("table", "pending", "must-survive");
        backend.shutdown();
        assertTrue(backend.workersStopped());
        PartitionedFileStorage<String> restarted = open(mode);
        try {
            assertEquals("must-survive", restarted.get("table").orElseThrow().get("pending"));
        } finally {
            restarted.shutdown();
        }
    }

    private PartitionedFileStorage<String> open(PartitionedFileStorage.Mode mode) {
        PartitionedFileStorage<String> backend = new PartitionedFileStorage<>(directory,
                (Path) null, String.class, 1, mode, 3_600_000);
        backend.load();
        return backend;
    }

    private Map<String, String> files() throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (Files.exists(directory)) {
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path file : paths.filter(Files::isRegularFile).toList()) {
                    files.put(directory.relativize(file).toString(), HexFormat.of().formatHex(Files.readAllBytes(file)));
                }
            }
        }
        return files;
    }
}
