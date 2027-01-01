package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the load balancer has open to each target, and the clock of each target's deregistration delay. A deregistered
 * target gets no new requests, and the requests and connections already open to it run on until its delay runs out;
 * then the load balancer closes those still open.
 */
@ApplicationScoped
public class ElbV2TargetDrains {

    private static final Logger LOG = Logger.getLogger(ElbV2TargetDrains.class);
    private static final long NANOS_PER_MILLI = 1_000_000;

    private final Vertx vertx;
    // A delay is wall-clock time that has to survive a restart, so it is not read from the clock tests can move.
    private final Clock clock;
    // The target group's ARN and the target → the requests and connections open to that target
    private final Map<String, Set<Connection>> open = new ConcurrentHashMap<>();

    @Inject
    public ElbV2TargetDrains(Vertx vertx) {
        this(vertx, Clock.systemUTC());
    }

    ElbV2TargetDrains(Vertx vertx, Clock clock) {
        this.vertx = vertx;
        this.clock = clock;
    }

    Instant now() {
        return clock.instant();
    }

    /**
     * Runs {@code task} on a worker thread once {@code when} has come, at once when it is past, and never before: a
     * timer that fires before the clock reaches {@code when} waits again for the rest, and the wait is rounded up to
     * the next millisecond, as a wait rounded down would end short of {@code when}.
     */
    void at(Instant when, Runnable task) {
        Duration left = Duration.between(clock.instant(), when);
        if (left.isPositive()) {
            vertx.setTimer(Math.ceilDiv(left.toNanos(), NANOS_PER_MILLI), ignored -> at(when, task));
            return;
        }
        vertx.executeBlocking(() -> {
            task.run();
            return null;
        }, false).onFailure(failure -> LOG.warnv(failure, "Could not end an ELBv2 target''s deregistration delay: {0}",
                failure.getMessage()));
    }

    /**
     * Records a request or connection the load balancer opens to {@code target}, until {@link Connection#done}, or
     * answers null when {@code target} is no longer registered with {@code group}: one deregistered after a request
     * picked it gets no new requests. It is recorded before the check, and deletion and a zero-delay deregistration
     * publish the group's new target list before they collect connections, so either they find it among what is open
     * to the target or this answers null. The list is volatile, so no group lock is taken here.
     */
    Connection open(String targetGroupArn, TargetDescription target, TargetGroup group) {
        Connection connection = new Connection(key(targetGroupArn, target, group));
        open.compute(connection.key, (key, connections) -> {
            Set<Connection> held = connections == null ? ConcurrentHashMap.newKeySet() : connections;
            held.add(connection);
            return held;
        });
        boolean registered = group.getTargets().stream()
                .anyMatch(candidate -> ElbV2HealthChecker.sameTarget(candidate, target, group));
        if (!registered) {
            connection.done();
            return null;
        }
        return connection;
    }

    /** The requests and connections open to {@code target} now; one opened later is not among them. */
    List<Connection> openTo(String targetGroupArn, TargetDescription target, TargetGroup group) {
        Set<Connection> connections = open.get(key(targetGroupArn, target, group));
        return connections == null ? List.of() : List.copyOf(connections);
    }

    private static String key(String targetGroupArn, TargetDescription target, TargetGroup group) {
        return targetGroupArn + "\n" + target.getId() + ":" + ElbV2HealthChecker.effectivePort(target, group);
    }

    /** One request or connection open to a target. */
    final class Connection {

        private final String key;
        // The event loop the request or connection runs on, where it is closed; null outside one, as in a unit test.
        private final Context context = Vertx.currentContext();
        private Runnable closer;
        private boolean closed;
        private boolean done;

        private Connection(String key) {
            this.key = key;
        }

        /**
         * Says how to close this request or connection, in place of what was said before, as it moves from the
         * target's address to a request and then to a tunnel. It is closed at once when its target's delay has
         * already run out, and answers whether it was already closed or done, so the action ran at once or is not
         * needed.
         */
        boolean closeWith(Runnable action) {
            boolean closeNow;
            synchronized (this) {
                if (done) {
                    return true;
                }
                closer = action;
                closeNow = closed;
            }
            if (closeNow) {
                action.run();
            }
            return closeNow;
        }

        /**
         * Closes this request or connection on its own event loop, or as soon as it says how when it has not yet.
         * Nothing happens once it is done.
         */
        void close() {
            Runnable action;
            synchronized (this) {
                if (closed || done) {
                    return;
                }
                closed = true;
                action = closer;
            }
            if (action == null) {
                return;
            }
            if (context == null) {
                action.run();
            } else {
                context.runOnContext(ignored -> action.run());
            }
        }

        /** The request or connection is over, so nothing is left to close. */
        void done() {
            synchronized (this) {
                if (done) {
                    return;
                }
                done = true;
                closer = null;
            }
            open.computeIfPresent(key, (ignored, connections) -> {
                connections.remove(this);
                return connections.isEmpty() ? null : connections;
            });
        }
    }
}
