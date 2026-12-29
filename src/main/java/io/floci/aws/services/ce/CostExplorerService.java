package io.floci.aws.services.ce;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.ResourceUsageEnumerator;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.UsageLine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * AWS Cost Explorer (`ce:*`) emulation.
 * <p>
 * Synthesizes cost and usage from Floci's own resource state, multiplied by
 * the AWS Pricing snapshot served by {@code services/pricing}. Discovery of
 * which services contribute to cost is handled by CDI: every
 * {@code @ApplicationScoped} bean implementing
 * {@link ResourceUsageEnumerator} is auto-injected here, so adding a new
 * Floci service with cost reporting needs no change to this class.
 *
 * @see <a href="https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_Operations_AWS_Cost_Explorer_Service.html">AWS Cost Explorer API</a>
 */
@ApplicationScoped
public class CostExplorerService {

    private static final Logger LOG = Logger.getLogger(CostExplorerService.class);
    private static final int COST_CATEGORY_PAGE = 1000;

    private final ObjectMapper objectMapper;
    private final Instance<ResourceUsageEnumerator> enumerators;
    private final PricingRateLookup rateLookup;
    private final GroupAggregator aggregator;
    private final double monthlyCreditUsd;
    private final CostCategoryService categories;
    private final SignedMarkers markers = new SignedMarkers();

    @Inject
    public CostExplorerService(ObjectMapper objectMapper,
                                Instance<ResourceUsageEnumerator> enumerators,
                                PricingRateLookup rateLookup,
                                CostCategoryService categories,
                                EmulatorConfig config) {
        this.objectMapper = objectMapper;
        this.enumerators = enumerators;
        this.rateLookup = rateLookup;
        this.aggregator = new GroupAggregator(objectMapper);
        this.categories = categories;
        this.monthlyCreditUsd = config.services().ce().creditUsdMonthly();
    }

    public ObjectNode getCostAndUsage(JsonNode request, String defaultRegion) {
        return runCostAndUsage(request, defaultRegion);
    }

    /**
     * Returns the same shape as {@link #getCostAndUsage} for now. Floci's
     * resource-level data is already surfaced through the {@code RESOURCE_ID}
     * dimension, so a caller that wants resource breakdown can issue
     * {@code GetCostAndUsage} with {@code GroupBy=[{Type:DIMENSION,Key:RESOURCE_ID}]}.
     * A separate emit path that returns inline resource attributions can land
     * later if a consumer needs it.
     */
    public ObjectNode getCostAndUsageWithResources(JsonNode request, String defaultRegion) {
        return runCostAndUsage(request, defaultRegion);
    }

    private ObjectNode runCostAndUsage(JsonNode request, String defaultRegion) {
        TimeWindow window = parseTimeWindow(request);
        TimeBucketing.Granularity granularity = TimeBucketing.parseGranularity(
                JsonNodes.asText(request.path("Granularity"), null));
        Set<String> metrics = GroupAggregator.parseMetrics(request.path("Metrics"));
        if (metrics.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'Metrics' failed to satisfy constraint: Member must contain at least 1 element.");
        }
        List<GroupAggregator.GroupBy> groupBys = GroupAggregator.parseGroupBy(request.path("GroupBy"));
        JsonNode filter = request.has("Filter") ? request.get("Filter") : null;
        FilterExpressionEvaluator.check(filter);

        CostCategoryLookup lookup = categories.lookup();
        List<UsageLine> all = lookup.byMonth(collectLines(window.start(), window.end(), defaultRegion));
        // Apply filter once across the full window so the same set is reused
        // per bucket (lines are emitted per request scope, no cross-bucket leakage).
        List<UsageLine> filtered = new ArrayList<>();
        for (UsageLine line : all) {
            if (FilterExpressionEvaluator.matches(filter, line, lookup)) {
                filtered.add(line);
            }
        }

        CostSynthesizer synthesizer = new CostSynthesizer(rateLookup);
        if (monthlyCreditUsd > 0) {
            CreditLineEmitter creditEmitter = new CreditLineEmitter(monthlyCreditUsd);
            List<UsageLine> credits = creditEmitter.emit(filtered.stream(), synthesizer).toList();
            for (UsageLine credit : credits) {
                if (FilterExpressionEvaluator.matches(filter, credit, lookup)) {
                    filtered.add(credit);
                }
            }
        }

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode resultsByTime = response.putArray("ResultsByTime");
        for (TimeBucketing.Bucket bucket : TimeBucketing.split(window.start(), window.end(), granularity)) {
            List<UsageLine> bucketLines = new ArrayList<>();
            for (UsageLine line : filtered) {
                if (overlaps(line, bucket)) {
                    bucketLines.add(scaleToBucket(line, bucket));
                }
            }
            resultsByTime.add(aggregator.buildResultByTime(bucket.start(), bucket.end(),
                    bucketLines, groupBys, metrics, synthesizer, lookup));
        }
        ArrayNode groupDefinitions = response.putArray("GroupDefinitions");
        for (GroupAggregator.GroupBy gb : groupBys) {
            ObjectNode def = groupDefinitions.addObject();
            def.put("Type", gb.type());
            def.put("Key", gb.key());
        }
        response.putArray("DimensionValueAttributes");
        return response;
    }

