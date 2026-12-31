package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageSettings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * floci-core's {@link StorageSettings}: core's storage keys ({@code floci.storage.*}), with each service's mode and
 * flush interval resolved through {@link ServiceConfigAccess} as the service catalog sets them.
 */
public final class EmulatorStorageSettings extends ConfigStorageSettings {

    /** How the names of the store files start for the services that do not name them after their storage key. */
    private static final Map<String, String> OTHER_FILE_NAMES = Map.of(
            "cw", "cloudwatchmetrics",
            "cwlogs", "cloudwatchlogs",
            "emr-containers", "emrcontainers",
            "emr-serverless", "emrserverless",
            "payment-cryptography", "paymentcryptography");

    private final ServiceConfigAccess serviceConfigAccess;
    private volatile boolean seedsEnded;

    public EmulatorStorageSettings(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        super(config);
        this.serviceConfigAccess = serviceConfigAccess;
    }

    /** The service's mode as the catalog resolves it, falling back to {@link #mode()} for a key it does not know. */
    @Override
    public Optional<String> serviceMode(String service) {
        return Optional.of(serviceConfigAccess.storageMode(service));
    }

    /** The service's flush interval as the catalog resolves it, 5000 ms for a key it does not know. */
    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        return Optional.of(Duration.ofMillis(serviceConfigAccess.storageFlushInterval(service)));
    }

    /** Whether a store in memory reads its seed file as it opens. After a reset none does. */
    @Override
    public boolean memoryLoadOnStart() {
        return !seedsEnded && super.memoryLoadOnStart();
    }

    /** Lets the stores that open from now on start empty. The seed files stay for the next start. */
    void endSeeds() {
        seedsEnded = true;
    }

    /**
     * What lies in the data directory for the services that keep their state in memory. They write no store file, so a
     * run with another storage mode left it there, or it is a memory seed file. The directory of
     * {@link MemoryRunDirectory} counts by the global mode.
     */
    public Set<Path> filesOfServicesInMemory() {
        Path directory = Path.of(persistentPath());
        Path regional = directory.resolve(StorageFactory.REGIONAL_DIRECTORY);
        Set<Path> files = new HashSet<>();
        for (Path file : entries(directory)) {
            if (!file.equals(regional) && isInMemory(file.getFileName().toString())) {
                files.add(file);
            }
        }
        for (Path file : entries(regional)) {
            if (isInMemory(StorageFactory.regionalFile(file.getFileName().toString()))) {
                files.add(file);
            }
        }
        return files;
    }

    private boolean isInMemory(String file) {
        return StorageSettings.MEMORY.equals(modeOfFile(file));
    }

    /**
     * The mode of the service whose store file {@code name} is, which the start of the name tells. {@link #mode()} for
     * the services whose names tell nothing: they have no mode of their own.
     */
    String modeOfFile(String name) {
        Map<String, String> modes = new HashMap<>(serviceConfigAccess.storageModes());
        OTHER_FILE_NAMES.forEach((start, service) -> {
            if (modes.containsKey(service)) {
                modes.put(start, modes.get(service));
            }
        });
        // The longest one: "s3tables-table-buckets.json" is not S3's.
        return modes.entrySet().stream()
                .filter(service -> name.startsWith(service.getKey()))
                .max(Comparator.comparingInt(service -> service.getKey().length()))
                .map(Map.Entry::getValue)
                .orElseGet(this::mode);
    }

    private static List<Path> entries(Path directory) {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        } catch (IOException e) {
            throw new StorageException("Failed to list the stores in " + directory, e);
        }
    }
}
