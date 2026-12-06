package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The OTLP export requests an account sends a Region, kept as they arrived for 14 days, and those CloudWatch's OTel
 * enrichment writes for the vended metrics it republishes. An enriched request is stored with a mark no request a
 * caller sends can carry, since a stored request is base64, so a reader tells the two apart.
 */
@ApplicationScoped
public class OtlpMetricsService {

    /** A stored request, and whether OTel enrichment wrote it rather than a caller. */
    record StoredRequest(byte[] bytes, boolean enriched) {
    }

    /** The mark of an enriched request's stored value; a colon is outside the base64 alphabet. */
    private static final String ENRICHED = "enriched:";
    private static final long RETENTION_MILLIS = Duration.ofDays(14).toMillis();
    private static final long SWEEP_INTERVAL_MILLIS = Duration.ofMinutes(1).toMillis();
    private final StorageBackend<String, String> store;
    private final RequestContext requestContext;
    private final Clock clock;
    private final Map<String, Long> nextSweeps = new HashMap<>();

    @Inject
    public OtlpMetricsService(StorageFactory storageFactory, RequestContext requestContext) {
        this(storageFactory, requestContext, Clock.systemUTC());
    }

    OtlpMetricsService(StorageFactory storageFactory) {
        this(storageFactory, null, Clock.systemUTC());
    }

    OtlpMetricsService(StorageFactory storageFactory, Clock clock) {
        this(storageFactory, null, clock);
    }

    OtlpMetricsService(StorageFactory storageFactory, RequestContext requestContext, Clock clock) {
        this.store = storageFactory.create("cloudwatchmetrics", "cw-otlp-metrics.json",
                new TypeReference<Map<String, String>>() {}, WriteProfile.APPEND_HEAVY);
        this.requestContext = requestContext;
        this.clock = clock;
    }

    void ingest(String region, byte[] requestBytes) {
        if (requestBytes != null && requestBytes.length > 0) {
            long now = clock.millis();
            pruneExpired(null, region, now);
            store.put(region + "::" + now + "::" + UUID.randomUUID(),
                    Base64.getEncoder().encodeToString(requestBytes));
        }
    }

    /**
     * Stores a request OTel enrichment wrote for {@code accountId}'s vended metrics in {@code region}, outside any
     * request, under {@code id}, unique to the publication.
     */
    void ingestEnriched(String accountId, String region, String id, byte[] requestBytes) {
        long now = clock.millis();
        pruneExpired(accountId, region, now);
        AccountAwareStorageBackend.putInAccount(store, accountId, region + "::" + now + "::" + id,
                ENRICHED + Base64.getEncoder().encodeToString(requestBytes));
    }

    /**
     * Drops {@code region}'s requests older than the retention, at most once a minute per account and Region: those of
     * {@code accountId}, or the caller's account when it is null.
     */
    private synchronized void pruneExpired(String accountId, String region, long now) {
        String account = accountId != null ? accountId : requestContext == null ? "" : requestContext.getAccountId();
        String scope = account + "/" + region;
        if (now < nextSweeps.getOrDefault(scope, Long.MIN_VALUE)) {
            return;
        }
        String prefix = region + "::";
        for (String key : keys(accountId, prefix)) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String suffix = key.substring(prefix.length());
            int delimiter = suffix.indexOf("::");
            if (delimiter < 0) {
                continue;
            }
            try {
                long created = Long.parseLong(suffix.substring(0, delimiter));
                if (created < now - RETENTION_MILLIS) {
                    AccountAwareStorageBackend.deleteInAccount(store, accountId, key);
                }
            } catch (NumberFormatException ignored) {
                // Preserve unrecognized keys rather than deleting data with an unknown age.
            }
        }
        nextSweeps.put(scope, now + SWEEP_INTERVAL_MILLIS);
    }

    /** The keys starting with {@code prefix} of {@code accountId}'s requests; the caller's when it is null. */
    private List<String> keys(String accountId, String prefix) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<String> aware) {
            return List.copyOf(aware.keysIncludingLegacyForAccount(accountId, key -> key.startsWith(prefix)));
        }
        return List.copyOf(store.keys());
    }

    List<byte[]> requests(String region) {
        List<byte[]> decoded = new ArrayList<>();
        eachRequest(region).forEach(request -> decoded.add(request.bytes()));
        return decoded;
    }

    /** The stored requests of the caller's account in a Region, each decoded only as it is iterated to. */
    Iterable<StoredRequest> eachRequest(String region) {
        List<String> encoded = store.scan(key -> key.startsWith(region + "::"));
        return () -> encoded.stream().map(OtlpMetricsService::decode).iterator();
    }

    private static StoredRequest decode(String value) {
        boolean enriched = value.startsWith(ENRICHED);
        return new StoredRequest(Base64.getDecoder().decode(enriched ? value.substring(ENRICHED.length()) : value),
                enriched);
    }
}
