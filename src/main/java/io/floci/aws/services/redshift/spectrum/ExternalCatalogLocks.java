package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.RegionResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/** Coordinates Spectrum catalog mutations with readers, including aliases of the same Glue database. */
@ApplicationScoped
public class ExternalCatalogLocks {
    private static final Duration DEFAULT_TRANSACTION_TIMEOUT = Duration.ofSeconds(30);

    private final Supplier<String> region;
    private final Duration transactionTimeout;
    private final Map<CatalogKey, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();

    @Inject
    public ExternalCatalogLocks(RegionResolver regionResolver) {
        this(regionResolver::getRegion, DEFAULT_TRANSACTION_TIMEOUT);
    }

    /** Locks for a single Region. */
    ExternalCatalogLocks() {
        this(DEFAULT_TRANSACTION_TIMEOUT);
    }

    /** Locks for a single Region. */
    ExternalCatalogLocks(Duration transactionTimeout) {
        this(() -> "", transactionTimeout);
    }

    ExternalCatalogLocks(Supplier<String> region, Duration transactionTimeout) {
        this.region = region;
        this.transactionTimeout = transactionTimeout;
    }

    public Guard read(ExternalSchemaBinding binding, boolean transactionOpen) {
        return acquire(binding, false, transactionOpen);
    }

    public Guard write(ExternalSchemaBinding binding) {
        return acquire(binding, true, false);
    }

    private Guard acquire(ExternalSchemaBinding binding, boolean write, boolean transactionOpen) {
        CatalogKey key = new CatalogKey(binding.catalogAccountId(), region.get(),
                binding.glueDatabase().toLowerCase(Locale.ROOT));
        ReentrantReadWriteLock catalog = locks.computeIfAbsent(key, ignored -> new ReentrantReadWriteLock(true));
        Lock lock = write ? catalog.writeLock() : catalog.readLock();
        try {
            if (transactionOpen) {
                if (!lock.tryLock(transactionTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                    throw new SpectrumReadException("58030", "Timed out waiting for external catalog access");
                }
            } else {
                lock.lockInterruptibly();
            }
            return new Guard(lock);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SpectrumReadException("58030", "Interrupted while waiting for external catalog access", exception);
        }
    }

    private record CatalogKey(String accountId, String region, String databaseName) { }

    public record Guard(Lock lock) implements AutoCloseable {
        @Override
        public void close() {
            lock.unlock();
        }
    }
}
