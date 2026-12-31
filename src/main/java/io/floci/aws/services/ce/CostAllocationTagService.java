package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The account's cost allocation tags: the tag keys its resources carry, in every Region, and those whose status was
 * changed while one did.
 *
 * <p>A status is recorded and answered, and does not hide a tag from the cost reads: {@code GetTags}, a {@code Tags}
 * filter and a {@code TAG} group see the tags of every resource, activated or not.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/cost-alloc-tags.html">AWS cost allocation tags</a>
 */
@ApplicationScoped
public class CostAllocationTagService implements Resettable {

    private static final int MAX_ACTIVE = 500;
    private static final int DEFAULT_PAGE = 100;

    private final AccountAwareStorageBackend<CostAllocationTag> storage;
    private final ResourceGroupsTaggingService tagging;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final SignedMarkers markers = new SignedMarkers();

    @Inject
    public CostAllocationTagService(StorageFactory storageFactory, ResourceGroupsTaggingService tagging,
                                    ObjectMapper mapper, Clock clock) {
        this.storage = storageFactory.create("ce", "cost-allocation-tags.json",
                new TypeReference<Map<String, CostAllocationTag>>() {});
        this.tagging = tagging;
        this.mapper = mapper;
        this.clock = clock;
    }

    public ObjectNode list(JsonNode request) {
        CostExplorerRequestShapes.check("ListCostAllocationTags", request);
        Set<String> keys = distinct(request.path("TagKeys"), "TagKeys");
        String status = JsonNodes.asText(request.path("Status"), null);
        String type = JsonNodes.asText(request.path("Type"), null);
        List<CostAllocationTag> tags = known().values().stream()
                .filter(tag -> keys.isEmpty() || keys.contains(tag.tagKey()))
                .filter(tag -> status == null || status.equals(tag.status()))
                .filter(tag -> type == null || type.equals(tag.type()))
                .toList();
        int limit = request.hasNonNull("MaxResults") ? JsonNodes.intValue(request.get("MaxResults")) : DEFAULT_PAGE;
        PaginatedResult<CostAllocationTag> page = Pagination.slice(tags, CostAllocationTag::tagKey, limit,
                JsonNodes.asText(request.path("NextToken"), null), markers, String.join("/", storage.accountId(),
                        String.valueOf(status), String.valueOf(type), keys.toString()),
                token -> new AwsException("InvalidNextTokenException", "The NextToken is not valid.", 400));
        ObjectNode response = mapper.createObjectNode();
        ArrayNode output = response.putArray("CostAllocationTags");
        for (CostAllocationTag tag : page.items()) {
            ObjectNode node = output.addObject().put("TagKey", tag.tagKey()).put("Type", tag.type())
                    .put("Status", tag.status());
            if (tag.lastUpdated() != null) {
                node.put("LastUpdatedDate", tag.lastUpdated().toString());
            }
            if (tag.lastUsed() != null) {
                node.put("LastUsedDate", tag.lastUsed().toString());
            }
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    /** Changes the status of the keys that exist, all of them or, over the quota or with no key existing, none. */
    public synchronized ObjectNode updateStatus(JsonNode request) {
        CostExplorerRequestShapes.check("UpdateCostAllocationTagsStatus", request);
        Map<String, String> requested = new LinkedHashMap<>();
        for (JsonNode entry : request.path("CostAllocationTagsStatus")) {
            String key = JsonNodes.asText(entry.path("TagKey"));
            if (requested.put(key, JsonNodes.asText(entry.path("Status"))) != null) {
                throw duplicate("CostAllocationTagsStatus", key);
            }
        }
        Map<String, CostAllocationTag> known = known();
        if (requested.keySet().stream().noneMatch(known::containsKey)) {
            throw CostAnomalyService.invalid("None of the tag keys exist: " + String.join(", ", requested.keySet()));
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        List<CostAllocationTag> changed = new ArrayList<>();
        ObjectNode response = mapper.createObjectNode();
        ArrayNode errors = response.putArray("Errors");
        requested.forEach((key, status) -> {
            CostAllocationTag tag = known.get(key);
            if (tag == null) {
                errors.addObject().put("TagKey", key).put("Code", "404").put("Message", "tag key missing");
            } else if (!status.equals(tag.status())) {
                changed.add(tag.changedTo(status, now));
            }
        });
        changed.forEach(tag -> known.put(tag.tagKey(), tag));
        boolean activates = changed.stream().anyMatch(tag -> CostAllocationTag.ACTIVE.equals(tag.status()));
        if (activates && known.values().stream()
                .filter(tag -> CostAllocationTag.ACTIVE.equals(tag.status())).count() > MAX_ACTIVE) {
            throw CostAnomalyService.invalid(
                    "The account's limit of " + MAX_ACTIVE + " active cost allocation tag keys would be exceeded.");
        }
        String account = storage.accountId();
        changed.forEach(tag -> storage.putForAccount(account, tag.tagKey(), tag));
        return response;
    }

    @Override
    public synchronized void clear() {
        storage.clear();
    }

    /**
     * The account's tags by key: every key a resource carries now, and those with a status of their own. The month one
     * of the latter is seen in is recorded, so that it stays the last once no resource carries the key.
     */
    private synchronized Map<String, CostAllocationTag> known() {
        Map<String, CostAllocationTag> known = new TreeMap<>();
        String account = storage.accountId();
        for (CostAllocationTag tag : storage.scanForAccount(account, key -> true)) {
            known.put(tag.tagKey(), tag);
        }
        Instant month = CostCategoryService.startOf(YearMonth.from(clock.instant().atOffset(ZoneOffset.UTC)));
        for (String key : tagging.tagKeysInEveryRegion()) {
            CostAllocationTag stored = known.get(key);
            CostAllocationTag used = (stored == null ? CostAllocationTag.unchanged(key) : stored).usedIn(month);
            if (stored != null && !used.equals(stored)) {
                storage.putForAccount(account, key, used);
            }
            known.put(key, used);
        }
        return known;
    }

    private static Set<String> distinct(JsonNode values, String field) {
        Set<String> distinct = new HashSet<>();
        for (JsonNode value : values) {
            String text = JsonNodes.asText(value);
            if (!distinct.add(text)) {
                throw duplicate(field, text);
            }
        }
        return distinct;
    }

    private static AwsException duplicate(String field, String key) {
        return CostAnomalyService.invalid(field + " lists the tag key '" + key + "' more than once.");
    }
}
