package io.floci.aws.services.redshift.spectrum;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExternalCatalogLocksTest {

    private static final String CATALOG_CHAIN = "arn:aws:iam::%s:role/R,arn:aws:iam::111122223333:role/Catalog";

    private final AtomicReference<String> region = new AtomicReference<>("us-east-1");
    private final ExternalCatalogLocks locks = new ExternalCatalogLocks(region::get, Duration.ofMillis(50));

    @Test
    void clustersOfDifferentAccountsShareTheLockOfOneCatalogDatabase() throws Exception {
        try (ExternalCatalogLocks.Guard ignored = locks.write(binding("000000000000", "Sales"))) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> readElsewhere(binding("222233334444", "sales")));

            assertEquals("58030", assertInstanceOf(SpectrumReadException.class, failure.getCause()).sqlState());
        }
    }

    @Test
    void theSameDatabaseNameInAnotherRegionDoesNotBlock() throws Exception {
        try (ExternalCatalogLocks.Guard ignored = locks.write(binding("000000000000", "sales"))) {
            region.set("eu-west-1");

            readElsewhere(binding("222233334444", "sales"));
        }
    }

    /** Takes the lock as a transaction on another connection does, which gives up after the timeout. */
    private void readElsewhere(ExternalSchemaBinding binding) throws Exception {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> read = executor.submit(() -> locks.read(binding, true).close());
            read.get(5, TimeUnit.SECONDS);
        }
    }

    private static ExternalSchemaBinding binding(String clusterAccount, String database) {
        return new ExternalSchemaBinding(clusterAccount, clusterAccount + ":c", "dev", "lake", database,
                CATALOG_CHAIN.formatted(clusterAccount));
    }
}
