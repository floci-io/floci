package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.securityhub.model.SecurityHubInsight;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** The custom insights of an account in a Region. Floci has none of the managed ones. */
@ApplicationScoped
public class InsightService implements Resettable {

    private static final int MAX_INSIGHTS = 100;
    private static final int MAX_RESULTS = 100;
    private static final String UNKNOWN = "Cannot find any insight for the given Arn";

    private final AccountAwareStorageBackend<SecurityHubInsight> insights;
    private final SecurityHubService securityHubService;
    private final SecurityHubFindingsService findingsService;
    private final RegionResolver regionResolver;

    /** How many findings have {@code value}. */
    public record Count(String value, long findings) {
    }

    @Inject
    public InsightService(StorageFactory storageFactory, SecurityHubService securityHubService,
                          SecurityHubFindingsService findingsService, RegionResolver regionResolver) {
        this.insights = storageFactory.create("securityhub", "securityhub-insights.json",
                new TypeReference<Map<String, SecurityHubInsight>>() {});
        this.securityHubService = securityHubService;
        this.findingsService = findingsService;
        this.regionResolver = regionResolver;
    }

    public synchronized String create(String region, JsonNode request) {
        securityHubService.requireSubscribed(region);
        SecurityHubRequestShapes.check("CreateInsight", request);
        String groupBy = JsonNodes.asText(request.path("GroupByAttribute"));
        check(request.get("Filters"), groupBy);
        if (inRegion(region).size() >= MAX_INSIGHTS) {
            throw SecurityHubService.limitExceeded("An account can have at most " + MAX_INSIGHTS
                    + " custom insights in a Region.");
        }
        String arn = prefix(region) + UUID.randomUUID();
        insights.put(arn, new SecurityHubInsight(arn, JsonNodes.asText(request.path("Name")),
                request.get("Filters").deepCopy(), groupBy));
        return arn;
    }

    /** All the custom insights, or those of the ARNs named, each of which has to exist. */
    public PaginatedResult<SecurityHubInsight> insights(String region, JsonNode request) {
        securityHubService.requireSubscribed(region);
        SecurityHubRequestShapes.check("GetInsights", request);
        Set<String> arns = new TreeSet<>(JsonNodes.asTexts(request.path("InsightArns")));
        List<SecurityHubInsight> found = arns.isEmpty() ? inRegion(region)
                : arns.stream().map(arn -> require(region, arn)).toList();
        return SecurityHubPages.page(found, SecurityHubInsight::arn, request,
                "GetInsights:" + prefix(region) + ":" + String.join(",", arns));
    }

    public synchronized void update(String region, String arn, JsonNode request) {
        SecurityHubRequestShapes.check("UpdateInsight", request);
        SecurityHubInsight insight = require(region, arn);
        JsonNode filters = request.hasNonNull("Filters") ? request.get("Filters").deepCopy() : insight.filters();
        String groupBy = JsonNodes.asText(request.path("GroupByAttribute"), insight.groupByAttribute());
        check(filters, groupBy);
        insights.put(arn, new SecurityHubInsight(arn, JsonNodes.asText(request.path("Name"), insight.name()),
                filters, groupBy));
    }

    public synchronized void delete(String region, String arn) {
        require(region, arn);
        insights.delete(arn);
    }

    /** The insight whose results are asked for, which AWS refuses in another way than the other operations do. */
    public SecurityHubInsight forResults(String region, String arn) {
        securityHubService.requireSubscribed(region);
        return find(region, arn).orElseThrow(() -> SecurityHubService.invalid(UNKNOWN));
    }

    /**
     * How many of the insight's findings have each value of its attribute, the most frequent first. A finding counts
     * for every value it has, such as each of its resources.
     */
    public List<Count> results(String region, SecurityHubInsight insight) {
        Map<String, Long> counts = new HashMap<>();
        for (ObjectNode finding : findingsService.matching(region,
                FindingFilters.of(insight.filters(), FindingFilters.Use.INSIGHT))) {
            FindingFilters.values(finding, insight.groupByAttribute())
                    .forEach(value -> counts.merge(value, 1L, Long::sum));
        }
        return counts.entrySet().stream().map(count -> new Count(count.getKey(), count.getValue()))
                .sorted(Comparator.comparingLong(Count::findings).reversed().thenComparing(Count::value))
                .limit(MAX_RESULTS).toList();
    }

    @Override
    public void clear() {
        insights.clear();
    }

    private static void check(JsonNode filters, String groupBy) {
        FindingFilters.of(filters, FindingFilters.Use.INSIGHT);
        if (!FindingFilters.groups(groupBy)) {
            throw SecurityHubService.invalid("GroupByAttribute " + groupBy + " is not supported.");
        }
    }

    private SecurityHubInsight require(String region, String arn) {
        securityHubService.requireSubscribed(region);
        return find(region, arn).orElseThrow(() -> SecurityHubService.notFound(UNKNOWN));
    }

    private Optional<SecurityHubInsight> find(String region, String arn) {
        return arn.startsWith(prefix(region)) ? insights.get(arn) : Optional.empty();
    }

    private List<SecurityHubInsight> inRegion(String region) {
        return insights.scanForAccount(regionResolver.getAccountId(), arn -> arn.startsWith(prefix(region))).stream()
                .sorted(Comparator.comparing(SecurityHubInsight::arn)).toList();
    }

    private String prefix(String region) {
        return regionResolver.buildArn("securityhub", region,
                "insight/" + regionResolver.getAccountId() + "/custom/");
    }
}