    public ObjectNode getDimensionValues(JsonNode request, String defaultRegion) {
        TimeWindow window = parseTimeWindow(request);
        String dimension = JsonNodes.asText(request.path("Dimension"), null);
        if (dimension == null || dimension.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'Dimension' failed to satisfy constraint: Member must not be null.");
        }
        String search = JsonNodes.asText(request.path("SearchString"), null);
        JsonNode filter = request.has("Filter") ? request.get("Filter") : null;
        FilterExpressionEvaluator.check(filter);

        Set<String> values = new TreeSet<>();
        CostCategoryLookup lookup = categories.lookup();
        for (UsageLine line : lookup.byMonth(collectLines(window.start(), window.end(), defaultRegion))) {
            if (!FilterExpressionEvaluator.matches(filter, line, lookup)) {
                continue;
            }
            String v = FilterExpressionEvaluator.dimensionValue(dimension, line);
            if (v != null && !v.isEmpty() && (search == null || v.contains(search))) {
                values.add(v);
            }
        }

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("DimensionValues");
        for (String v : values) {
            ObjectNode entry = arr.addObject();
            entry.put("Value", v);
        }
        response.put("ReturnSize", values.size());
        response.put("TotalSize", values.size());
        return response;
    }

    public ObjectNode getTags(JsonNode request, String defaultRegion) {
        TimeWindow window = parseTimeWindow(request);
        String tagKey = JsonNodes.asText(request.path("TagKey"), null);
        String search = JsonNodes.asText(request.path("SearchString"), null);
        JsonNode filter = request.has("Filter") ? request.get("Filter") : null;
        FilterExpressionEvaluator.check(filter);

        Set<String> values = new TreeSet<>();
        Set<String> keys = new TreeSet<>();
        CostCategoryLookup lookup = categories.lookup();
        for (UsageLine line : lookup.byMonth(collectLines(window.start(), window.end(), defaultRegion))) {
            if (!FilterExpressionEvaluator.matches(filter, line, lookup)) {
                continue;
            }
            if (line.tags() == null) {
                continue;
            }
            for (Map.Entry<String, String> tag : line.tags().entrySet()) {
                keys.add(tag.getKey());
                if (tagKey != null && !tagKey.isEmpty()) {
                    if (tagKey.equals(tag.getKey())
                            && (search == null || tag.getValue().contains(search))) {
                        values.add(tag.getValue());
                    }
                }
            }
        }

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Tags");
        Set<String> emit = (tagKey == null || tagKey.isEmpty()) ? keys : values;
        for (String v : emit) {
            arr.add(v);
        }
        response.put("ReturnSize", emit.size());
        response.put("TotalSize", emit.size());
        return response;
    }

    public ObjectNode getReservationCoverage() {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("CoveragesByTime");
        ObjectNode total = response.putObject("Total");
        ObjectNode coverageHours = total.putObject("CoverageHours");
        coverageHours.put("OnDemandHours", "0");
        coverageHours.put("ReservedHours", "0");
        coverageHours.put("TotalRunningHours", "0");
        coverageHours.put("CoverageHoursPercentage", "0");
        return response;
    }

