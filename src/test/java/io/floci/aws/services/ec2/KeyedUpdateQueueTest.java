package io.floci.aws.services.ec2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The update queue shared by {@link Ec2InstanceRoutes} and {@link VpcAddressRelayRoutes}: one waiting update per key,
 * and nothing run once it is closed.
 */
class KeyedUpdateQueueTest {

    private final KeyedUpdateQueue queue = new KeyedUpdateQueue("keyed-update-queue-test", "test");

    @AfterEach
    void tearDown() {
        queue.close();
    }

    @Test
    void anUpdateQueuedForAKeyWithOneWaitingIsLeftToThatOne() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> ran = new CopyOnWriteArrayList<>();
        queue.queue("busy", () -> {
            running.countDown();
            await(release);
        });
        assertTrue(running.await(10, TimeUnit.SECONDS));

        queue.queue("a", () -> ran.add("a1"));
        queue.queue("a", () -> ran.add("a2"));
        queue.queue("b", () -> ran.add("b1"));
        release.countDown();
        queue.awaitUpdates();

        assertEquals(List.of("a1", "b1"), ran);

        queue.queue("a", () -> ran.add("a3"));
        queue.awaitUpdates();

        assertEquals(List.of("a1", "b1", "a3"), ran);
    }

    @Test
    void aClosedQueueDropsUpdatesWithoutThrowing() {
        List<String> ran = new CopyOnWriteArrayList<>();
        queue.close();

        queue.queue("a", () -> ran.add("a"));

        assertThrows(RejectedExecutionException.class, queue::awaitUpdates);
        assertEquals(List.of(), ran);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
