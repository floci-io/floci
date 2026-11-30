package io.floci.aws.services.eventbridgev2;

import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Items worked off in the order they were added, by one worker at a time. */
final class OrderedQueue<T> {

    private final Queue<T> pending = new ConcurrentLinkedQueue<>();
    private final ReentrantLock working = new ReentrantLock();
    private final AtomicBoolean scheduled = new AtomicBoolean();

    void addAll(Collection<? extends T> items) {
        pending.addAll(items);
    }

    /** Works off the queued items on the calling thread, holding the lock, until none is left. */
    void drain(Consumer<? super T> worker) {
        working.lock();
        try {
            T next;
            while ((next = pending.poll()) != null) {
                worker.accept(next);
            }
        } finally {
            working.unlock();
        }
    }

    /** Works off the queued items on a virtual thread, unless one is already scheduled for this queue. */
    void drainInBackground(Consumer<? super T> worker, String threadName) {
        if (!scheduled.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name(threadName).start(() -> {
            try {
                drain(worker);
            } finally {
                scheduled.set(false);
                // An item added after the last poll but before the flag cleared must not be stranded.
                if (!pending.isEmpty()) {
                    drainInBackground(worker, threadName);
                }
            }
        });
    }

    /** Drops the waiting items. An item a worker already took still finishes. */
    void clear() {
        pending.clear();
    }

    int size() {
        return pending.size();
    }
}
