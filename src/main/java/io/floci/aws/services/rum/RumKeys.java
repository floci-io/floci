package io.floci.aws.services.rum;

import io.floci.core.storage.StorageBackend;

import java.util.List;

/** The keys of what RUM stores for an app monitor: its Region and ID, by which everything it holds is deleted. */
final class RumKeys {

    private RumKeys() {
    }

    static String monitor(String region, String monitorId) {
        return region + "::" + monitorId;
    }

    /** What the key of each of a monitor's several entries in a store starts with. */
    static String prefix(String region, String monitorId) {
        return monitor(region, monitorId) + "::";
    }

    static void deleteAll(StorageBackend<String, ?> store, String region, String monitorId) {
        String prefix = prefix(region, monitorId);
        List.copyOf(store.keys()).stream().filter(key -> key.startsWith(prefix)).forEach(store::delete);
    }
}