    public ObjectNode getReservationUtilization() {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("UtilizationsByTime");
        ObjectNode total = response.putObject("Total");
        total.put("UtilizationPercentage", "0");
        total.put("UtilizationPercentageInUnits", "0");
        total.put("PurchasedHours", "0");
        total.put("PurchasedUnits", "0");
        total.put("TotalActualHours", "0");
        total.put("TotalActualUnits", "0");
        total.put("UnusedHours", "0");
        total.put("UnusedUnits", "0");
        total.put("OnDemandCostOfRIHoursUsed", "0");
        total.put("NetRISavings", "0");
        total.put("TotalPotentialRISavings", "0");
        total.put("AmortizedUpfrontFee", "0");
        total.put("AmortizedRecurringFee", "0");
        total.put("TotalAmortizedFee", "0");
        total.put("RICostForUnusedHours", "0");
        total.put("RealizedSavings", "0");
        total.put("UnrealizedSavings", "0");
        return response;
    }

    public ObjectNode getSavingsPlansCoverage() {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("SavingsPlansCoverages");
        return response;
    }

    public ObjectNode getSavingsPlansUtilization() {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("SavingsPlansUtilizationsByTime");
        ObjectNode total = response.putObject("Total");
        ObjectNode utilization = total.putObject("Utilization");
        utilization.put("TotalCommitment", "0");
        utilization.put("UsedCommitment", "0");
        utilization.put("UnusedCommitment", "0");
        utilization.put("UtilizationPercentage", "0");
        return response;
    }

    /**
     * The names of the cost categories, or the values of the one named, that some cost of the period has: sorted, a
     * page of {@value #COST_CATEGORY_PAGE} at a time, or by the metrics of {@code SortBy}, the first
     * {@code MaxResults} alone.
     */
    public ObjectNode getCostCategories(JsonNode request, String defaultRegion) {
        TimeWindow window = parseTimeWindow(request);
        if (!window.end().isAfter(window.start())) {
            throw invalid("Start date (and hour) should be before end date (and hour)");
        }
        JsonNode sortBy = request.path("SortBy");
        int limit = costCategoryLimit(request, !sortBy.isEmpty());
        if (!sortBy.isEmpty() && (request.hasNonNull("NextPageToken") || request.hasNonNull("SearchString"))) {
            throw invalid("NextPageToken and SearchString are not supported with SortBy.");
        }
        FilterExpressionEvaluator.check(request.get("Filter"));
        String name = JsonNodes.asText(request.path("CostCategoryName"), "");
        String search = JsonNodes.asText(request.path("SearchString"), "");

        Map<String, Map<String, Double>> found = categorizedCosts(request, window, defaultRegion);
        List<String> entries = new ArrayList<>(found.keySet());
        entries.removeIf(entry -> !entry.contains(search));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode output = response.putArray(name.isEmpty() ? "CostCategoryNames" : "CostCategoryValues");
        List<String> returned;
        int total;
        if (sortBy.isEmpty()) {
            PaginatedResult<String> page = Pagination.slice(entries, Function.identity(), limit,
                    JsonNodes.asText(request.path("NextPageToken"), null), markers, request.path("TimePeriod")
                            + "/" + name + "/" + search + "/" + request.path("Filter"),
                    token -> new AwsException("InvalidNextTokenException", "The NextPageToken is not valid.", 400));
            returned = page.items();
            total = entries.size();
            if (page.nextToken() != null) {
                response.put("NextPageToken", page.nextToken());
            }
        } else {
            entries.sort(costOrder(sortBy, found));
            returned = entries.subList(0, Math.min(limit, entries.size()));
            total = returned.size();
        }
        returned.forEach(output::add);
        response.put("ReturnSize", returned.size());
        response.put("TotalSize", total);
        return response;
    }

    /** The metrics of the usage each category name, or each value of the category named, has, by that name or value. */
    private Map<String, Map<String, Double>> categorizedCosts(JsonNode request, TimeWindow window, String region) {
        String name = JsonNodes.asText(request.path("CostCategoryName"), "");
        JsonNode filter = request.get("Filter");
        CostCategoryLookup lookup = categories.lookup();
        CostSynthesizer synthesizer = new CostSynthesizer(rateLookup);
        Map<String, Map<String, Double>> found = new TreeMap<>();
        for (UsageLine line : lookup.byMonth(collectLines(window.start(), window.end(), region))) {
            // A line with no quantity only shows its service exists: it is no cost.
            if (!FilterExpressionEvaluator.matches(filter, line, lookup) || line.quantity() == 0) {
                continue;
            }
            Set<String> entries = lookup.categorizing(line);
            if (!name.isEmpty()) {
                entries = entries.contains(name) ? Set.of(lookup.value(name, line)) : Set.of();
            }
            for (String entry : entries) {
                Map<String, Double> costs = found.computeIfAbsent(entry, key -> new HashMap<>());
                synthesizer.compute(line).forEach((metric, value) -> costs.merge(metric, value.amount(), Double::sum));
            }
        }
        return found;
    }

