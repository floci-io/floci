package io.floci.aws.services.aps;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The anomaly detectors and the receipts of their requests, under {@code <region>::<workspaceId>::<anomalyDetectorId>}.
 * They are stored apart from {@link ApsAnomalyDetectorService} so {@link ApsService}, which tags every AMP resource and
 * deletes a workspace with what it holds, reads them without the service that evaluates them. Every write of a detector
 * holds this store's lock, so a tag change and a status change cannot lose each other.
 */
@ApplicationScoped
public class ApsAnomalyDetectorStore {

    /** The resource type of a detector's ARN, {@code anomalydetector/<workspaceId>/<anomalyDetectorId>}. */
    static final String DETECTOR_TYPE = "anomalydetector";

    private final StorageBackend<String, AnomalyDetector> detectors;
    private final StorageBackend<String, RequestReceipt> receipts;
    private final Object lock = new Object();

    @Inject
    public ApsAnomalyDetectorStore(StorageFactory storageFactory) {
        this.detectors = storageFactory.create("aps", "aps-anomaly-detectors.json",
                new TypeReference<Map<String, AnomalyDetector>>() {});
        this.receipts = storageFactory.create("aps", "aps-anomaly-detector-request-receipts.json",
                new TypeReference<Map<String, RequestReceipt>>() {});
    }

    /**
     * The lock every write of a detector holds. It is this instance's own object, so it is the same lock whether the
     * store is reached directly or through the proxy CDI injects.
     */
    Object lock() {
        return lock;
    }

    StorageBackend<String, AnomalyDetector> detectors() {
        return detectors;
    }

    StorageBackend<String, RequestReceipt> receipts() {
        return receipts;
    }

    /** The detector of {@code accountId} under {@code key}, read outside a request of the account. */
    Optional<AnomalyDetector> detectorIn(String accountId, String key) {
        return AccountAwareStorageBackend.readInAccount(detectors, accountId, key);
    }

    /** Every detector of every account, with the account that has it; {@code defaultAccountId} has the unmigrated ones. */
    List<AccountAwareStorageBackend.AccountEntry<AnomalyDetector>> everyDetector(String defaultAccountId) {
        return AccountAwareStorageBackend.entriesOnceInEveryAccount(detectors, defaultAccountId, key -> true);
    }

    /**
     * Deletes the workspace's detectors and their receipts, under the lock, and answers how many there were. Their
     * evaluations find them gone and stop.
     */
    int deleteWorkspace(String region, String workspaceId) {
        String prefix = workspacePrefix(region, workspaceId);
        synchronized (lock) {
            List<String> keys = detectors.keys().stream().filter(key -> key.startsWith(prefix)).toList();
            keys.forEach(detectors::delete);
            receipts.keys().stream().filter(key -> key.startsWith(prefix)).toList().forEach(receipts::delete);
            return keys.size();
        }
    }

    static String key(String region, String workspaceId, String anomalyDetectorId) {
        return workspacePrefix(region, workspaceId) + anomalyDetectorId;
    }

    static String workspacePrefix(String region, String workspaceId) {
        return region + "::" + workspaceId + "::";
    }

    /** The Region a key {@link #key} gave names. */
    static String regionOf(String key) {
        return key.substring(0, key.indexOf("::"));
    }
}
