package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.model.UsageLimit;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Usage limits of provisioned Redshift clusters. They are stored and echoed, not enforced: Floci does not
 * meter Redshift Spectrum scans, concurrency scaling time or any other feature, so no {@code BreachAction}
 * ever fires and {@code Period} never resets a counter.
 *
 * <p>A limit belongs to a cluster but lives in its own store, kept in step with the cluster by
 * {@link ClusterOwnedRecords}. A limit's cluster counts as gone once that identifier names a cluster of
 * another Region too, so a cluster recreated under the same identifier does not inherit its predecessor's
 * limits.
 *
 * <p>The tags of a limit are reached by CreateTags, DeleteTags and DescribeTags through
 * {@link RedshiftService}, which this service registers itself with as the store of the
 * {@code usagelimit} ARN type.
 */
@ApplicationScoped
public class RedshiftUsageLimitService implements Resettable, RedshiftService.TagStore {

    static final String RESOURCE_TYPE = "usagelimit";

    private static final Logger LOG = Logger.getLogger(RedshiftUsageLimitService.class);
    /** The one limit type CreateUsageLimit accepts for each feature type. */
    private static final Map<String, String> LIMIT_TYPE_OF_FEATURE = Map.of(
            "spectrum", "data-scanned",
            "concurrency-scaling", "time",
            "cross-region-datasharing", "data-scanned",
            "extra-compute-for-automatic-optimization", "time");
    private static final Set<String> LIMIT_TYPES = Set.of("time", "data-scanned");
    private static final Set<String> PERIODS = Set.of("daily", "weekly", "monthly");
    private static final Set<String> BREACH_ACTIONS = Set.of("log", "emit-metric", "disable");
    private static final String DEFAULT_PERIOD = "monthly";
    private static final String DEFAULT_BREACH_ACTION = "log";

    private final AccountAwareStorageBackend<UsageLimit> usageLimits;
    private final ClusterOwnedRecords<UsageLimit> owned;
    private final RedshiftService redshift;
    private final RegionResolver regionResolver;

    @Inject
    public RedshiftUsageLimitService(StorageFactory storageFactory, RedshiftService redshift,
                                     RegionResolver regionResolver) {
        this.usageLimits = storageFactory.create("redshift", "redshift-usage-limits.json",
                new TypeReference<Map<String, UsageLimit>>() {});
        this.redshift = redshift;
        this.regionResolver = regionResolver;
        this.owned = new ClusterOwnedRecords<>(usageLimits, UsageLimit::getUsageLimitId,
                UsageLimit::getClusterIdentifier, this::clusterExists);
    }

    @PostConstruct
    void registerWithClusters() {
        redshift.onClusterRemoved(owned::removeOfCluster);
        redshift.registerTagStore(RESOURCE_TYPE, this);
    }

    // Observing startup builds this lazy bean at boot, so its removal listener and tag store are registered
    // before any cluster can be deleted or any tag call made.
    void onStart(@Observes StartupEvent ignored) {
        LOG.debug("Redshift usage limits registered for cluster removal and tagging");
    }

    /**
     * Creates a limit on a cluster of the request's Region. {@code period} defaults to {@code monthly} and
     * {@code breachAction} to {@code log}. A cluster can hold several limits of one feature, but not two
     * with the same feature, period, amount and breach action.
     */
    public synchronized UsageLimit createUsageLimit(String clusterIdentifier, String featureType, String limitType,
                                                    long amount, String period, String breachAction,
                                                    Map<String, String> tags) {
        requireOneOf("FeatureType", featureType, LIMIT_TYPE_OF_FEATURE.keySet());
        requireOneOf("LimitType", limitType, LIMIT_TYPES);
        String resolvedPeriod = given(period) ? requireOneOf("Period", period, PERIODS) : DEFAULT_PERIOD;
        String resolvedAction = given(breachAction)
                ? requireOneOf("BreachAction", breachAction, BREACH_ACTIONS) : DEFAULT_BREACH_ACTION;
        if (!LIMIT_TYPE_OF_FEATURE.get(featureType).equals(limitType)) {
            throw new AwsException("InvalidUsageLimit", "The limit type of a " + featureType
                    + " usage limit must be " + LIMIT_TYPE_OF_FEATURE.get(featureType) + ".", 400);
        }
        requirePositive(amount);
        // Throws ClusterNotFound for a cluster the request's Region does not have.
        redshift.describeClusters(clusterIdentifier);
        UsageLimit limit = new UsageLimit();
        limit.setUsageLimitId(UUID.randomUUID().toString());
        limit.setClusterIdentifier(clusterIdentifier);
        limit.setRegion(regionResolver.getRegion());
        limit.setFeatureType(featureType);
        limit.setLimitType(limitType);
        limit.setAmount(amount);
        limit.setPeriod(resolvedPeriod);
        limit.setBreachAction(resolvedAction);
        limit.setTags(tags);
        if (hasTwin(limit)) {
            throw new AwsException("UsageLimitAlreadyExists", twinMessage(limit), 400);
        }
        return store(limit, () -> new AwsException("ClusterNotFound",
                "Cluster " + clusterIdentifier + " not found", 404));
    }