    private static int costCategoryLimit(JsonNode request, boolean sorted) {
        Integer requested = Pagination.parseMaxResults(request, "MaxResults", "ValidationException");
        if (requested != null && requested != 0 && !sorted) {
            throw invalid("MaxResults can be specified only with SortBy.");
        }
        return requested == null || requested == 0 ? COST_CATEGORY_PAGE
                : Pagination.checkPageSize(requested, COST_CATEGORY_PAGE, COST_CATEGORY_PAGE, "ValidationException");
    }

    private static Comparator<String> costOrder(JsonNode sortBy, Map<String, Map<String, Double>> costs) {
        Comparator<String> order = (first, second) -> 0;
        for (JsonNode sort : sortBy) {
            String metric = JsonNodes.asText(sort.path("Key"), "");
            if (metric.isEmpty()) {
                throw invalid("SortBy entries must include a Key.");
            }
            Comparator<String> byMetric = Comparator.comparingDouble(
                    entry -> costs.get(entry).getOrDefault(metric, 0.0));
            boolean ascending = "ASCENDING".equals(JsonNodes.asText(sort.path("SortOrder"), ""));
            order = order.thenComparing(ascending ? byMetric : byMetric.reversed());
        }
        return order.thenComparing(Comparator.naturalOrder());
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private List<UsageLine> collectLines(Instant start, Instant end, String region) {
        List<UsageLine> all = new ArrayList<>();
        for (ResourceUsageEnumerator enumerator : enumerators) {
            try {
                enumerator.enumerate(start, end, region).forEach(all::add);
            } catch (Exception e) {
                LOG.warnv(e, "Enumerator {0} failed", enumerator.getClass().getSimpleName());
            }
        }
        return all;
    }

    private TimeWindow parseTimeWindow(JsonNode request) {
        JsonNode tp = request.path("TimePeriod");
        if (!tp.isObject() || tp.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'TimePeriod' failed to satisfy constraint: Member must not be null.");
        }
        Instant start = TimeBucketing.parseDate(JsonNodes.asText(tp.path("Start"), null), "TimePeriod.Start");
        Instant end = TimeBucketing.parseDate(JsonNodes.asText(tp.path("End"), null), "TimePeriod.End");
        return new TimeWindow(start, end);
    }

    private static boolean overlaps(UsageLine line, TimeBucketing.Bucket bucket) {
        return line.periodStart().isBefore(bucket.end()) && line.periodEnd().isAfter(bucket.start());
    }

    /**
     * Returns a copy of {@code line} with quantity scaled to the fraction of the
     * line's window that falls inside {@code bucket}. Keeps daily/hourly outputs
     * proportional when the request window doesn't align to the line's day.
     */
    static UsageLine scaleToBucket(UsageLine line, TimeBucketing.Bucket bucket) {
        Instant overlapStart = line.periodStart().isAfter(bucket.start()) ? line.periodStart() : bucket.start();
        Instant overlapEnd = line.periodEnd().isBefore(bucket.end()) ? line.periodEnd() : bucket.end();
        long lineSeconds = Math.max(1, line.periodEnd().getEpochSecond() - line.periodStart().getEpochSecond());
        long overlapSeconds = Math.max(0, overlapEnd.getEpochSecond() - overlapStart.getEpochSecond());
        double factor = overlapSeconds / (double) lineSeconds;
        return new UsageLine(
                bucket.start(), bucket.end(),
                line.service(), line.region(), line.usageType(), line.operation(),
                line.recordType(), line.linkedAccountId(), line.resourceId(),
                line.tags(),
                line.quantity() * factor,
                line.usageUnit());
    }

    private record TimeWindow(Instant start, Instant end) {}
}
