package io.floci.aws.core.common.docker;

import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lazily starts, health-checks, and reuses one container per arbitrary key. Pulled out of
 * {@code VerdaccioSidecarManager} (one Verdaccio container per CodeArtifact npm repository) since
 * that lifecycle logic (map of running containers, per-key start lock so concurrent first-use of
 * two different keys never blocks on each other, health poll, restart-on-unhealthy, stop-all on
 * shutdown) has nothing Verdaccio-specific in it; only how to actually build and start a container
 * for a given key does. {@code PypiserverSidecarManager} and {@code BagetterSidecarManager}
 * already reuse this directly instead of re-deriving the same map/lock/poll skeleton; a future
 * per-repository sidecar for a new format can do the same.
 *
 * <p>Callers own the health-check path and the actual container creation (image, config, env),
 * supplied per call since those are exactly the format-specific parts.
 */
public class PerKeyContainerPool {

    private static final Logger LOG = Logger.getLogger(PerKeyContainerPool.class);

    /** What a {@link Starter} hands back once its container is created and started. */
    public record StartedContainer(String containerId, String baseUrl) {}

    /** Builds and starts a fresh container for the key {@link #ensureReady} was called with. */
    @FunctionalInterface
    public interface Starter {
        StartedContainer start();
    }

    private final ContainerLifecycleManager lifecycleManager;
    private final String healthPath;
    private final ConcurrentHashMap<String, StartedContainer> containers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> startLocks = new ConcurrentHashMap<>();
    /**
     * Bumped by every {@link #stopAll()}. {@link #ensureReady} reads it before and after starting
     * a container: {@code stopAll()} takes no per-key lock (it has no single key to take), so it
     * cannot see a container that only starts registering itself after {@code stopAll()} already
     * iterated the map. A changed generation is how a start still notices that a teardown happened
     * while it was building, so it can stop what it just started instead of leaving it running with
     * nothing left able to ever stop it again.
     */
    private final AtomicLong generation = new AtomicLong();
    private volatile boolean refusingStarts;
    private final ConcurrentHashMap<String, Integer> activeUses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<StartedContainer>> retiredContainers = new ConcurrentHashMap<>();

    /** Protects every container observed during an admitted use, including an unhealthy predecessor. */
    public void beginUse(String key) {
        activeUses.merge(key, 1, Integer::sum);
    }

