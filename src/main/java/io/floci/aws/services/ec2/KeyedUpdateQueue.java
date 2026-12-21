package io.floci.aws.services.ec2;

import org.jboss.logging.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Runs the route updates of EC2 instances or VPC address relays one at a time, on one daemon thread started by the
 * first update, so a service that never has one starts no thread. An update queued for a key that already has one
 * waiting is left to that one, which reads what it updates as it runs, not as it was queued.
 */
final class KeyedUpdateQueue {

    private static final Logger LOG = Logger.getLogger(KeyedUpdateQueue.class);

    private final String threadName;
    private final String subject;
    /** Keys an update is queued for; a change that finds one queued leaves it to that update. */
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private ExecutorService updates;
    private boolean closed;

    /**
     * @param threadName the name of the update thread
     * @param subject    what a key names, for the log: {@code EC2 instance}, {@code VPC address relay}
     */
    KeyedUpdateQueue(String threadName, String subject) {
        this.threadName = threadName;
        this.subject = subject;
    }

    /**
     * Queues {@code update} for {@code key}, unless one is already waiting for it. Once the queue is closed, the
     * update is dropped and logged.
     */
    void queue(String key, Runnable update) {
        if (!queued.add(key)) {
            return;
        }
        try {
            updates().execute(() -> {
                queued.remove(key);
                update.run();
            });
        } catch (RejectedExecutionException e) {
            queued.remove(key);
            LOG.warnv("Could not update the routes of {0} {1}: {2}", subject, key, e.getMessage());
        }
    }

    /** Waits until the updates queued so far have run; for tests. */
    void awaitUpdates() throws Exception {
        updates().submit(() -> { }).get(60, TimeUnit.SECONDS);
    }

    /** Stops the update thread, and keeps one from starting; no update runs after. */
    synchronized void close() {
        closed = true;
        if (updates != null) {
            updates.shutdownNow();
        }
    }

    private synchronized ExecutorService updates() {
        if (closed) {
            throw new RejectedExecutionException(subject + " route updates are stopped");
        }
        if (updates == null) {
            updates = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, threadName);
                thread.setDaemon(true);
                return thread;
            });
        }
        return updates;
    }
}
