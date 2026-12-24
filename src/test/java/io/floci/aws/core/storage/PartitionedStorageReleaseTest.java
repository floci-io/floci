package io.floci.aws.core.storage;

import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    @ParameterizedTest
    @EnumSource(value = PartitionedFileStorage.Mode.class, names = {"PERIODIC", "JOURNAL"})
    void releaseStopsRegisteredPartitionedWorkers(PartitionedFileStorage.Mode mode) {
        StorageFactory factory = new StorageFactory(new Settings(directory));
        PartitionedFileStorage<String> backend = new PartitionedFileStorage<>(directory.resolve("items"),
                (Path) null, String.class, 1, mode, 3_600_000);
        try {
            factory.register(directory.resolve("items"), () -> backend, PartitionedFileStorage::shutdown);
            factory.releaseDataDirectory();
            assertTrue(backend.workersStopped(),
                    "partitioned scheduler still runs immediately after release; factory workersStopped="
                            + factory.workersStopped());
        } finally {
            backend.shutdown();
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @EnumSource(value = PartitionedFileStorage.Mode.class, names = {"PERIODIC", "JOURNAL"})
    void failedLoadStopsRegisteredPartitionedWorkers(PartitionedFileStorage.Mode mode) {
        StorageFactory factory = new StorageFactory(new Settings(directory));
        IllegalStateException injected = new IllegalStateException("injected load failure");
        PartitionedFileStorage<String> backend = new PartitionedFileStorage<>(directory.resolve("items"),
                (Path) null, String.class, 1, mode, 3_600_000) {
            @Override
            public void load() {
                throw injected;
            }
        };
        try {
            assertSame(injected, assertThrows(IllegalStateException.class,
                    () -> factory.register(directory.resolve("items"), () -> backend,
                            PartitionedFileStorage::shutdown)));
            assertTrue(backend.workersStopped(),
                    "failed partitioned load leaves scheduler alive; factory workersStopped="
                            + factory.workersStopped());
        } finally {
            backend.shutdown();
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @MethodSource("durableMutations")
    void concurrentReleaseCannotReportAnUnwrittenMutationAsDurable(PartitionedFileStorage.Mode mode,
                                                                   String operation) throws Exception {
        PartitionedFileStorage<String> backend = open(mode);
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            backend.put("table", Map.of("seed", "value", "other", "retained"));
            backend.flush();
            Map<String, String> before = files();
            if (mode == PartitionedFileStorage.Mode.JOURNAL) {
                backend.setBeforeJournalWrite(path -> { throw new IOException("injected append failure"); });
            }
            backend.setBeforePersistChange(() -> {
                ready.countDown();
                await(resume);
            });
            Future<?> mutation = executor.submit(() -> {
                switch (operation) {
                    case "put" -> backend.put("table", Map.of("replacement", "pending"));
                    case "putEntry" -> backend.putEntry("table", "pending", "value");
                    case "delete" -> backend.delete("table");
                    case "removeEntry" -> backend.removeEntry("table", "seed");
                    default -> throw new IllegalArgumentException(operation);
                }
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS), "mutation did not reach its durability phase");
            assertTrue(backend.stopWorkers());
            assertEquals(before, files(), "release must not flush an unfinished mutation");
            resume.countDown();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> mutation.get(10, TimeUnit.SECONDS));
            assertInstanceOf(StorageException.class, failure.getCause());
            assertEquals(before, files(), "the released mutation must not write after reporting failure");
        } finally {
            resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            backend.shutdown();
        }
    }

    private static Stream<Arguments> durableMutations() {
        return Stream.of(PartitionedFileStorage.Mode.SYNC, PartitionedFileStorage.Mode.JOURNAL)
                .flatMap(mode -> Stream.of("put", "putEntry", "delete", "removeEntry")
                        .map(operation -> Arguments.of(mode, operation)));
    }

    @Test
    void gracefulShutdownReportsIncompleteWorkerCleanup() {
        AtomicBoolean cleanupFails = new AtomicBoolean(true);
        PartitionedFileStorage<String> backend = new PartitionedFileStorage<>(directory,
                (Path) null, String.class, 1, PartitionedFileStorage.Mode.PERIODIC, 3_600_000) {
            @Override
            public boolean stopWorkers() {
                return !cleanupFails.get() && super.stopWorkers();
            }
        };
        try {
            backend.load();
            assertThrows(StorageException.class, backend::shutdown);
        } finally {
            cleanupFails.set(false);
            backend.shutdown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "timed out waiting for the test to resume");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private record Settings(Path directory) implements StorageSettings {
        @Override
        public String persistentPath() {
            return directory.toString();
        }

        @Override
        public String mode() {
            return "hybrid";
        }

        @Override
        public long walCompactionIntervalMs() {
            return 3_600_000;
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
