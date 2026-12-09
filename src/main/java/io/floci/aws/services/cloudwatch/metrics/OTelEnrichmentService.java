package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * CloudWatch's OTel enrichment of vended metrics, one per account and Region: the user guide's "Each operation applies
 * to your account and is scoped to a single AWS Region." Floci changes state at once, so a start or stop is visible
 * to the next request.
 *
 * <p>Resource tag enrichment, the default, reads the tags through ObservabilityAdmin's resource tags for telemetry,
 * which the account must run in the Region first: "Before calling this operation, you must enable resource tags on
 * telemetry for your account." Enrichment without tags has no prerequisite.
 */
@ApplicationScoped
public class OTelEnrichmentService implements Resettable {
    /** "A maximum of 100 filters is allowed across IncludeFilters and ExcludeFilters combined." */
    static final int MAX_FILTERS = 100;
    /** The model's bound on each list, the selectors and the metric names of one selector alike. */
    private static final int MAX_LIST_SIZE = 100;
    private static final int MAX_NAME_LENGTH = 255;
    /** The pattern the model gives a namespace, as AWS writes it in a refusal. */
    private static final String NAMESPACE_PATTERN = "[^:].*";
    /**
     * The refusal of a start with resource tag enrichment before resource tags on telemetry runs. AWS documents the
     * prerequisite and models no error for the operation but ValidationError, and quotes no message, so this one is
     * the API reference's own sentence.
     */
    static final String TAGS_ON_TELEMETRY_REQUIRED =
            "Before calling this operation, you must enable resource tags on telemetry for your account.";
    /**
     * The refusal of two selectors for one namespace in the same list. AWS documents the rule in the
     * AWS::CloudWatch::OTelEnrichment schema and quotes no message, so this one is that schema's own sentence.
     */
    static final String ONE_SELECTOR_PER_NAMESPACE = "The service enforces a combined cap of 100 selectors across "
            + "IncludeFilters and ExcludeFilters, and rejects more than one selector for the same namespace within "
            + "a direction.";
    /** The refusal of an update while enrichment is stopped, as AWS answers it. */
    static final String NOT_ENABLED = "OTel enrichment is not enabled for this account";

    private final AccountAwareStorageBackend<OTelEnrichment> enrichments;
    private final ObservabilityAdminService observabilityAdmin;
    private final Clock clock;

    @Inject
    public OTelEnrichmentService(StorageFactory storageFactory, ObservabilityAdminService observabilityAdmin) {
        this(storageFactory.create("cloudwatchmetrics", "cw-otel-enrichment.json",
                new TypeReference<Map<String, OTelEnrichment>>() {}), observabilityAdmin, Clock.systemUTC());
    }

    OTelEnrichmentService(AccountAwareStorageBackend<OTelEnrichment> enrichments,
                          ObservabilityAdminService observabilityAdmin, Clock clock) {
        this.enrichments = enrichments;
        this.observabilityAdmin = observabilityAdmin;
        this.clock = clock;
    }

    /**
     * Starts enrichment in {@code region} with the filters and tag setting given, a {@code null} tag setting being
     * its default, {@code true}. A start while enrichment runs "has no effect and does not modify the filters or the
     * tag enrichment setting that are applied", so once the request itself is valid it answers the running
     * configuration.
     */
    public synchronized OTelEnrichment start(String region, List<MetricStreamFilter> includeFilters,
                                             List<MetricStreamFilter> excludeFilters, Boolean enableTagEnrichment) {
        validate(includeFilters, excludeFilters);
        Optional<OTelEnrichment> running = enrichments.get(region);
        if (running.isPresent()) {
            return running.get();
        }
        boolean tags = enableTagEnrichment == null || enableTagEnrichment;
        if (tags && !observabilityAdmin.telemetryEnrichmentRunning(region)) {
            throw new AwsException("ValidationError", TAGS_ON_TELEMETRY_REQUIRED, 400);
        }
        Instant now = clock.instant();
        OTelEnrichment started = new OTelEnrichment(copy(includeFilters), copy(excludeFilters), tags, now, now);
        enrichments.put(region, started);
        return started;
    }

