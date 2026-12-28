package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The account's cost categories, which the cost reads categorize usage by through {@link #lookup()}.
 *
 * <p>A category's rules take effect from the first day of a month, the current one unless the request gives another of
 * the previous twelve, so an earlier month keeps the rules it had. A deleted category categorizes the months before
 * the current one still.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/manage-cost-categories.html">AWS Cost Categories</a>
 */
@ApplicationScoped
public class CostCategoryService implements Resettable {

    private static final int MAX_CATEGORIES = 50;
    private static final int MONTHS_BACK = 12;
    private static final int DEFAULT_PAGE = 100;

    private final AccountAwareStorageBackend<CostCategory> storage;
    private final ObjectMapper mapper;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final SignedMarkers markers = new SignedMarkers();

    /** On the system clock, as a category's months are compared with those of costs, which run on it too. */
    @Inject
    public CostCategoryService(StorageFactory storageFactory, ObjectMapper mapper, RegionResolver regionResolver) {
        this(storageFactory.create("ce", "cost-categories.json", new TypeReference<Map<String, CostCategory>>() {}),
                mapper, regionResolver, Clock.systemUTC());
    }

    CostCategoryService(AccountAwareStorageBackend<CostCategory> storage, ObjectMapper mapper,
                        RegionResolver regionResolver, Clock clock) {
        this.storage = storage;
        this.mapper = mapper;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public synchronized ObjectNode create(JsonNode request) {
        CostExplorerRequestShapes.check("CreateCostCategoryDefinition", request);
        CostCategory.Definition definition = definition(request);
        Map<String, String> tags = ResourceTags.read(request, false);
        String account = storage.accountId();
        String name = JsonNodes.asText(request.path("Name"));
        List<CostCategory> live = stored(account).stream().filter(CostCategory::live).toList();
        if (live.stream().anyMatch(category -> category.name().equals(name))) {
            throw invalid("A cost category named '" + name + "' already exists.");
        }
        if (live.size() >= MAX_CATEGORIES) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The account's limit of " + MAX_CATEGORIES + " cost categories has been reached.", 400);
        }
        String arn = regionResolver.buildGlobalArn("ce", account, "costcategory/" + UUID.randomUUID());
        storage.putForAccount(account, arn, new CostCategory(name, arn, List.of(definition), tags));
        return started(arn, definition);
    }

    public ObjectNode describe(JsonNode request) {
        CostExplorerRequestShapes.check("DescribeCostCategoryDefinition", request);
        Instant when = effectiveOn(request);
        CostCategory category = storage.getForAccount(storage.accountId(), arn(request)).orElseThrow(this::notFound);
        CostCategory.Definition definition = category.definitionAt(when).orElseThrow(this::notFound);
        ObjectNode response = mapper.createObjectNode();
        ObjectNode detail = response.putObject("CostCategory");
        describe(detail, category, definition);
        detail.put("RuleVersion", definition.ruleVersion());
        detail.set("Rules", definition.rules());
        if (definition.splitChargeRules() != null) {
            detail.set("SplitChargeRules", definition.splitChargeRules());
        }
        return response;
    }

    public synchronized ObjectNode update(JsonNode request) {
        CostExplorerRequestShapes.check("UpdateCostCategoryDefinition", request);
        CostCategory.Definition definition = definition(request);
        CostCategory category = live(arn(request)).orElseThrow(this::notFound);
        storage.putForAccount(storage.accountId(), category.arn(), category.redefined(definition));
        return started(category.arn(), definition);
    }

    public synchronized ObjectNode delete(JsonNode request) {
        CostExplorerRequestShapes.check("DeleteCostCategoryDefinition", request);
        CostCategory category = live(arn(request)).orElseThrow(this::notFound);
        Instant month = startOf(currentMonth());
        String account = storage.accountId();
        category.endedBefore(month).ifPresentOrElse(
                ended -> storage.putForAccount(account, category.arn(), ended),
                () -> storage.deleteForAccount(account, category.arn()));
        return mapper.createObjectNode().put("CostCategoryArn", category.arn()).put("EffectiveEnd", lastSecond(month));
    }

