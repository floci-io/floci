package io.floci.aws.services.aps;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The scrapers, their logging configurations and the receipts of their requests, under {@code <region>::<scraperId>}.
 * They are stored apart from {@link ApsScraperService} so {@link ApsService}, which tags every AMP resource, and the
 * collectors' log reader read them without the service that runs the collectors. Every write of a scraper holds this
 * store's lock, so a tag change and a status change cannot lose each other.
 */
@ApplicationScoped
public class ApsScraperStore {

    /** The resource type of a scraper's ARN, {@code scraper/<id>}. */
    static final String SCRAPER_TYPE = "scraper";
    static final String SCRAPER_PREFIX = SCRAPER_TYPE + "/";

    private final StorageBackend<String, Scraper> scrapers;
    private final StorageBackend<String, ScraperLoggingConfiguration> logging;
    private final StorageBackend<String, RequestReceipt> receipts;
    private final Object lock = new Object();

    @Inject
    public ApsScraperStore(StorageFactory storageFactory) {
        this.scrapers = storageFactory.create("aps", "aps-scrapers.json",
                new TypeReference<Map<String, Scraper>>() {});
        this.logging = storageFactory.create("aps", "aps-scraper-logging-configurations.json",
                new TypeReference<Map<String, ScraperLoggingConfiguration>>() {});
        this.receipts = storageFactory.create("aps", "aps-scraper-request-receipts.json",
                new TypeReference<Map<String, RequestReceipt>>() {});
    }

    /**
     * The lock every write of a scraper holds. It is this instance's own object, so it is the same lock whether the
     * store is reached directly or through the proxy CDI injects.
     */
    Object lock() {
        return lock;
    }

    StorageBackend<String, Scraper> scrapers() {
        return scrapers;
    }

    StorageBackend<String, ScraperLoggingConfiguration> logging() {
        return logging;
    }

    StorageBackend<String, RequestReceipt> receipts() {
        return receipts;
    }

    /** The scraper {@code scraperId} of {@code accountId} in {@code region}, read outside a request of the account. */
    Optional<Scraper> scraperIn(String accountId, String region, String scraperId) {
        return AccountAwareStorageBackend.readInAccount(scrapers, accountId, key(region, scraperId));
    }

    /** The logging configuration of scraper {@code scraperId} of {@code accountId} in {@code region}. */
    Optional<ScraperLoggingConfiguration> loggingIn(String accountId, String region, String scraperId) {
        return AccountAwareStorageBackend.readInAccount(logging, accountId, key(region, scraperId));
    }

    /** Every scraper of every account, with the account that has it; {@code defaultAccountId} has the unmigrated ones. */
    List<AccountAwareStorageBackend.AccountEntry<Scraper>> everyScraper(String defaultAccountId) {
        return AccountAwareStorageBackend.entriesOnceInEveryAccount(scrapers, defaultAccountId, key -> true);
    }

    static String key(String region, String scraperId) {
        return region + "::" + scraperId;
    }

    /** The Region a key {@link #key} gave names. */
    static String regionOf(String key) {
        return key.substring(0, key.indexOf("::"));
    }
}
