package io.floci.aws.core.common.docker;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import org.jboss.logging.Logger;

import java.net.BindException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * The listeners of a server Floci runs for the containers it starts, one per address, sharing one router, kept on the
 * addresses the server should listen on now: a network Floci joins gets one, a network it leaves loses its own. The
 * addresses come from {@code addresses}, read again whenever the resolver {@code membership} gives at start reports
 * Floci joining or leaving a network, and on {@link #sync}.
 *
 * <p>When Docker cannot tell which networks Floci is on ({@link NetworksUnreadable}), the addresses that do not depend
 * on it open and every listener stays: a failed read says nothing about which networks Floci left. The read is then
 * retried on its own, waiting {@link #FIRST_NETWORK_RETRY} and doubling up to {@link #LONGEST_NETWORK_RETRY}, until
 * one succeeds or the listeners stop. A listener that cannot bind its address is tried again the same way, so an
 * address another process held for a while is listened on once it is free.
 */
public final class NetworkListeners {

    private static final Logger LOG = Logger.getLogger(NetworkListeners.class);
    /** How soon to read Floci's Docker networks again after a failed read, doubling up to the longest wait. */
    public static final Duration FIRST_NETWORK_RETRY = Duration.ofSeconds(1);
    public static final Duration LONGEST_NETWORK_RETRY = Duration.ofSeconds(30);
    /** A listener after a close retries a refused bind this often, first after this wait, about 0.6 s in all. */
    private static final int REBIND_RETRIES = 6;
    private static final long FIRST_REBIND_WAIT_MILLIS = 10;

    private final Vertx vertx;
    private final String name;
    private final Supplier<List<String>> addresses;
    private final Supplier<CurrentContainerNetworkResolver> membershipSource;
    private final RetryTimer retryTimer;
    private final Runnable membershipListener = this::sync;
    /** Serializes {@link #sync}, so one reading older addresses cannot apply them after a newer one. */
    private final Object syncLock = new Object();

    /** The router the listeners share, set while they are started; guarded by this object's monitor. */
    private Router router;
    private int port;
    /** One listener per address, by address; guarded by this object's monitor. */
    private final Map<String, HttpServer> listeners = new LinkedHashMap<>();
    /** Closes still under way, by address, which a new listener there waits for; guarded by this object's monitor. */
    private final Map<String, Future<Void>> closing = new HashMap<>();
    /** Addresses a listener was closed on and none has listened on since; guarded by this object's monitor. */
    private final Set<String> closedSinceListening = new HashSet<>();
    private CurrentContainerNetworkResolver membership;
    /** Cancels the pending read of Floci's networks, null when none is pending; guarded by this object's monitor. */
    private Runnable pendingNetworkRetry;
    /** The wait before the pending read of Floci's networks; guarded by this object's monitor. */
    private Duration pendingNetworkRetryDelay;
    /** The wait before the next read of Floci's networks after a failed one; guarded by this object's monitor. */
    private Duration networkRetryDelay = FIRST_NETWORK_RETRY;
    /** The wait before the next sync after one that could not open a listener; guarded by this object's monitor. */
    private Duration bindRetryDelay = FIRST_NETWORK_RETRY;

    /**
     * Listeners for the server {@code name} names in their logs, on what {@code addresses} gives, which may refuse with
     * {@link NetworksUnreadable}; {@code membershipSource} gives at start the resolver to follow, or null for addresses
     * that never change; {@code retryTimer} schedules the retries of a failed network read, null meaning Vert.x timers.
     */
    public NetworkListeners(Vertx vertx, String name, Supplier<List<String>> addresses,
                            Supplier<CurrentContainerNetworkResolver> membershipSource, RetryTimer retryTimer) {
        this.vertx = vertx;
        this.name = name;
        this.addresses = addresses;
        this.membershipSource = membershipSource;
        this.retryTimer = retryTimer != null ? retryTimer : this::vertxTimer;
    }

    /**
     * Starts listening with {@code router} on {@code port} of each address, and following Floci's networks; as
     * {@link #sync}. Following starts before the addresses are read, so a network Floci joins meanwhile is not missed.
     */
    public CompletableFuture<Void> start(Router router, int port) {
        synchronized (this) {
            this.router = router;
            this.port = port;
            membership = membershipSource.get();
            if (membership != null) {
                membership.onMembershipChange(membershipListener);
            }
        }
        return sync();
    }

    /**
     * Opens a listener on each address now given and closes the rest. Completes when the new listeners listen,
     * exceptionally when one cannot or the addresses cannot be read, which is retried after a wait and at the next
     * change. Only a sync that opens every listener it wants clears the wait back to the shortest.
     */
    public CompletableFuture<Void> sync() {
        synchronized (syncLock) {
            synchronized (this) {
                if (router == null) {
                    return CompletableFuture.completedFuture(null);
                }
            }
            List<String> wanted;
            try {
                wanted = addresses.get();
            } catch (NetworksUnreadable e) {
                Duration delay = retryNetworksLater();
                LOG.warnv(e, "{0} cannot read Floci''s Docker networks, keeps its listeners and reads them again in"
                        + " {1,number,#} s: {2}", name, delay.toSeconds(), e.getMessage());
                return apply(e.addresses(), false).thenCompose(opened -> CompletableFuture.<Void>failedFuture(e));
            } catch (RuntimeException e) {
                LOG.warnv(e, "{0} cannot choose its addresses and keeps its listeners: {1}", name, e.getMessage());
                return CompletableFuture.failedFuture(e);
            }
            cancelNetworkRetry();
            return apply(wanted, true).whenComplete((opened, failure) -> {
                if (failure == null) {
                    resetBindRetry();
                } else {
                    Duration delay = retryBindLater();
                    LOG.debugv("{0} tries its listeners again in {1,number,#} s", name, delay.toSeconds());
                }
            });
        }
    }

    /** The addresses listened on, or a listener is opening on. */
    public synchronized Set<String> addresses() {
        return Set.copyOf(listeners.keySet());
    }

    /**
     * Stops following Floci's networks and closes every listener. Completes when every listener is closed, so the
     * addresses can be bound again at once.
     */
    public CompletableFuture<Void> stop() {
        List<CompletableFuture<Void>> closed = new ArrayList<>();
        synchronized (this) {
            if (membership != null) {
                membership.removeMembershipListener(membershipListener);
                membership = null;
            }
            cancelNetworkRetry();
            bindRetryDelay = FIRST_NETWORK_RETRY;
            listeners.forEach((address, server) -> closed.add(close(address, server).toCompletionStage()
                    .toCompletableFuture()));
            listeners.clear();
            router = null;
        }
        return CompletableFuture.allOf(closed.toArray(CompletableFuture[]::new));
    }

    /** Schedules a read of Floci's networks unless one is pending; returns the wait before the pending one. */
    private synchronized Duration retryNetworksLater() {
        if (pendingNetworkRetry == null) {
            pendingNetworkRetryDelay = networkRetryDelay;
            pendingNetworkRetry = retryTimer.schedule(networkRetryDelay, this::retryNetworks);
            Duration doubled = networkRetryDelay.multipliedBy(2);
            networkRetryDelay = doubled.compareTo(LONGEST_NETWORK_RETRY) > 0 ? LONGEST_NETWORK_RETRY : doubled;
        }
        return pendingNetworkRetryDelay;
    }

    /**
     * Schedules a sync after one that could not open every listener, unless a retry is pending; the wait doubles
     * as for a failed read, and only a sync that opens them all clears it. Returns the wait before the pending one.
     */
    private synchronized Duration retryBindLater() {
        if (pendingNetworkRetry == null) {
            pendingNetworkRetryDelay = bindRetryDelay;
            pendingNetworkRetry = retryTimer.schedule(bindRetryDelay, this::retryNetworks);
            Duration doubled = bindRetryDelay.multipliedBy(2);
            bindRetryDelay = doubled.compareTo(LONGEST_NETWORK_RETRY) > 0 ? LONGEST_NETWORK_RETRY : doubled;
        }
        return pendingNetworkRetryDelay;
    }

    private synchronized void resetBindRetry() {
        bindRetryDelay = FIRST_NETWORK_RETRY;
    }

    private void retryNetworks() {
        synchronized (this) {
            pendingNetworkRetry = null;
        }
        sync();
    }

    private synchronized void cancelNetworkRetry() {
        if (pendingNetworkRetry != null) {
            pendingNetworkRetry.run();
            pendingNetworkRetry = null;
        }
        networkRetryDelay = FIRST_NETWORK_RETRY;
    }

    /** Runs {@code task} off the event loop after {@code delay}, for it reads Docker; the result cancels it. */
    private Runnable vertxTimer(Duration delay, Runnable task) {
        long timer = vertx.setTimer(Math.max(1, delay.toMillis()), fired -> vertx.executeBlocking(() -> {
            task.run();
            return null;
        }));
        return () -> vertx.cancelTimer(timer);
    }

    /**
     * Opens the listeners {@code wanted} lacks and, when {@code closeOthers}, closes those it does not name. The
     * caller holds {@link #syncLock}.
     */
    private synchronized CompletableFuture<Void> apply(List<String> wanted, boolean closeOthers) {
        if (router == null) {
            return CompletableFuture.completedFuture(null);
        }
        listeners.entrySet().removeIf(listener -> {
            if (!closeOthers || wanted.contains(listener.getKey())) {
                return false;
            }
            close(listener.getKey(), listener.getValue());
            LOG.infov("{0} stopped listening on {1}:{2,number,#}", name, listener.getKey(), port);
            return true;
        });
        List<CompletableFuture<Void>> opening = new ArrayList<>();
        for (String address : wanted) {
            if (!listeners.containsKey(address)) {
                opening.add(listen(address));
            }
        }
        return CompletableFuture.allOf(opening.toArray(CompletableFuture[]::new));
    }

    /** Closes {@code server}, remembering the close until it is done; the caller holds this object's monitor. */
    private Future<Void> close(String address, HttpServer server) {
        Future<Void> closed = server.close();
        closing.put(address, closed);
        closedSinceListening.add(address);
        closed.onComplete(ignored -> {
            synchronized (this) {
                closing.remove(address, closed);
            }
        });
        return closed;
    }

    /**
     * A new listener for {@code address}; empty, with {@code future} failed, when Vert.x cannot make one, as once it is
     * closed. A listener that cannot even be made fails like one that cannot bind, so the sync completes.
     */
    private Optional<HttpServer> newListener(String address, CompletableFuture<Void> future) {
        try {
            return Optional.of(vertx.createHttpServer());
        } catch (RuntimeException e) {
            LOG.warnv("{0} cannot open a listener on {1}: {2}", name, address, e.getMessage());
            future.completeExceptionally(e);
            return Optional.empty();
        }
    }

    /**
     * Opens a listener on {@code address} once any listener there before it has closed, so leaving a network and
     * joining it again does not race the old socket; the caller holds this object's monitor. A close can complete
     * before the operating system lets the address go, so a listener on an address closed since one last listened
     * there retries a refused bind a few times, waiting {@link #FIRST_REBIND_WAIT_MILLIS} and doubling.
     */
    private CompletableFuture<Void> listen(String address) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Optional<HttpServer> created = newListener(address, future);
        if (created.isEmpty()) {
            return future;
        }
        HttpServer server = created.get();
        listeners.put(address, server);
        int retries = closedSinceListening.contains(address) ? REBIND_RETRIES : 0;
        closing.getOrDefault(address, Future.succeededFuture())
                .onComplete(ignored -> bind(server, address, future, retries, FIRST_REBIND_WAIT_MILLIS));
        return future;
    }

    private synchronized void bind(HttpServer server, String address, CompletableFuture<Void> future, int retries,
                                   long waitMillis) {
        if (listeners.get(address) != server) {
            // The listeners stopped, or the address was dropped again, while the listener before closed.
            future.complete(null);
            return;
        }
        int boundPort = port;
        Future<HttpServer> bound;
        try {
            bound = server.requestHandler(router).listen(boundPort, address);
        } catch (RuntimeException e) {
            // A bind that throws rather than failing its future, as on a closed Vert.x, fails the same way, so the
            // sync completes instead of waiting for a result that never comes.
            LOG.warnv("{0} failed to listen on {1}:{2,number,#}: {3}", name, address, boundPort, e.getMessage());
            listeners.remove(address, server);
            future.completeExceptionally(e);
            return;
        }
        bound.onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("{0} listening on {1}:{2,number,#}", name, address, boundPort);
                synchronized (this) {
                    closedSinceListening.remove(address);
                }
                future.complete(null);
            } else if (retries > 0 && result.cause() instanceof BindException) {
                LOG.debugv("{0} retries listening on {1}:{2,number,#}, still held by the listener before: {3}", name,
                        address, boundPort, result.cause().getMessage());
                rebindLater(server, address, future, retries - 1, waitMillis);
            } else {
                LOG.warnv("{0} failed to listen on {1}:{2,number,#}: {3}", name, address, boundPort,
                        result.cause().getMessage());
                synchronized (this) {
                    listeners.remove(address, server);
                }
                future.completeExceptionally(result.cause());
            }
        });
    }

    /** Binds a fresh listener in place of {@code failed} after {@code waitMillis}, unless the address was dropped. */
    private synchronized void rebindLater(HttpServer failed, String address, CompletableFuture<Void> future,
                                          int retries, long waitMillis) {
        if (listeners.get(address) != failed) {
            future.complete(null);
            return;
        }
        Optional<HttpServer> next = newListener(address, future);
        if (next.isEmpty()) {
            listeners.remove(address, failed);
            return;
        }
        listeners.put(address, next.get());
        vertx.setTimer(waitMillis, fired -> bind(next.get(), address, future, retries, waitMillis * 2));
    }
}