    /** A category is listed under the definition in effect on {@code EffectiveOn}, now by default. */
    public ObjectNode list(JsonNode request) {
        CostExplorerRequestShapes.check("ListCostCategoryDefinitions", request);
        Instant when = effectiveOn(request);
        // Floci associates categories with no resource, so it reports none as supporting a resource type.
        List<CostCategory> effective = !request.path("SupportedResourceTypes").isEmpty() ? List.of()
                : stored(storage.accountId()).stream()
                        .filter(category -> category.definitionAt(when).isPresent()).toList();
        PaginatedResult<CostCategory> page = Pagination.slice(effective,
                category -> category.name() + "/" + category.arn(), pageSize(request),
                JsonNodes.asText(request.path("NextToken"), null), markers,
                "definitions/" + storage.accountId() + "/" + JsonNodes.asText(request.path("EffectiveOn"), "")
                        + "/" + request.path("SupportedResourceTypes"),
                CostCategoryService::invalidToken);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode references = response.putArray("CostCategoryReferences");
        for (CostCategory category : page.items()) {
            CostCategory.Definition definition = category.definitionAt(when).orElseThrow();
            ObjectNode reference = references.addObject();
            describe(reference, category, definition);
            reference.put("NumberOfRules", definition.rules().size());
            ArrayNode values = reference.putArray("Values");
            values(definition).forEach(values::add);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    /** None: the products that associate resources with a category do so from their consoles, which Floci lacks. */
    public ObjectNode listResourceAssociations(JsonNode request) {
        CostExplorerRequestShapes.check("ListCostCategoryResourceAssociations", request);
        String arn = JsonNodes.asText(request.path("CostCategoryArn"), null);
        if (arn != null && live(arn).isEmpty()) {
            throw notFound();
        }
        String token = JsonNodes.asText(request.path("NextToken"), null);
        if (token != null) {
            throw invalidToken(token);
        }
        ObjectNode response = mapper.createObjectNode();
        response.putArray("CostCategoryResourceAssociations");
        return response;
    }

    /** The categories of the caller's account as they stand, to categorize the usage of one request by. */
    CostCategoryLookup lookup() {
        return new CostCategoryLookup(stored(storage.accountId()));
    }

    /** The tags of the category of the caller's account, or empty when {@code arn} names none. */
    Optional<Map<String, String>> tags(String arn) {
        return live(arn).map(category -> new LinkedHashMap<>(category.tags()));
    }

    /** Applies {@code change} to the tags of the category {@code arn} names; false when it names none. */
    synchronized boolean changeTags(String arn, Consumer<Map<String, String>> change) {
        Optional<CostCategory> category = live(arn);
        category.ifPresent(found -> {
            Map<String, String> tags = new LinkedHashMap<>(found.tags());
            change.accept(tags);
            storage.putForAccount(storage.accountId(), arn, found.taggedWith(tags));
        });
        return category.isPresent();
    }

    @Override
    public synchronized void clear() {
        storage.clear();
    }

    private List<CostCategory> stored(String account) {
        return storage.scanForAccount(account, key -> true);
    }

    private Optional<CostCategory> live(String arn) {
        return storage.getForAccount(storage.accountId(), arn).filter(CostCategory::live);
    }

    private CostCategory.Definition definition(JsonNode request) {
        JsonNode splitChargeRules = request.path("SplitChargeRules");
        CostCategoryRules.check(request.path("Rules"), splitChargeRules);
        return new CostCategory.Definition(effectiveStart(request), null,
                JsonNodes.asText(request.path("RuleVersion")), request.get("Rules").deepCopy(),
                JsonNodes.asText(request.path("DefaultValue"), null),
                splitChargeRules.isEmpty() ? null : splitChargeRules.deepCopy());
    }

    private Instant effectiveStart(JsonNode request) {
        YearMonth current = currentMonth();
        if (!request.hasNonNull("EffectiveStart")) {
            return startOf(current);
        }
        Instant start = instant(request, "EffectiveStart");
        YearMonth month = YearMonth.from(start.atOffset(ZoneOffset.UTC));
        if (!start.equals(startOf(month))) {
            throw invalid("EffectiveStart must be the first day of a month.");
        }
        if (month.isAfter(current) || month.isBefore(current.minusMonths(MONTHS_BACK))) {
            throw invalid("EffectiveStart must not be before the previous twelve months or in the future.");
        }
        return start;
    }

    private Instant effectiveOn(JsonNode request) {
        return request.hasNonNull("EffectiveOn") ? instant(request, "EffectiveOn") : clock.instant();
    }

    private static Instant instant(JsonNode request, String field) {
        String text = JsonNodes.asText(request.path(field));
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeException e) {
            throw invalid(field + " '" + text + "' is not a valid date.");
        }
    }

    private YearMonth currentMonth() {
        return YearMonth.from(clock.instant().atOffset(ZoneOffset.UTC));
    }

    static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String lastSecond(Instant endsBefore) {
        return endsBefore.minusSeconds(1).toString();
    }

    private void describe(ObjectNode node, CostCategory category, CostCategory.Definition definition) {
        node.put("CostCategoryArn", category.arn());
        node.put("Name", category.name());
        node.put("EffectiveStart", definition.effectiveStart().toString());
        if (definition.endsBefore() != null) {
            node.put("EffectiveEnd", lastSecond(definition.endsBefore()));
        }
        node.putArray("ProcessingStatus").addObject().put("Component", "COST_EXPLORER").put("Status", "APPLIED");
        if (definition.defaultValue() != null) {
            node.put("DefaultValue", definition.defaultValue());
        }
    }

    private static Set<String> values(CostCategory.Definition definition) {
        List<String> values = new ArrayList<>();
        definition.rules().forEach(rule -> values.add(JsonNodes.asText(rule.path("Value"), null)));
        values.add(definition.defaultValue());
        Set<String> distinct = new LinkedHashSet<>(values);
        distinct.remove(null);
        return distinct;
    }

    private ObjectNode started(String arn, CostCategory.Definition definition) {
        return mapper.createObjectNode().put("CostCategoryArn", arn)
                .put("EffectiveStart", definition.effectiveStart().toString());
    }

    private static String arn(JsonNode request) {
        return JsonNodes.asText(request.path("CostCategoryArn"));
    }

    private static int pageSize(JsonNode request) {
        return request.hasNonNull("MaxResults") ? JsonNodes.intValue(request.get("MaxResults")) : DEFAULT_PAGE;
    }

    private AwsException notFound() {
        return new AwsException("ResourceNotFoundException", "The specified ARN in the request doesn't exist.", 400);
    }

    private static AwsException invalidToken(String token) {
        return invalid("The NextToken is not valid.");
    }

    private static AwsException invalid(String message) {
        return CostAnomalyService.invalid(message);
    }
}
