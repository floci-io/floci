package io.floci.aws.core.storage;

import java.util.List;

/**
 * The storage settings of the services an emulator runs, for checks that span every store, such as
 * floci-core's persistent path check at boot, through {@link AwsStoredServices}.
 */
public interface StorageCatalog {

    /**
     * One service's storage settings.
     *
     * @param storageKey  the key its store files and storage settings are named after
     * @param storageMode its resolved storage mode ({@code memory}, {@code persistent}, {@code hybrid}, {@code wal})
     */
    record StoredService(String storageKey, String storageMode) {}

    /**
     * Every enabled service that keeps state, in catalog order. Services that share a storage key
     * each appear.
     */
    List<StoredService> storedServices();
}
