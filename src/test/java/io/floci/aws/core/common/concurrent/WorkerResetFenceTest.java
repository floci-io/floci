package io.floci.aws.core.common.concurrent;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WorkerResetFenceTest {

    private final Object lock = new Object();
    private final WorkerResetFence fence = new WorkerResetFence(lock, "test",
            () -> new AwsException("ThrottlingException", "resetting", 400), 2_000L);

    @Test
    void aResetMakesAJobAdmittedBeforeItStale() {
        int startedIn;
        synchronized (lock) {
            startedIn = fence.admit();
        }
        assertTrue(fence.isCurrent(startedIn));

        fence.beforeReset();
        fence.afterReset();

        assertFalse(fence.isCurrent(startedIn));
        synchronized (lock) {
            assertTrue(fence.isCurrent(fence.admit()));
        }
    }

    @Test
    void admitRequiresTheAdmissionLock() {
        assertThrows(IllegalStateException.class, fence::admit);
    }

    @Test
    void aResetWaitsForARunningWorker() throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Thread worker = Thread.ofVirtual().start(() -> fence.run(() -> {
            running.countDown();
            awaitQuietly(release);
            finished.countDown();
        }));
        assertTrue(running.await(5, TimeUnit.SECONDS));

        Thread reset = Thread.ofVirtual().start(fence::beforeReset);
        // The reset is still draining while the worker runs.
        assertFalse(reset.join(Duration.ofMillis(100)));
        release.countDown();
        assertTrue(reset.join(Duration.ofSeconds(5)));
        assertEquals(0, finished.getCount());
        worker.join();
        fence.afterReset();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