    /**
     * Lists the limits of the request's Region that match every member given, all of which are optional.
     * An unknown {@code usageLimitId} yields an empty list, as the model lists no such fault for this
     * operation, and an unknown cluster is ClusterNotFound. A limit matches {@code tagKeys} when it has
     * any of them, and {@code tagValues} likewise.
     */
    public synchronized PaginatedResult<UsageLimit> describeUsageLimits(
            String usageLimitId, String clusterIdentifier, String featureType,
            List<String> tagKeys, List<String> tagValues, Integer maxRecords, String marker) {
        int limit = RedshiftPaging.maxRecords(maxRecords);
        if (given(featureType)) {
            requireOneOf("FeatureType", featureType, LIMIT_TYPE_OF_FEATURE.keySet());
        }
        if (given(clusterIdentifier)) {
            redshift.describeClusters(clusterIdentifier);
        }
        List<UsageLimit> matching = live().stream()
                .filter(candidate -> !given(usageLimitId) || usageLimitId.equals(candidate.getUsageLimitId()))
                .filter(candidate -> !given(clusterIdentifier)
                        || clusterIdentifier.equals(candidate.getClusterIdentifier()))
                .filter(candidate -> !given(featureType) || featureType.equals(candidate.getFeatureType()))
                .filter(candidate -> tagKeys.isEmpty()
                        || tagKeys.stream().anyMatch(candidate.getTags()::containsKey))
                .filter(candidate -> tagValues.isEmpty()
                        || tagValues.stream().anyMatch(candidate.getTags()::containsValue))
                .map(UsageLimit::new)
                .toList();
        return Pagination.paginate(matching, UsageLimit::getUsageLimitId, limit, marker,
                "redshift-usage-limit",
                token -> new AwsException("InvalidParameterValue", "Invalid Marker.", 400));
    }

    /**
     * Changes the amount, the breach action or both; a null member is left as it was. A change that would
     * make the limit identical to another of its cluster is InvalidUsageLimit, the fault ModifyUsageLimit
     * models, as CreateUsageLimit would have refused the pair.
     */
    public synchronized UsageLimit modifyUsageLimit(String usageLimitId, Long amount, String breachAction) {
        UsageLimit updated = new UsageLimit(require(usageLimitId));
        if (amount != null) {
            requirePositive(amount);
            updated.setAmount(amount);
        }
        if (given(breachAction)) {
            updated.setBreachAction(requireOneOf("BreachAction", breachAction, BREACH_ACTIONS));
        }
        if (hasTwin(updated)) {
            throw new AwsException("InvalidUsageLimit", twinMessage(updated), 400);
        }
        return store(updated, () -> notFound(usageLimitId));
    }

    public synchronized void deleteUsageLimit(String usageLimitId) {
        require(usageLimitId);
        usageLimits.delete(usageLimitId);
    }

    @Override
    public synchronized Map<String, String> tags(String usageLimitId) {
        return new LinkedHashMap<>(requireForTagging(usageLimitId).getTags());
    }

    @Override
    public synchronized void replaceTags(String usageLimitId, Map<String, String> tags) {
        UsageLimit updated = new UsageLimit(requireForTagging(usageLimitId));
        updated.setTags(tags);
        store(updated, () -> notFoundForTagging(usageLimitId));
    }

