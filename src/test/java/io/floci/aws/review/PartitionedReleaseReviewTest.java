package io.floci.aws.review;

import io.floci.aws.core.storage.PartitionedFileStorage;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PartitionedReleaseReviewTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @EnumSource(value = PartitionedFileStorage.Mode.class, names = {"PERIODIC", "JOURNAL"})
    void releaseStopsRegisteredPartitionedWorkers(PartitionedFileStorage.Mode mode) throws Exception {
        StorageFactory factory = new StorageFactory(new Settings(directory));
        PartitionedFileStorage<String> backend = new PartitionedFileStorage<>(directory.resolve("items"),
                (Path) null, String.class, 1, mode, 3_600_000);
        try {
            factory.register(directory.resolve("items"), () -> backend, PartitionedFileStorage::shutdown);
            factory.releaseDataDirectory();
            factory.shutdownAll();
            assertTrue(scheduler(backend).isTerminated(),
                    "partitioned scheduler still runs after release/shutdown; factory workersStopped="
                            + factory.workersStopped());
        } finally {
            backend.shutdown();
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @EnumSource(value = PartitionedFileStorage.Mode.class, names = {"PERIODIC", "JOURNAL"})
    void failedLoadStopsRegisteredPartitionedWorkers(PartitionedFileStorage.Mode mode) throws Exception {
        StorageFactory factory = new StorageFactory(new Settings(directory));
        IllegalStateException injected = new IllegalStateException("review load failure");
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
            factory.releaseDataDirectory();
            assertTrue(scheduler(backend).isTerminated(),
                    "failed partitioned load leaves scheduler alive; factory workersStopped="
                            + factory.workersStopped());
        } finally {
            backend.shutdown();
            factory.shutdownAll();
        }
    }

    private static ScheduledExecutorService scheduler(PartitionedFileStorage<?> backend) throws Exception {
        Field field = PartitionedFileStorage.class.getDeclaredField("scheduler");
        field.setAccessible(true);
        return (ScheduledExecutorService) field.get(backend);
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
}
