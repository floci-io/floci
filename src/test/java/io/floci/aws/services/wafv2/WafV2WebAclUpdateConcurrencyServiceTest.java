package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.WebAcl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two updates holding one lock token must not both succeed. */
class WafV2WebAclUpdateConcurrencyServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final CountDownLatch writing = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newFixedThreadPool(2);

    @AfterEach
    void stopThreads() {
        finish.countDown();
        threads.shutdownNow();
    }

    @Test
    void aSecondUpdateWithTheSameLockTokenWaitsAndIsRefused() throws Exception {
        WafV2Service service = service();
        WebAcl acl = service.createWebAcl(new WebAcl(), "REGIONAL", "acl", REGION);
        String lockToken = acl.getLockToken();
        WebAcl first = new WebAcl() {
            @Override
            public String getDescription() {
                pause();
                return "first";
            }
        };

        CompletableFuture<String> winner = CompletableFuture.supplyAsync(() ->
                service.updateWebAcl(first, "REGIONAL", acl.getId(), "acl", lockToken), threads);
        assertTrue(writing.await(10, TimeUnit.SECONDS));
        AtomicReference<Thread> second = new AtomicReference<>();
        CompletableFuture<String> loser = CompletableFuture.supplyAsync(() -> {
            second.set(Thread.currentThread());
            return service.updateWebAcl(new WebAcl(), "REGIONAL", acl.getId(), "acl", lockToken);
        }, threads);

        awaitBlockedOrDone(second, loser);
        assertFalse(loser.isDone());
        finish.countDown();
        winner.get(10, TimeUnit.SECONDS);
        ExecutionException refused = assertThrows(ExecutionException.class, () -> loser.get(10, TimeUnit.SECONDS));
        assertEquals("WAFOptimisticLockException", ((AwsException) refused.getCause()).getErrorCode());
    }

    private void pause() {
        writing.countDown();
        try {
            if (!finish.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the paused write was never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static WafV2Service service() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        return new WafV2Service(storageFactory, new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper());
    }
}