    /**
     * Starts enrichment in {@code region} as {@link #start} does while it is stopped, and answers empty, changing
     * nothing, while it runs. The check and the start hold one lock, so of two callers creating the one enrichment at
     * once only one gets it.
     */
    public synchronized Optional<OTelEnrichment> startIfStopped(String region, List<MetricStreamFilter> includeFilters,
                                                                List<MetricStreamFilter> excludeFilters,
                                                                Boolean enableTagEnrichment) {
        if (enrichments.get(region).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(start(region, includeFilters, excludeFilters, enableTagEnrichment));
    }

    /**
     * Replaces the filters of the enrichment running in {@code region}, both lists as a pair: "a request that
     * specifies only IncludeFilters also clears the stored ExcludeFilters". A {@code null} tag setting keeps the
     * stored one. Enrichment that is not running answers {@code ResourceNotFoundException}, whether it was stopped or
     * never started.
     */
    public synchronized OTelEnrichment update(String region, List<MetricStreamFilter> includeFilters,
                                              List<MetricStreamFilter> excludeFilters, Boolean enableTagEnrichment) {
        validate(includeFilters, excludeFilters);
        return replaceFilters(region, includeFilters, excludeFilters, enableTagEnrichment);
    }

    /**
     * Puts back filters the enrichment running in {@code region} held before, as {@link #update} replaces them, keeping
     * its tag setting. They were accepted when they were written, so they are not validated again: filters that
     * predate a rule added since must still be restorable, or a CloudFormation rollback would fail on the very
     * enrichment it is putting back.
     */
    public synchronized OTelEnrichment restore(String region, List<MetricStreamFilter> includeFilters,
                                               List<MetricStreamFilter> excludeFilters) {
        return replaceFilters(region, includeFilters, excludeFilters, null);
    }

    private OTelEnrichment replaceFilters(String region, List<MetricStreamFilter> includeFilters,
                                          List<MetricStreamFilter> excludeFilters, Boolean enableTagEnrichment) {
        OTelEnrichment running = enrichments.get(region)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", NOT_ENABLED, 404));
        boolean tags = enableTagEnrichment == null ? running.enableTagEnrichment() : enableTagEnrichment;
        OTelEnrichment updated = new OTelEnrichment(copy(includeFilters), copy(excludeFilters), tags,
                running.createdAt(), clock.instant());
        enrichments.put(region, updated);
        return updated;
    }

    /**
     * Stops enrichment in {@code region}, dropping its configuration: the next start stores its own. Stopping
     * enrichment that is stopped, or was never started, changes nothing, as AWS answers both alike.
     */
    public synchronized void stop(String region) {
        enrichments.delete(region);
    }

    /** The enrichment running in {@code region}, empty while it is stopped. */
    public Optional<OTelEnrichment> get(String region) {
        return enrichments.get(region);
    }

    /** The enrichment running in {@code region} of {@code accountId}, for a writer outside any request. */
    public Optional<OTelEnrichment> get(String accountId, String region) {
        return AccountAwareStorageBackend.getInAccount(enrichments, accountId, region);
    }

    @Override
    public void clear() {
        enrichments.clear();
    }

    /**
     * Refuses filters breaking the model's constraints with every violation at once, as AWS lists them, then filters
     * over the combined bound, and then a list naming one namespace twice, which the model cannot express either. A
     * namespace in both lists is allowed: "a metric that both parameters match is not enriched".
     */
    private static void validate(List<MetricStreamFilter> includeFilters, List<MetricStreamFilter> excludeFilters) {
        List<String> violations = new ArrayList<>();
        violations(includeFilters, "includeFilters", violations);
        violations(excludeFilters, "excludeFilters", violations);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        if (size(includeFilters) + size(excludeFilters) > MAX_FILTERS) {
            throw new AwsException("ValidationError", "A maximum of " + MAX_FILTERS
                    + " filters is allowed across IncludeFilters and ExcludeFilters combined.", 400);
        }
        if (namesANamespaceTwice(includeFilters) || namesANamespaceTwice(excludeFilters)) {
            throw new AwsException("ValidationError", ONE_SELECTOR_PER_NAMESPACE, 400);
        }
    }

    /** Whether two of {@code filters} select the same namespace, "matched exactly" and "case-sensitive". */
    private static boolean namesANamespaceTwice(List<MetricStreamFilter> filters) {
        if (filters == null) {
            return false;
        }
        Set<String> namespaces = new HashSet<>();
        for (MetricStreamFilter filter : filters) {
            if (!namespaces.add(filter.getNamespace())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The violations of one list, its members named as AWS names them, {@code includeFilters.1.member.namespace}.
     */
    private static void violations(List<MetricStreamFilter> filters, String path, List<String> violations) {
        if (filters == null) {
            return;
        }
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(path, filters.size(), 0, MAX_LIST_SIZE));
        for (int i = 0; i < filters.size(); i++) {
            String member = path + "." + (i + 1) + ".member";
            String namespace = filters.get(i).getNamespace();
            if (namespace == null) {
                violations.add(SmithyValidationErrors.notNull(member + ".namespace"));
            } else {
                addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(member + ".namespace", namespace,
                        1, MAX_NAME_LENGTH));
                if (namespace.isEmpty() || namespace.charAt(0) == ':') {
                    violations.add(SmithyValidationErrors.pattern(member + ".namespace", namespace,
                            NAMESPACE_PATTERN));
                }
            }
            List<String> metricNames = filters.get(i).getMetricNames();
            addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(member + ".metricNames",
                    metricNames.size(), 0, MAX_LIST_SIZE));
            for (int j = 0; j < metricNames.size(); j++) {
                String name = metricNames.get(j);
                String namePath = member + ".metricNames." + (j + 1) + ".member";
                if (name == null) {
                    violations.add(SmithyValidationErrors.notNull(namePath));
                } else {
                    addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(namePath, name, 1,
                            MAX_NAME_LENGTH));
                }
            }
        }
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    private static int size(List<MetricStreamFilter> filters) {
        return filters == null ? 0 : filters.size();
    }

    /** The filters as stored: copies, so a caller's later change to one reaches nothing stored. */
    private static List<MetricStreamFilter> copy(List<MetricStreamFilter> filters) {
        if (filters == null) {
            return List.of();
        }
        return filters.stream()
                .map(filter -> new MetricStreamFilter(filter.getNamespace(), new ArrayList<>(filter.getMetricNames())))
                .toList();
    }
}