    /** Releases a use and removes retired containers once the last admitted use has finished. */
    public void endUse(String key) {
        Object lock = startLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            AtomicBoolean drained = new AtomicBoolean();
            activeUses.compute(key, (k, active) -> {
                if (active == null) {
                    throw new IllegalStateException("No active container use for key " + key);
                }
                drained.set(active == 1);
                return active == 1 ? null : active - 1;
            });
            if (drained.get()) {
                stopRetired(key, true);
            }
        }
    }

    private void stopRetired(String key, boolean strict) {
        List<StartedContainer> retired = retiredContainers.get(key);
        if (retired == null) {
            return;
        }
        RuntimeException failure = null;
        for (StartedContainer container : List.copyOf(retired)) {
            try {
                lifecycleManager.stopAndRemoveStrict(container.containerId(), null);
                retired.remove(container);
            } catch (RuntimeException e) {
                if (strict) {
                    failure = accumulateFailure(failure, e);
                } else {
                    LOG.warnv(e, "Could not remove retired sidecar container {0} for key {1}; cleanup can retry",
                            container.containerId(), key);
                }
            }
        }
        if (retired.isEmpty()) {
            retiredContainers.remove(key, retired);
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static RuntimeException accumulateFailure(RuntimeException failure, RuntimeException next) {
        if (failure == null) {
            return next;
        }
        if (failure != next) {
            failure.addSuppressed(next);
        }
        return failure;
    }

    /**
     * @param healthPath path (e.g. {@code /-/ping}) appended to a container's base URL to probe
     *                   readiness; expected to return HTTP 200 once the container can serve
     */
    public PerKeyContainerPool(ContainerLifecycleManager lifecycleManager, String healthPath) {
        this.lifecycleManager = lifecycleManager;
        this.healthPath = healthPath;
    }

    /**
     * Makes every later {@link #ensureReady} that would start a container fail instead. For process
     * shutdown: a container started after the final stop would have nothing left to stop it. A start
     * already past the check is still caught by the generation bump of that final stop.
     */
    public void refuseNewStarts() {
        refusingStarts = true;
    }

    /**
     * Base URL of a ready container for {@code key}, starting one via {@code starter} if this is
     * the first use or the previous container is no longer healthy. Concurrent calls for
     * different keys never block on each other; concurrent calls for the same key serialize so
     * only one container is ever started for it.
     */
    public String ensureReady(String key, Starter starter) {
        StartedContainer existing = containers.get(key);
        if (existing != null && SidecarHealthHelper.probeHealth(existing.baseUrl(), healthPath)) {
            return existing.baseUrl();
        }
        Object lock = startLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            existing = containers.get(key);
            if (existing != null && SidecarHealthHelper.probeHealth(existing.baseUrl(), healthPath)) {
                return existing.baseUrl();
            }
            if (existing != null) {
                LOG.warnv("Sidecar container for key {0} is no longer healthy; restarting it", key);
                StartedContainer predecessor = existing;
                AtomicBoolean retained = new AtomicBoolean();
                // Admission and detachment share a short map operation, never startup or Docker I/O.
                // A use admitted after detachment cannot discover the predecessor in containers.
                activeUses.compute(key, (k, active) -> {
                    retained.set(active != null);
                    if (active != null) {
                        retiredContainers.computeIfAbsent(key, unused -> new ArrayList<>()).add(predecessor);
                    }
                    containers.remove(key, predecessor);
                    return active;
                });
                if (!retained.get()) {
                    lifecycleManager.stopAndRemove(existing.containerId(), null);
                }
            }
            // The generation is read before the refusal check, so a start that passes the check just
            // before a shutdown sets the flag always sees that shutdown's later generation bump.
            long startedGeneration = generation.get();
            if (refusingStarts) {
                throw new IllegalStateException("Sidecar pool is shutting down; not starting a container for key "
                        + key);
            }
            StartedContainer started = starter.start();
            // Registered before checking the generation, not after: checking first and only then
            // registering leaves a gap between the two where a concurrent stopAll() can run and
            // see nothing (this container isn't in the map yet) without the generation bump alone
            // catching it either, since that only tells this call a reset happened, not whether
            // stopAll()'s own sweep already passed the point where it could have found this
            // container. Registering first means stopAll() either sees it in the map and stops it,
            // or runs entirely before this put and gets caught by the generation check below;
            // there is no window where neither happens.
            containers.put(key, started);
            if (generation.get() != startedGeneration) {
                // A stopAll() ran while this container was being built and may have already swept
                // past this key (its forEach found nothing, since the put above hadn't happened
                // yet) before clearing the map out from under this registration. Remove and stop
                // it directly rather than trust the map state, which that same stopAll() may have
                // already cleared.
                LOG.warnv("Sidecar pool was reset while starting a container for key {0}; stopping it", key);
                containers.remove(key);
                lifecycleManager.stopAndRemove(started.containerId(), null);
                throw new IllegalStateException("Sidecar pool was reset while starting a container for key " + key);
            }
            SidecarHealthHelper.waitForHealth(started.baseUrl(), healthPath);
            return started.baseUrl();
        }
    }

    /**
     * Whether a container for {@code key} is currently tracked by this pool, without starting one
     * for a key that has none: a plain map read, never {@link #ensureReady}'s own health probe or
     * {@code Starter} call. For a caller that only wants to ask an already-running container
     * something (whether it holds any content worth enumerating, say) and must not provision a
     * brand-new one just to find out it has nothing.
     */
    public boolean isTracked(String key) {
        return containers.containsKey(key) || retiredContainers.containsKey(key);
    }

    /**
     * Stops and removes the container for one key, if one was ever started. No-op otherwise.
     * Shares {@link #ensureReady}'s per-key lock so a stop racing a concurrent first-use of the
     * same key serializes against it, instead of running between the moment that start commits to
     * a container and the moment it becomes visible here: without the shared lock, a stop that
     * finds nothing to remove could be immediately followed by that start's own container
     * registration, orphaning it since nothing calls stop for the key again.
     */
    public void stopContainer(String key) {
        stopContainer(key, false);
    }

    /** Stops one key only after Docker confirms that its container is gone. */
    public void stopContainerStrict(String key) {
        stopContainer(key, true);
    }

    private void stopContainer(String key, boolean strict) {
        if (key == null) {
            return;
        }
        Object lock = startLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            RuntimeException failure = null;
            try {
                stopRetired(key, strict);
            } catch (RuntimeException e) {
                failure = e;
            }
            StartedContainer container = containers.get(key);
            if (container != null) {
                try {
                    if (strict) {
                        lifecycleManager.stopAndRemoveStrict(container.containerId(), null);
                    } else {
                        lifecycleManager.stopAndRemove(container.containerId(), null);
                    }
                    containers.remove(key, container);
                } catch (RuntimeException e) {
                    failure = accumulateFailure(failure, e);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** Stops and removes every container this pool has started, then forgets them all. */
    public void stopAll() {
        generation.incrementAndGet();
        for (String key : List.copyOf(retiredContainers.keySet())) {
            Object lock = startLocks.computeIfAbsent(key, k -> new Object());
            synchronized (lock) {
                try {
                    stopRetired(key, false);
                } catch (RuntimeException e) {
                    LOG.debugv(e, "Failed to stop retired sidecar containers for key {0}", key);
                }
            }
        }
        if (containers.isEmpty()) {
            return;
        }
        LOG.infov("Stopping {0} pooled sidecar container(s)", containers.size());
        containers.forEach((key, container) -> {
            try {
                lifecycleManager.stopAndRemove(container.containerId(), null);
            } catch (Exception e) {
                LOG.debugv(e, "Failed to stop pooled sidecar container for key {0}", key);
            }
        });
        containers.clear();
    }

    /** Stops unprotected containers, retaining failed removals for a later teardown retry. */
    public void stopAllStrictExcept(Set<String> protectedKeys) {
        generation.incrementAndGet();
        RuntimeException failure = null;
        Set<String> keys = ConcurrentHashMap.newKeySet();
        keys.addAll(containers.keySet());
        keys.addAll(retiredContainers.keySet());
        for (String key : keys) {
            if (protectedKeys.contains(key)) {
                continue;
            }
            try {
                stopContainerStrict(key);
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
