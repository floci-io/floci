package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.storage.StorageSettings;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Where a run that keeps a service's records in memory puts the files that go with them. They end with the run, while
 * another run can have kept records and files in the service's directory. So this one writes and deletes only in a
 * directory of its own inside it, {@code @memory/<n>}: the first one that no running Floci has locked. What an earlier
 * run in memory left there belongs to nobody any more. Where this run can lock none, its directory has a random name
 * instead, which no other run has.
 */
@ApplicationScoped
public class MemoryRunDirectory {

    /** No service names a directory like this: account IDs, function names and services have no {@code @}. */
    static final String NAME = "@memory";

    private static final Logger LOG = Logger.getLogger(MemoryRunDirectory.class);
    private static final int MOST = 1000;
    /** By the service's directory, for as long as the process runs. */
    private static final Map<Path, Claim> CLAIMS = new ConcurrentHashMap<>();

    /** {@code lock} is null where the filesystem has none. */
    private record Claim(String name, FileChannel lock) {
    }

    /** {@code kept} for a run that keeps the service's records, else this run's own directory in it. */
    public static Path of(Path kept, boolean inMemory) {
        if (!inMemory) {
            return kept;
        }
        Path all = kept.resolve(NAME);
        return all.resolve(CLAIMS.computeIfAbsent(kept.toAbsolutePath().normalize(), key -> claim(all)).name());
    }

    /** As {@link #of}, but empty while no run in memory has put anything there: a look for files then creates none. */
    public static Optional<Path> existing(Path kept, boolean inMemory) {
        return !inMemory || Files.isDirectory(kept.resolve(NAME)) ? Optional.of(of(kept, inMemory)) : Optional.empty();
    }

    /** Whether a service keeps its records in memory, in {@code own} as its own storage mode if it has one. */
    public static boolean inMemory(EmulatorConfig config, Optional<String> own) {
        return StorageSettings.MEMORY.equals(own.orElseGet(() -> config.storage().mode()));
    }

    /**
     * Where to read a file from: {@code own}, a place in this run's directory, if the file is there, as {@code holds}
     * tells, else {@code kept}, the same place in the service's directory. In memory mode a seeded record names a file
     * that another run keeps.
     */
    public static Path readFrom(Path own, Path kept, Predicate<Path> holds) {
        return holds.test(own) ? own : kept;
    }

    /** Another application in this process, as in tests, can have the directories then. */
    void release(@Observes @Priority(Interceptor.Priority.PLATFORM_AFTER) ShutdownEvent ignored) {
        CLAIMS.values().removeIf(claim -> {
            close(claim.lock());
            return true;
        });
    }

    private static Claim claim(Path all) {
        try {
            Files.createDirectories(all);
            for (int number = 1; number <= MOST; number++) {
                FileChannel channel = FileChannel.open(all.resolve(number + ".lock"), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE);
                if (locked(channel)) {
                    return new Claim(String.valueOf(number), channel);
                }
            }
            throw new IOException("the first " + MOST + " are locked");
        } catch (IOException e) {
            String name = UUID.randomUUID().toString();
            LOG.warnv("Floci cannot lock a directory in {0}: {1}. This run uses {2} there and no later one does.",
                    all, e.getMessage(), name);
            return new Claim(name, null);
        }
    }

    /** Whether this process has the lock now; {@code channel} is closed otherwise. */
    private static boolean locked(FileChannel channel) throws IOException {
        FileLock lock = null;
        try {
            lock = channel.tryLock();
            return lock != null;
        } catch (OverlappingFileLockException e) {
            // Another application in this process has it.
            return false;
        } finally {
            if (lock == null) {
                close(channel);
            }
        }
    }

    private static void close(FileChannel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (IOException e) {
            LOG.debugv("Could not close a lock file: {0}", e.getMessage());
        }
    }
}
