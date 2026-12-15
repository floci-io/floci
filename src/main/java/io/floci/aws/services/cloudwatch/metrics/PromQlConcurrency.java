package io.floci.aws.services.cloudwatch.metrics;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The user guide's per-account concurrency limits, "Max concurrent query requests per account" and "Max concurrent
 * discovery requests per account": 30 requests of one kind an account can have "actively executing at the same
 * time", one past that refused with a 429. An account holds an entry only while it has a request running, so the
 * accounts it counts stay as many as the requests running.
 */
final class PromQlConcurrency {

    /** The guide's limit for query requests, {@code /query} and {@code /query_range}. */
    static final PromQlConcurrency QUERIES = new PromQlConcurrency(30, "query");
    /** The guide's limit for discovery requests, {@code /series}, {@code /labels} and {@code /label_values}. */
    static final PromQlConcurrency DISCOVERY = new PromQlConcurrency(30, "discovery");

    private final int max;
    private final String kind;
    private final ConcurrentMap<String, Integer> running = new ConcurrentHashMap<>();

    PromQlConcurrency(int max, String kind) {
        this.max = max;
        this.kind = kind;
    }

    /** A running request of {@code account}, refused past the limit; closing it gives its place back, once. */
    Slot enter(String account) {
        boolean[] entered = {false};
        running.compute(account, (ignored, count) -> {
            int current = count == null ? 0 : count;
            if (current >= max) {
                return count;
            }
            entered[0] = true;
            return current + 1;
        });
        if (!entered[0]) {
            throw new PromQlException(429, PromQlException.UNAVAILABLE, "too many concurrent " + kind
                    + " requests: an account can have at most " + max + " running at the same time");
        }
        return new Slot(account);
    }

    /** How many requests of {@code account} are running. */
    int running(String account) {
        return running.getOrDefault(account, 0);
    }

    /** A place a running request holds until it ends. */
    final class Slot implements AutoCloseable {

        private final String account;
        private boolean closed;

        private Slot(String account) {
            this.account = account;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                running.computeIfPresent(account, (ignored, count) -> count <= 1 ? null : count - 1);
            }
        }
    }
}
