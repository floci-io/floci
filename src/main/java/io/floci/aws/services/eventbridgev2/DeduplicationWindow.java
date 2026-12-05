package io.floci.aws.services.eventbridgev2;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The keys each scope saw in the last five minutes, counted from the first time and not extended by a repeat.
 * Each key keeps the value recorded with it. They are kept in memory only.
 */
final class DeduplicationWindow<K, V> {
    static final Duration WINDOW = Duration.ofMinutes(5);

    private record Seen<V>(Instant at, V value) {
    }

    private final Clock clock;
    private final ConcurrentMap<String, Map<K, Seen<V>>> seenByScope = new ConcurrentHashMap<>();

    DeduplicationWindow(Clock clock) {
        this.clock = clock;
    }

    /** The value recorded for the key in the scope within the window, or null. */
    V seen(String scope, K key) {
        Instant oldest = clock.instant().minus(WINDOW);
        Map<K, Seen<V>> seen = seenByScope.get(scope);
        if (seen == null) {
            return null;
        }
        synchronized (seen) {
            prune(seen, oldest);
            Seen<V> first = seen.get(key);
            return first != null && first.at().isAfter(oldest) ? first.value() : null;
        }
    }

    /** Records the value for the key and returns true, or returns false when the scope saw the key in the window. */
    boolean record(String scope, K key, V value) {
        Instant now = clock.instant();
        Instant oldest = now.minus(WINDOW);
        Map<K, Seen<V>> seen = seenByScope.computeIfAbsent(scope, name -> new LinkedHashMap<>());
        synchronized (seen) {
            prune(seen, oldest);
            Seen<V> first = seen.get(key);
            if (first != null && first.at().isAfter(oldest)) {
                return false;
            }
            seen.remove(key);
            seen.put(key, new Seen<>(now, value));
            return true;
        }
    }

    void forget(String scope, K key) {
        Map<K, Seen<V>> seen = seenByScope.get(scope);
        if (seen != null) {
            synchronized (seen) {
                seen.remove(key);
            }
        }
    }

    void forget(String scope) {
        seenByScope.remove(scope);
    }

    /** Drops the keys past the window in every scope. The scopes stay, as a concurrent record may hold one. */
    void forgetExpired() {
        Instant oldest = clock.instant().minus(WINDOW);
        for (Map<K, Seen<V>> seen : seenByScope.values()) {
            synchronized (seen) {
                prune(seen, oldest);
            }
        }
    }

    int size() {
        return seenByScope.values().stream().mapToInt(Map::size).sum();
    }

    void clear() {
        seenByScope.clear();
    }

    private static <K, V> void prune(Map<K, Seen<V>> seen, Instant oldest) {
        // The keys are in the order they were first seen, so the old ones are at the head.
        Iterator<Seen<V>> entries = seen.values().iterator();
        while (entries.hasNext() && !entries.next().at().isAfter(oldest)) {
            entries.remove();
        }
    }
}
