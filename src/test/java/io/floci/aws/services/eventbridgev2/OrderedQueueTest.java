package io.floci.aws.services.eventbridgev2;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderedQueueTest {

    @Test
    void drain_worksOffItemsInTheOrderAdded() {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        queue.addAll(List.of(1, 2, 3));
        queue.addAll(List.of(4, 5));
        List<Integer> seen = new ArrayList<>();

        queue.drain(seen::add);

        assertEquals(List.of(1, 2, 3, 4, 5), seen);
        assertEquals(0, queue.size());
    }

    @Test
    void isBusy_isTrueWhileItemsWaitAndFalseOnceTheyAreWorkedOff() {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        assertFalse(queue.isBusy());
        queue.addAll(List.of(1));
        assertTrue(queue.isBusy());

        queue.drain(item -> { });

        assertFalse(queue.isBusy());
    }

    @Test
    void isBusy_isTrueWhileABackgroundWorkerRunsTheLastItem() throws InterruptedException {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        queue.addAll(List.of(1));

        queue.drainInBackground(item -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "test");
        assertTrue(entered.await(10, TimeUnit.SECONDS));

        assertEquals(0, queue.size());
        assertTrue(queue.isBusy());
        release.countDown();
        await().atMost(10, TimeUnit.SECONDS).until(() -> !queue.isBusy());
    }

    @Test
    void drain_fromTwoThreads_neverRunsTwoWorkersAtOnce() throws InterruptedException {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        for (int i = 0; i < 200; i++) {
            queue.addAll(List.of(i));
        }
        AtomicInteger running = new AtomicInteger();
        AtomicInteger highest = new AtomicInteger();
        List<Integer> seen = Collections.synchronizedList(new ArrayList<>());
        Thread first = Thread.ofVirtual().start(() -> queue.drain(item -> work(item, running, highest, seen)));
        Thread second = Thread.ofVirtual().start(() -> queue.drain(item -> work(item, running, highest, seen)));

        first.join(10_000);
        second.join(10_000);

        assertEquals(1, highest.get());
        assertEquals(200, seen.size());
        for (int i = 0; i < 200; i++) {
            assertEquals(i, seen.get(i));
        }
    }

    @Test
    void drainInBackground_runsOneWorkerAtATimeAndLosesNoItem() {
        OrderedQueue<int[]> queue = new OrderedQueue<>();
        int producers = 4;
        int perProducer = 250;
        AtomicInteger running = new AtomicInteger();
        AtomicInteger highest = new AtomicInteger();
        List<int[]> seen = Collections.synchronizedList(new ArrayList<>());
        for (int producer = 0; producer < producers; producer++) {
            int id = producer;
            Thread.ofVirtual().start(() -> {
                for (int n = 0; n < perProducer; n++) {
                    queue.addAll(List.of(new int[] {id, n}));
                    queue.drainInBackground(item -> {
                        highest.accumulateAndGet(running.incrementAndGet(), Math::max);
                        seen.add(item);
                        running.decrementAndGet();
                    }, "ordered-queue-test");
                }
            });
        }

        await().atMost(20, TimeUnit.SECONDS).until(() -> seen.size() == producers * perProducer);

        assertEquals(1, highest.get());
        int[] next = new int[producers];
        synchronized (seen) {
            for (int[] item : seen) {
                assertEquals(next[item[0]]++, item[1]);
            }
        }
    }

    @Test
    void clear_dropsTheWaitingItems() {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        queue.addAll(List.of(1, 2, 3));

        queue.clear();

        List<Integer> seen = new ArrayList<>();
        queue.drain(seen::add);
        assertEquals(0, queue.size());
        assertTrue(seen.isEmpty());
    }

    @Test
    void clear_whileAWorkerIsBusy_letsItFinishAndRunsNothingAfter() {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        List<Integer> seen = Collections.synchronizedList(new ArrayList<>());
        queue.addAll(List.of(1, 2, 3));
        queue.drainInBackground(item -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            seen.add(item);
        }, "ordered-queue-test");
        await().atMost(5, TimeUnit.SECONDS).until(() -> entered.getCount() == 0);

        queue.clear();

        assertEquals(0, queue.size());
        release.countDown();
        await().atMost(5, TimeUnit.SECONDS).until(() -> seen.size() == 1);
        assertEquals(List.of(1), seen);
    }

    @Test
    void close_dropsTheWaitingItemsAndMarksTheQueueClosed() {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        queue.addAll(List.of(1, 2, 3));
        assertFalse(queue.isClosed());

        queue.close();

        assertTrue(queue.isClosed());
        assertEquals(0, queue.size());
    }

    @Test
    void awaitClosed_returnsEarlyOnceClosed() throws InterruptedException {
        OrderedQueue<Integer> queue = new OrderedQueue<>();
        CountDownLatch started = new CountDownLatch(1);
        List<Boolean> results = Collections.synchronizedList(new ArrayList<>());
        Thread waiter = Thread.ofVirtual().start(() -> {
            started.countDown();
            try {
                results.add(queue.awaitClosed(Duration.ofHours(1)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        queue.close();

        waiter.join(10_000);
        assertEquals(List.of(true), results);
        assertTrue(queue.awaitClosed(Duration.ofHours(1)));
    }

    @Test
    void awaitClosed_returnsFalseAfterTheTimeoutWhenNotClosed() throws InterruptedException {
        OrderedQueue<Integer> queue = new OrderedQueue<>();

        assertFalse(queue.awaitClosed(Duration.ofMillis(20)));
        assertFalse(queue.isClosed());
    }

    private static void work(int item, AtomicInteger running, AtomicInteger highest, List<Integer> seen) {
        highest.accumulateAndGet(running.incrementAndGet(), Math::max);
        LockSupport.parkNanos(1_000);
        seen.add(item);
        running.decrementAndGet();
    }
}
