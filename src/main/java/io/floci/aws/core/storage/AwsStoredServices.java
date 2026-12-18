package io.floci.aws.core.storage;

import io.floci.core.storage.StoredServices;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * floci-aws's stores for floci-core's persistent path check, from the service catalog. S3's object store, under
 * {@code s3/}, is checked as well when S3 writes to disk.
 */
@ApplicationScoped
public class AwsStoredServices implements StoredServices {

    private final StorageCatalog catalog;

    @Inject
    public AwsStoredServices(StorageCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public List<StoredService> storedServices() {
        return catalog.storedServices().stream()
                .map(service -> new StoredService(service.storageKey(), service.storageMode(),
                        "s3".equals(service.storageKey()) ? List.of("s3") : List.of()))
                .toList();
    }
}
