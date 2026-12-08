package io.floci.aws.core.common.concurrent;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;

import java.util.function.Supplier;

/**
 * Lets an emulator reset stop the background workers a service started before it, for a service whose start
 * request persists a job and hands it to a worker.
 *
 * <p>The service admits a job under its own admission lock with {@link #admit()}, which waits while a reset runs and
 * returns the generation the job belongs to. The worker runs inside {@link #run(Runnable)} and checks
 * {@link #isCurrent(int)} before each write. {@link #beforeReset()} moves to a new generation under the same lock, so
 * a job is either admitted before the reset and then abandoned by its stale generation, or admitted after it, and then
 * waits for the workers still inside a write. That wait is bounded, so a reset returns even when a worker is wedged;
 * the write in flight can then land after the wipe, which is logged.
 */
public final class WorkerResetFence {

    private static final Logger LOG = Logger.getLogger(WorkerResetFence.class);

    /** What every worker wait in Floci uses; per-service deadlines add up, since a reset walks every service. */
    public static final long DRAIN_TIMEOUT_MILLIS = 5_000L;
    private static final long ADMISSION_WAIT_MILLIS = 30_000L;

    private final Object admissionLock;
    private final String workerName;
    private final Supplier<AwsException> refusal;
    private final long drainTimeoutMillis;
    private final Object workerMonitor = new Object();
    // Written under admissionLock; read without it, since workers check it before every write.
    private volatile int generation;
    // Guarded by admissionLock.
    private boolean resetting;
    // Guarded by workerMonitor.
    private int activeWorkers;

    /**
     * @param admissionLock the lock the service persists and dispatches a job under
     * @param workerName    names the workers in the log, as in "SES import"
     * @param refusal       the error a start gets when a reset outlasts its wait
     */
    public WorkerResetFence(Object admissionLock, String workerName, Supplier<AwsException> refusal) {
        this(admissionLock, workerName, refusal, DRAIN_TIMEOUT_MILLIS);
    }

    public WorkerResetFence(Object admissionLock, String workerName, Supplier<AwsException> refusal,
                            long drainTimeoutMillis) {
        this.admissionLock = admissionLock;
        this.workerName = workerName;
        this.refusal = refusal;
        this.drainTimeoutMillis = drainTimeoutMillis;
    }

    /**
     * Called holding the admission lock, before the job is persisted. Waits for a reset in progress to finish, so the
     * wipe cannot race the job, and returns the generation its worker belongs to.
     */
    public int admit() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException("admit() must be called holding the admission lock");
        }
        long deadline = System.currentTimeMillis() + ADMISSION_WAIT_MILLIS;
        while (resetting) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                throw refusal.get();
            }
            try {
                admissionLock.wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw refusal.get();
            }
        }
        return generation;
    }

    /** False once a reset has begun after the job was admitted in {@code startedIn}. */
    public boolean isCurrent(int startedIn) {
        return generation == startedIn;
    }

    /** Runs a worker's body, counted so {@link #beforeReset()} can wait for it. */
    public void run(Runnable work) {
        synchronized (workerMonitor) {
            activeWorkers++;
        }
        try {
            work.run();
        } finally {
            synchronized (workerMonitor) {
                activeWorkers--;
                workerMonitor.notifyAll();
            }
        }
    }

    /** Moves to a new generation, holds new starts, and waits a bounded time for the running workers. */
    public void beforeReset() {
        synchronized (admissionLock) {
            resetting = true;
            generation++;
        }
        boolean interrupted = false;
        long deadline = System.currentTimeMillis() + drainTimeoutMillis;
        synchronized (workerMonitor) {
            while (activeWorkers > 0) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    LOG.warnv("{0} {1} worker(s) still running after {2}ms; a write in flight may land after the "
                            + "reset", activeWorkers, workerName, drainTimeoutMillis);
                    break;
                }
                try {
                    workerMonitor.wait(remaining);
                } catch (InterruptedException e) {
                    // Keep draining to the deadline; the interrupt is re-asserted on the way out.
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Lets the starts held by {@link #beforeReset()} through. */
    public void afterReset() {
        synchronized (admissionLock) {
            resetting = false;
            admissionLock.notifyAll();
        }
    }
}
