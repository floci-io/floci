package io.floci.aws.core.common;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** In-memory maps that stay within a fixed number of entries. */
public final class BoundedMaps {

    private BoundedMaps() {
    }

    /**
     * A thread-safe map of at most {@code limit} entries: adding one past the limit evicts the entry
     * least recently read or written.
     */
    public static <K, V> Map<K, V> leastRecentlyUsed(int limit) {
        return bounded(limit, true);
    }

    /** A thread-safe map of at most {@code limit} entries: adding one past the limit evicts the entry added first. */
    public static <K, V> Map<K, V> firstInFirstOut(int limit) {
        return bounded(limit, false);
    }

    private static <K, V> Map<K, V> bounded(int limit, boolean byAccess) {
        return Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, byAccess) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > limit;
            }
        });
    }
}
