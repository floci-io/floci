package io.floci.aws.services.apigateway;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** What Lambda authorizers returned, kept for the TTL its key names and dropped by stage. */
public class AuthorizerResultCache<K extends AuthorizerResultCache.Key, R> {

    static final int MAX_ENTRIES = 1_000;

    private final Clock clock;
    private final ConcurrentHashMap<K, Entry<R>> cache = new ConcurrentHashMap<>();
    private final Set<Pending> pendingInvocations = new HashSet<>();

    public AuthorizerResultCache(Clock clock) {
        this.clock = clock;
    }

    /** A TTL of 0 keeps nothing. */
    public interface Key {
        StageScope scope();

        int ttlSeconds();
    }

    /** A Lambda call whose result a flush of its stage meanwhile keeps out of the cache. */
    public interface Invocation<R> extends AutoCloseable {
        void cache(R result);

        @Override
        void close();
    }

    private record Entry<R>(R result, Instant expiresAt) { }

    public R get(K key) {
        if (key.ttlSeconds() <= 0) {
            return null;
        }
        Entry<R> entry = cache.get(key);
        if (entry == null) {
            return null;
        }
        if (!entry.expiresAt().isAfter(clock.instant())) {
            cache.remove(key, entry);
            return null;
        }
        return entry.result();
    }

    public synchronized Invocation<R> beginInvocation(K key) {
        Pending invocation = new Pending(key);
        if (key.ttlSeconds() > 0) {
            pendingInvocations.add(invocation);
        }
        return invocation;
    }

    private final class Pending implements Invocation<R> {
        private final K key;

        private Pending(K key) {
            this.key = key;
        }

        @Override
        public void cache(R result) {
            synchronized (AuthorizerResultCache.this) {
                // Flush removes pending invocations too, so a pre-flush result cannot refill the cache.
                if (pendingInvocations.remove(this)) {
                    put(key, result);
                }
            }
        }

        @Override
        public void close() {
            synchronized (AuthorizerResultCache.this) {
                pendingInvocations.remove(this);
            }
        }
    }

    // Called under the same lock as invocation registration and stage invalidation.
    private void put(K key, R result) {
        Instant now = clock.instant();
        cache.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
        if (!cache.containsKey(key) && cache.size() >= MAX_ENTRIES) {
            cache.entrySet().stream().min(Comparator.comparing(entry -> entry.getValue().expiresAt()))
                    .ifPresent(entry -> cache.remove(entry.getKey(), entry.getValue()));
        }
        cache.put(key, new Entry<>(result, now.plusSeconds(key.ttlSeconds())));
    }

    public void flush(StageScope scope) {
        flush(scope::equals);
    }

    /** Drops the results of every stage of an API. */
    public void flushApi(String accountId, String region, String apiId) {
        flush(scope -> scope.equals(new StageScope(accountId, region, apiId, scope.stageName())));
    }

    private synchronized void flush(Predicate<StageScope> flushed) {
        pendingInvocations.removeIf(invocation -> flushed.test(invocation.key.scope()));
        cache.keySet().removeIf(key -> flushed.test(key.scope()));
    }
}
