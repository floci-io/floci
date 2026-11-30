package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.docker.PerKeyContainerPool;
import org.jboss.logging.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps a repository's sidecar alive until every admitted use has completed. */
final class SidecarRepositoryLease {

    private static final Logger LOG = Logger.getLogger(SidecarRepositoryLease.class);

    private final String sidecarName;
    private final PerKeyContainerPool pool;
    private final ConcurrentHashMap<String, UseState> uses = new ConcurrentHashMap<>();
    private volatile boolean shuttingDown;

    private static final class UseState {
        private int active;
        private boolean releasing;
        private boolean stopping;
        private boolean stopped;
    }

    SidecarRepositoryLease(String sidecarName, PerKeyContainerPool pool) {
        this.sidecarName = sidecarName;
        this.pool = pool;
    }

    /**
     * Makes the next {@link #stopManagedContainers()} stop every container, even one with uses still
     * active. A reset or nuke keeps waiting for those uses (they can still finish), but once the process
     * exits nothing can end them, so a container left running then would outlive Floci. For the same
     * reason the pool starts no container from then on, not even for a use admitted before.
     */
    void beginShutdown() {
        shuttingDown = true;
        pool.refuseNewStarts();
    }

    void registerRepository(String repositoryId) {
        uses.putIfAbsent(repositoryId, new UseState());
    }

    void beginUse(String repositoryId) {
        UseState use = uses.get(repositoryId);
        if (use == null) {
            throw new IllegalStateException("No " + sidecarName + " repository lease for " + repositoryId);
        }
        synchronized (use) {
            if (use.releasing) {
                throw new IllegalStateException(sidecarName + " sidecar is being released for repository "
                        + repositoryId);
            }
            pool.beginUse(repositoryId);
            use.active++;
        }
    }

    void endUse(String repositoryId) {
        UseState use = uses.get(repositoryId);
        if (use == null) {
            throw new IllegalStateException("No " + sidecarName + " sidecar use for repository " + repositoryId);
        }
        boolean stoppedByShutdown;
        synchronized (use) {
            if (use.active == 0) {
                throw new IllegalStateException("No active " + sidecarName + " sidecar use for repository "
                        + repositoryId);
            }
            use.active--;
            stoppedByShutdown = use.stopped;
            if (stoppedByShutdown && use.active == 0) {
                uses.remove(repositoryId, use);
            }
        }
        if (stoppedByShutdown) {
            pool.endUse(repositoryId);
            return;
        }
        try {
            pool.endUse(repositoryId);
            stopIfUnused(repositoryId, use);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not stop {0} sidecar for repository {1} after its last use; "
                    + "teardown can retry cleanup.", sidecarName, repositoryId);
        }
    }

    void release(String repositoryId) {
        UseState use = uses.computeIfAbsent(repositoryId, key -> new UseState());
        synchronized (use) {
            use.releasing = true;
        }
        stopIfUnused(repositoryId, use);
    }

    private void stopIfUnused(String repositoryId, UseState use) {
        synchronized (use) {
            if (!use.releasing || use.active != 0 || use.stopping || use.stopped) {
                return;
            }
            use.stopping = true;
        }
        stop(repositoryId, use);
    }

    private void stopDespiteActiveUses(String repositoryId, UseState use) {
        synchronized (use) {
            if (use.stopping || use.stopped) {
                return;
            }
            use.stopping = true;
        }
        stop(repositoryId, use);
    }

    private void stop(String repositoryId, UseState use) {
        boolean stopped = false;
        try {
            // Not gated on isTracked, an unlocked read: the strict stop takes the key's start lock, so a
            // start still building its container is waited for and what it registers is stopped.
            pool.stopContainerStrict(repositoryId);
            stopped = true;
        } finally {
            synchronized (use) {
                use.stopped = stopped;
                use.stopping = false;
                if (stopped && use.active == 0) {
                    uses.remove(repositoryId, use);
                }
            }
        }
    }

    void stopManagedContainers() {
        RuntimeException[] failure = new RuntimeException[1];
        boolean force = shuttingDown;
        uses.forEach((id, use) -> {
            int active;
            synchronized (use) {
                use.releasing = true;
                active = use.active;
            }
            try {
                if (active != 0 && force) {
                    LOG.warnv("Stopping the {0} sidecar for repository {1} at shutdown with {2} use(s) still active.",
                            sidecarName, id, active);
                    stopDespiteActiveUses(id, use);
                } else {
                    if (active != 0) {
                        LOG.warnv("Leaving the {0} sidecar for repository {1} running: {2} use(s) still active. "
                                + "It stops when the last one ends.", sidecarName, id, active);
                    }
                    stopIfUnused(id, use);
                }
            } catch (RuntimeException e) {
                if (failure[0] == null) {
                    failure[0] = e;
                } else {
                    failure[0].addSuppressed(e);
                }
            }
        });
        try {
            pool.stopAllStrictExcept(Set.copyOf(uses.keySet()));
        } catch (RuntimeException e) {
            if (failure[0] == null) {
                failure[0] = e;
            } else {
                failure[0].addSuppressed(e);
            }
        }
        if (failure[0] != null) {
            throw failure[0];
        }
    }
}
