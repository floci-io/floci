package io.floci.aws.services.elbv2;

import io.floci.aws.testing.ManualClock;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * An {@link ElbV2TargetDrains} on a clock the test moves: its timers fire, and their work runs, only when
 * {@link #advance} takes the clock past them, so no real time passes.
 */
final class ElbV2DrainTimers {

    final ManualClock clock = new ManualClock(Instant.parse("2026-12-11T00:00:00Z"));
    final ElbV2TargetDrains drains;
    private final List<Timer> timers = new ArrayList<>();

    private record Timer(Instant due, Handler<Long> handler) {}

    ElbV2DrainTimers() {
        Vertx vertx = mock(Vertx.class);
        lenient().when(vertx.setTimer(anyLong(), any())).thenAnswer(invocation -> {
            timers.add(new Timer(clock.instant().plusMillis(invocation.<Long>getArgument(0)),
                    invocation.getArgument(1)));
            return (long) timers.size();
        });
        lenient().when(vertx.executeBlocking(any(Callable.class), anyBoolean())).thenAnswer(invocation -> {
            invocation.<Callable<?>>getArgument(0).call();
            return Future.succeededFuture();
        });
        drains = new ElbV2TargetDrains(vertx, clock);
    }

    /** Moves the clock on by {@code duration}, firing each timer that comes due on the way, in order. */
    void advance(Duration duration) {
        Instant end = clock.instant().plus(duration);
        while (true) {
            Timer next = timers.stream().filter(timer -> !timer.due().isAfter(end))
                    .min(Comparator.comparing(Timer::due)).orElse(null);
            if (next == null) {
                break;
            }
            timers.remove(next);
            if (next.due().isAfter(clock.instant())) {
                clock.advance(Duration.between(clock.instant(), next.due()));
            }
            next.handler().handle(0L);
        }
        clock.advance(Duration.between(clock.instant(), end));
    }

    /** Fires the next timer without moving the clock, as a timer that runs early would. */
    void fireEarly() {
        Timer next = timers.stream().min(Comparator.comparing(Timer::due)).orElseThrow();
        timers.remove(next);
        next.handler().handle(0L);
    }

    /** Drops every pending timer, as stopping Floci does, while the clock runs on. */
    void stop() {
        timers.clear();
    }

    int pending() {
        return timers.size();
    }
}
