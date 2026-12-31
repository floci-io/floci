package io.floci.aws.services.bcmpricingcalculator;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.bcmpricingcalculator.model.RateTypePreferences;
import io.floci.aws.services.bcmpricingcalculator.model.WorkloadEstimate;
import io.floci.aws.services.bcmpricingcalculator.model.WorkloadEstimateUsage;
import io.floci.aws.services.pricing.PricingService;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@ApplicationScoped
public class BcmPricingCalculatorService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(BcmPricingCalculatorService.class);

    private static final String BEFORE_DISCOUNTS = "BEFORE_DISCOUNTS";
    private static final int MAX_ESTIMATES_PAGE = 25;
    private static final int MAX_USAGE_PAGE = 300;
    private static final int MAX_TAGS = 200;
    private static final int MONTHS_KEPT = 13;
    private static final String UNPRICED = "No matching usage found for the provided ServiceCode, UsageType, and "
            + "Operation. Check your inputs and try again.";

    public record UsageInput(String serviceCode, String usageType, String operation, String key,
                             String usageAccountId, String group, double amount,
                             Map<String, Object> historicalUsage) {}

    /** What to change of the usage line {@code id}: its group and its amount, each left as it is when null. */
    public record UsageUpdate(String id, String group, Double amount) {}

    /** Why the entry a batch request names by its key or id was refused. */
    public record UsageError(String entry, String errorCode, String errorMessage) {}
    public record UsageBatchResult(List<WorkloadEstimateUsage> items, List<UsageError> errors) {}

    /** The time after {@code after} and before {@code before}, each open when null. */
    public record Period(Instant after, Instant before) {

        private boolean holds(Instant time) {
            return (after == null || time.isAfter(after)) && (before == null || time.isBefore(before));
        }
    }

    private static final String NAMESPACE = "bcm-pricing-calculator";
    private static final String WORKLOAD_ESTIMATE = "workload-estimate/";
    private static final String RESOURCE_TYPE = "WorkloadEstimate";
    private static final String PREFERENCES = "preferences";

    private final StorageBackend<String, WorkloadEstimate> estimates;
    private final StorageBackend<String, WorkloadEstimateUsage> usages;
    /** The one entry each account has, under {@link #PREFERENCES}. */
    private final StorageBackend<String, RateTypePreferences> preferences;
    private final SignedMarkers markers = new SignedMarkers();
    private final RegionResolver regionResolver;
    private final PricingService pricingService;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Inject
    public BcmPricingCalculatorService(StorageFactory storageFactory, RegionResolver regionResolver,
                                       PricingService pricingService, ObjectMapper objectMapper, Clock clock) {
        this.estimates = storageFactory.create("bcmpricingcalculator", "workload-estimates.json",
                new TypeReference<Map<String, WorkloadEstimate>>() {});
        this.usages = storageFactory.create("bcmpricingcalculator", "workload-estimate-usages.json",
                new TypeReference<Map<String, WorkloadEstimateUsage>>() {});
        this.preferences = storageFactory.create("bcmpricingcalculator", "pricing-calculator-preferences.json",
                new TypeReference<Map<String, RateTypePreferences>>() {});
        this.regionResolver = regionResolver;
        this.pricingService = pricingService;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public synchronized WorkloadEstimate create(String name, String clientToken, String rateType,
                                                Map<String, String> tags) {
        String effectiveRate = rateType == null ? BEFORE_DISCOUNTS : rateType;
        refuseSystemTags(tags);

        if (clientToken != null) {
            WorkloadEstimate replay = estimates.scan(_ -> true).stream()
                    .filter(e -> clientToken.equals(e.getClientToken())).findFirst().orElse(null);
            if (replay != null) {
                String createdName = replay.getCreatedName() == null ? replay.getName() : replay.getCreatedName();
                if (!createdName.equals(name) || !replay.getRateType().equals(effectiveRate)) {
                    throw new AwsException("ConflictException", "The idempotency token was reused with different parameters.", 400,
                            Map.of("resourceId", replay.getId(), "resourceType", RESOURCE_TYPE));
                }
                return replay;
            }
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        WorkloadEstimate estimate = new WorkloadEstimate();
        estimate.setId(UUID.randomUUID().toString());
        estimate.setName(name);
        estimate.setOwnerAccountId(regionResolver.getAccountId());
        estimate.setRateType(effectiveRate);
        estimate.setStatus("VALID");
        estimate.setTotalCost(0.0);
        estimate.setCostCurrency("USD");
        estimate.setCreatedAt(now);
        estimate.setRateTimestamp(now);
        estimate.setExpiresAt(now.atOffset(ZoneOffset.UTC).plusMonths(MONTHS_KEPT).toInstant());
        estimate.setClientToken(clientToken);
        estimate.setTags(tags);
        estimates.put(estimate.getId(), estimate);
        return estimate;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names a workload estimate by its id: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the workload estimate whose ARN is {@code arn}, in the request's account, where the handlers read: an
     * ARN of another account names none. A workload estimate records no ARN, so the ARN has to be the one its account
     * and id give in the request's partition, which has no Region; the estimate is read in place by its id, one stored
     * before storage was account-aware included.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        return estimateId(arn)
                .flatMap(id -> AccountAwareStorageBackend.readInAccount(estimates, regionResolver.getAccountId(), id))
                .<Map<String, String>>map(estimate -> new LinkedHashMap<>(estimate.getTags())).orElse(Map.of());
    }

    /** The id in {@code arn} when it is the ARN of a workload estimate of the request's account and partition. */
    private Optional<String> estimateId(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Optional.empty();
        }
        String resource = AwsArnUtils.parse(arn).resource();
        return resource.startsWith(WORKLOAD_ESTIMATE)
                && arn.equals(regionResolver.buildGlobalArn(NAMESPACE, regionResolver.getAccountId(), resource))
                ? Optional.of(resource.substring(WORKLOAD_ESTIMATE.length())) : Optional.empty();
    }

    public Map<String, String> tags(String arn) {
        return tagged(arn).getTags();
    }

    public synchronized void tag(String arn, Map<String, String> tags) {
        WorkloadEstimate estimate = tagged(arn);
        refuseSystemTags(tags);
        Map<String, String> merged = new LinkedHashMap<>(estimate.getTags());
        merged.putAll(tags);
        if (merged.size() > MAX_TAGS) {
            throw new AwsException("ServiceQuotaExceededException",
                    "A resource can have at most " + MAX_TAGS + " tags.", 400,
                    Map.of("resourceId", estimate.getId(), "resourceType", RESOURCE_TYPE));
        }
        estimate.setTags(merged);
        estimates.put(estimate.getId(), estimate);
    }

    public synchronized void untag(String arn, List<String> keys) {
        WorkloadEstimate estimate = tagged(arn);
        Map<String, String> left = new LinkedHashMap<>(estimate.getTags());
        keys.forEach(left::remove);
        estimate.setTags(left);
        estimates.put(estimate.getId(), estimate);
    }

    private WorkloadEstimate tagged(String arn) {
        return estimateId(arn).flatMap(estimates::get).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Resource not found", 400));
    }

    private static void refuseSystemTags(Map<String, String> tags) {
        if (tags != null && tags.keySet().stream().anyMatch(key -> key.startsWith("aws:"))) {
            throw validation("System tags cannot be added/updated by requester");
        }
    }

    public RateTypePreferences preferences() {
        return preferences.get(PREFERENCES).orElse(RateTypePreferences.DEFAULT);
    }

    public synchronized RateTypePreferences updatePreferences(RateTypePreferences update) {
        RateTypePreferences updated = preferences().updatedWith(update);
        preferences.put(PREFERENCES, updated);
        return updated;
    }

    public WorkloadEstimate get(String id) {
        return estimates.get(id).orElseThrow(() -> notFound(id));
    }

    /** A page of the account's workload estimates, the latest created first. */
    public PaginatedResult<WorkloadEstimate> list(Period created, Period expires, List<ListFilter> filters,
                                                  Integer maxResults, String nextToken) {
        List<WorkloadEstimate> matching = estimates.scan(_ -> true).stream()
                .filter(estimate -> created.holds(estimate.getCreatedAt()) && expires.holds(estimate.getExpiresAt()))
                .filter(estimate -> ListFilter.allMatch(filters, name -> switch (name) {
                    case "NAME" -> estimate.getName();
                    case "STATUS" -> estimate.getStatus();
                    default -> null;
                }))
                .toList();
        return page(matching, BcmPricingCalculatorService::latestFirst, maxResults, MAX_ESTIMATES_PAGE, nextToken,
                List.of("ListWorkloadEstimates", created, expires, filters));
    }

    private static String latestFirst(WorkloadEstimate estimate) {
        return "%019d/%s".formatted(Long.MAX_VALUE - estimate.getCreatedAt().toEpochMilli(), estimate.getId());
    }

    /** Renames the workload estimate or moves its expiration date, each left as it is when null. */
    public synchronized WorkloadEstimate update(String id, String name, Instant expiresAt) {
        WorkloadEstimate estimate = get(id);
        if (name != null) {
            if (estimate.getCreatedName() == null) {
                estimate.setCreatedName(estimate.getName());
            }
            estimate.setName(name);
        }
        if (expiresAt != null) {
            estimate.setExpiresAt(expiresAt);
        }
        estimates.put(id, estimate);
        return estimate;
    }

    public synchronized void delete(String id) {
        if (estimates.get(id).isEmpty()) {
            return;
        }
        estimates.delete(id);
        usages.keys().stream().filter(k -> k.startsWith(id + "/")).toList().forEach(usages::delete);
    }

    /** Adds the usage lines that can be priced; every other one is an error of its own, as the API reports them. */
    public synchronized UsageBatchResult batchCreateUsage(String estimateId, List<UsageInput> entries) {
        WorkloadEstimate estimate = get(estimateId);
        List<WorkloadEstimateUsage> items = new ArrayList<>();
        List<UsageError> errors = new ArrayList<>();
        for (UsageInput input : entries) {
            String key = estimateId + "/" + input.key();
            if (usages.get(key).isPresent()) {
                errors.add(new UsageError(input.key(), "CONFLICT", "A usage entry with this key already exists."));
                continue;
            }
            try {
                WorkloadEstimateUsage usage = new WorkloadEstimateUsage();
                usage.setId(UUID.randomUUID().toString());
                usage.setWorkloadEstimateId(estimateId);
                usage.setKey(input.key());
                usage.setServiceCode(input.serviceCode());
                usage.setUsageType(input.usageType());
                usage.setOperation(input.operation());
                usage.setUsageAccountId(input.usageAccountId());
                usage.setGroup(input.group());
                usage.setHistoricalUsage(input.historicalUsage());
                price(usage, input.amount());
                usages.put(key, usage);
                items.add(usage);
            } catch (AwsException e) {
                errors.add(new UsageError(input.key(), "BAD_REQUEST", e.getMessage()));
            }
        }
        recompute(estimate);
        return new UsageBatchResult(items, errors);
    }

    /** Changes the usage lines it can; an unknown id or a refused amount is an error of that line alone. */
    public synchronized UsageBatchResult batchUpdateUsage(String estimateId, List<UsageUpdate> entries) {
        WorkloadEstimate estimate = get(estimateId);
        Map<String, WorkloadEstimateUsage> held = usageById(estimateId);
        List<WorkloadEstimateUsage> items = new ArrayList<>();
        List<UsageError> errors = new ArrayList<>();
        for (UsageUpdate update : entries) {
            WorkloadEstimateUsage usage = held.get(update.id());
            if (usage == null) {
                errors.add(usageNotFound(update.id()));
                continue;
            }
            try {
                if (update.amount() != null) {
                    price(usage, update.amount());
                }
                if (update.group() != null) {
                    usage.setGroup(update.group());
                }
                usages.put(estimateId + "/" + usage.getKey(), usage);
                items.add(usage);
            } catch (AwsException e) {
                errors.add(new UsageError(update.id(), "BAD_REQUEST", e.getMessage()));
            }
        }
        recompute(estimate);
        return new UsageBatchResult(items, errors);
    }

    /** Deletes the usage lines {@code ids} name; returns an error for each the estimate does not hold. */
    public synchronized List<UsageError> batchDeleteUsage(String estimateId, List<String> ids) {
        WorkloadEstimate estimate = get(estimateId);
        Map<String, WorkloadEstimateUsage> held = usageById(estimateId);
        List<UsageError> errors = new ArrayList<>();
        for (String id : ids) {
            WorkloadEstimateUsage usage = held.remove(id);
            if (usage == null) {
                errors.add(usageNotFound(id));
            } else {
                usages.delete(estimateId + "/" + usage.getKey());
            }
        }
        recompute(estimate);
        return errors;
    }

    public PaginatedResult<WorkloadEstimateUsage> listUsage(String estimateId, List<ListFilter> filters,
                                                            Integer maxResults, String nextToken) {
        get(estimateId);
        List<WorkloadEstimateUsage> matching = usageOf(estimateId).stream()
                .filter(usage -> ListFilter.allMatch(filters, name -> attribute(usage, name)))
                .toList();
        return page(matching, WorkloadEstimateUsage::getKey, maxResults, MAX_USAGE_PAGE, nextToken,
                List.of("ListWorkloadEstimateUsage", estimateId, filters));
    }

    private static String attribute(WorkloadEstimateUsage usage, String filter) {
        return switch (filter) {
            case "USAGE_ACCOUNT_ID" -> usage.getUsageAccountId();
            case "SERVICE_CODE" -> usage.getServiceCode();
            case "USAGE_TYPE" -> usage.getUsageType();
            case "OPERATION" -> usage.getOperation();
            case "LOCATION" -> usage.getLocation();
            case "USAGE_GROUP" -> usage.getGroup();
            case "HISTORICAL_USAGE_ACCOUNT_ID" -> historical(usage, "usageAccountId");
            case "HISTORICAL_SERVICE_CODE" -> historical(usage, "serviceCode");
            case "HISTORICAL_USAGE_TYPE" -> historical(usage, "usageType");
            case "HISTORICAL_OPERATION" -> historical(usage, "operation");
            case "HISTORICAL_LOCATION" -> historical(usage, "location");
            default -> null;
        };
    }

    private static String historical(WorkloadEstimateUsage usage, String member) {
        return usage.getHistoricalUsage() == null
                || !(usage.getHistoricalUsage().get(member) instanceof String text) ? null : text;
    }

    /** A page of {@code all}; {@code request} is what a token is good for, with the caller's account. */
    private <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursorOf, Integer maxResults, int maxPage,
                                        String nextToken, List<Object> request) {
        return Pagination.slice(all, cursorOf, maxResults == null ? maxPage : maxResults, nextToken, markers,
                NAMESPACE + ":" + regionResolver.getAccountId() + ":" + request,
                _ -> validation("The nextToken is not valid for this request."));
    }

    private Map<String, WorkloadEstimateUsage> usageById(String estimateId) {
        return usageOf(estimateId).stream()
                .collect(Collectors.toMap(WorkloadEstimateUsage::getId, Function.identity()));
    }

    private static UsageError usageNotFound(String id) {
        return new UsageError(id, "NOT_FOUND", "The workload estimate has no usage with this ID.");
    }

    private void recompute(WorkloadEstimate estimate) {
        double total = usageOf(estimate.getId()).stream().mapToDouble(WorkloadEstimateUsage::getCost).sum();
        estimate.setTotalCost(roundMoney(total));
        estimates.put(estimate.getId(), estimate);
    }

    private List<WorkloadEstimateUsage> usageOf(String estimateId) {
        return usages.scan(k -> k.startsWith(estimateId + "/"));
    }

    /** Gives {@code usage} the amount and what it costs, or leaves it as it is and says why it has no cost. */
    private void price(WorkloadEstimateUsage usage, double amount) {
        if (amount < 0) {
            throw validation("amount is invalid.");
        }
        PricingMatch match = resolvePrice(usage);
        usage.setAmount(amount);
        usage.setUnit(match.unit());
        usage.setCost(roundMoney(amount * match.rate()));
        usage.setCurrency("USD");
        usage.setStatus("VALID");
        usage.setLocation(match.location());
    }

    private PricingMatch resolvePrice(WorkloadEstimateUsage usage) {
        List<PricingService.FilterSpec> filters = new ArrayList<>();
        filters.add(new PricingService.FilterSpec("TERM_MATCH", "usagetype", usage.getUsageType()));
        if (usage.getOperation() != null && !usage.getOperation().isBlank()) {
            filters.add(new PricingService.FilterSpec("TERM_MATCH", "operation", usage.getOperation()));
        }
        ObjectNode response;
        try {
            response = pricingService.getProducts(usage.getServiceCode(), filters, null, null, 10);
        } catch (AwsException e) {
            throw "InvalidParameterException".equals(e.getErrorCode()) ? validation(UNPRICED) : e;
        }
        JsonNode prices = response.path("PriceList");
        if (!prices.isArray() || prices.size() != 1) {
            throw validation(UNPRICED);
        }
        try {
            JsonNode product = objectMapper.readTree(JsonNodes.asText(prices.get(0)));
            JsonNode attrs = product.path("product").path("attributes");
            String location = JsonNodes.asText(attrs.path("regionCode"), null);
            JsonNode onDemand = product.path("terms").path("OnDemand");
            JsonNode term = onDemand.values().iterator().hasNext() ? onDemand.values().iterator().next() : null;
            JsonNode dimensions = term == null ? null : term.path("priceDimensions");
            JsonNode dimension = dimensions != null && dimensions.values().iterator().hasNext()
                    ? dimensions.values().iterator().next() : null;
            if (dimension == null) throw new IllegalArgumentException();
            double rate = Double.parseDouble(JsonNodes.asText(dimension.path("pricePerUnit").path("USD")));
            return new PricingMatch(rate, JsonNodes.asText(dimension.path("unit"), "Usage"), location);
        } catch (JacksonException | IllegalArgumentException e) {
            LOG.warnv(e, "The price list entry of {0} {1} has no price to read", usage.getServiceCode(),
                    usage.getUsageType());
            throw validation(UNPRICED);
        }
    }

    private static double roundMoney(double value) { return Math.round(value * 100_000_000d) / 100_000_000d; }
    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
    private static AwsException notFound(String id) {
        return new AwsException("ResourceNotFoundException",
                "The requested WorkloadEstimate was not found. Check the WorkloadEstimate ID and try again.", 404,
                Map.of("resourceId", id, "resourceType", RESOURCE_TYPE));
    }
    private record PricingMatch(double rate, String unit, String location) {}
}