    @Override
    public synchronized Map<String, Map<String, String>> tagsById() {
        Map<String, Map<String, String>> tags = new LinkedHashMap<>();
        for (UsageLimit limit : live()) {
            tags.put(limit.getUsageLimitId(), new LinkedHashMap<>(limit.getTags()));
        }
        return tags;
    }

    @Override
    public Map<String, String> storedTags(String accountId, String region, String usageLimitId) {
        return AccountAwareStorageBackend.readInAccount(usageLimits, accountId, usageLimitId)
                .filter(limit -> region.equals(limit.getRegion()))
                .map(UsageLimit::getTags)
                .orElse(null);
    }

    @Override
    public void clear() {
        usageLimits.clear();
    }

    /** Writes a limit and returns a copy of it; {@code clusterGone} when its cluster was deleted meanwhile. */
    private UsageLimit store(UsageLimit limit, Supplier<AwsException> clusterGone) {
        owned.store(limit, clusterGone);
        return new UsageLimit(limit);
    }

    /** Whether the cluster of {@code limit} holds another limit of its feature, period, amount and breach action. */
    private boolean hasTwin(UsageLimit limit) {
        return live().stream().anyMatch(other -> !other.getUsageLimitId().equals(limit.getUsageLimitId())
                && other.getClusterIdentifier().equals(limit.getClusterIdentifier())
                && other.getFeatureType().equals(limit.getFeatureType())
                && other.getPeriod().equals(limit.getPeriod())
                && other.getAmount() == limit.getAmount()
                && other.getBreachAction().equals(limit.getBreachAction()));
    }

    private static String twinMessage(UsageLimit limit) {
        return "A " + limit.getPeriod() + " " + limit.getFeatureType() + " usage limit of " + limit.getAmount()
                + " with the breach action " + limit.getBreachAction() + " already exists for cluster "
                + limit.getClusterIdentifier() + ".";
    }

    private UsageLimit require(String usageLimitId) {
        return find(usageLimitId).orElseThrow(() -> notFound(usageLimitId));
    }

    /** As {@link #require}, with the fault the tag calls model for a resource that is not there. */
    private UsageLimit requireForTagging(String usageLimitId) {
        return find(usageLimitId).orElseThrow(() -> notFoundForTagging(usageLimitId));
    }

    private static AwsException notFound(String usageLimitId) {
        return new AwsException("UsageLimitNotFound", "Usage limit " + usageLimitId + " not found", 404);
    }

    private static AwsException notFoundForTagging(String usageLimitId) {
        return new AwsException("ResourceNotFoundFault", "Usage limit " + usageLimitId + " not found", 404);
    }

    /** The limit of that id in the request's Region, when its cluster is still there. */
    private Optional<UsageLimit> find(String usageLimitId) {
        String region = regionResolver.getRegion();
        return owned.find(usageLimitId).filter(limit -> region.equals(limit.getRegion()));
    }

    /** The request's Region's limits whose cluster is still there, by id. */
    private List<UsageLimit> live() {
        String region = regionResolver.getRegion();
        return owned.live().stream()
                .filter(limit -> region.equals(limit.getRegion()))
                .sorted(Comparator.comparing(UsageLimit::getUsageLimitId))
                .toList();
    }

    /**
     * Whether the cluster of {@code limit} exists in the limit's own Region. An account's cluster identifiers
     * are unique across Regions, so a cluster of that identifier in another Region means the limit's cluster
     * is gone, and the limit with it.
     */
    private boolean clusterExists(UsageLimit limit) {
        return redshift.clusterRegion(regionResolver.getAccountId(), limit.getClusterIdentifier())
                .filter(region -> region.equals(limit.getRegion()))
                .isPresent();
    }

    private static boolean given(String value) {
        return value != null && !value.isBlank();
    }

    private static String requireOneOf(String parameter, String value, Set<String> allowed) {
        if (!allowed.contains(value)) {
            throw new AwsException("InvalidParameterValue",
                    parameter + " must be one of " + allowed.stream().sorted().toList() + ".", 400);
        }
        return value;
    }

    private static void requirePositive(long amount) {
        if (amount < 1) {
            throw new AwsException("InvalidUsageLimit", "Amount must be a positive number.", 400);
        }
    }
}
