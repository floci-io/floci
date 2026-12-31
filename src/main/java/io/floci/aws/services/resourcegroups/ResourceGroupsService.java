package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService.TagFilter;
import io.floci.aws.services.resourcegroupstagging.model.ResourceTagMapping;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

@ApplicationScoped
public class ResourceGroupsService implements Resettable {
    static final String RESOURCE_TYPE = "AWS::EC2::CapacityReservation";
    private static final String POOL_TYPE = "AWS::EC2::CapacityReservationPool";
    private static final String GENERIC_TYPE = "AWS::ResourceGroups::Generic";
    private static final String TAG_QUERY_TYPE = "TAG_FILTERS_1_0";
    private static final String ALL_SUPPORTED = "AWS::AllSupported";
    private static final String MEMBERSHIP_FAILURE = "ResourceGroupsValidationException";
    private static final int MAX_TAGS = 50;
    private static final JsonMapper QUERY_MAPPER = JacksonConfig.jsonMapper();
    static final int MAX_PAGES = 256;
    static final long PAGE_IDLE_MILLIS = 15 * 60 * 1000L;

    private final AccountAwareStorageBackend<ResourceGroup> groups;
    private final Ec2Service ec2;
    private final Clock clock;
    private final BiFunction<String, List<TagFilter>, List<String>> taggedResources;
    private final Map<String, Page> pages = new LinkedHashMap<>();

    /** What is left of a listing: {@code owner} is the ARN of the group listed, or the scope of a search. */
    private record Page(String owner, String generation, List<String> filter,
                        List<String> remaining, long lastRead) {}

    private record Slice(List<String> arns, String nextToken) {}

    private record TagQuery(List<String> resourceTypes, List<TagFilter> tagFilters) {}

    /** One page of ListGroups: the groups in name order and the token for the page after it, if any. */
    public record GroupPage(List<ResourceGroup> groups, String nextToken) {}

    @Inject
    public ResourceGroupsService(StorageFactory storageFactory, Ec2Service ec2, ResourceGroupsTaggingService tagging) {
        this(storageFactory.create("resource-groups", "resource-groups.json",
                new TypeReference<Map<String, ResourceGroup>>() {}), ec2, Clock.systemUTC(),
                (region, filters) -> tagging.getResources(null, filters, null, null, Integer.MAX_VALUE, region)
                        .items().stream().map(ResourceTagMapping::getResourceArn).toList());
    }

    ResourceGroupsService(AccountAwareStorageBackend<ResourceGroup> groups, Ec2Service ec2, Clock clock,
                          BiFunction<String, List<TagFilter>, List<String>> taggedResources) {
        this.groups = groups;
        this.ec2 = ec2;
        this.clock = clock;
        this.taggedResources = taggedResources;
    }

    public synchronized ResourceGroup create(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("CreateGroup", request);
        String name = text(request, "Name", true);
        validName(name);
        if (name.toLowerCase(Locale.ROOT).startsWith("aws")) {
            throw bad("Group names beginning with AWS are reserved.");
        }
        boolean queried = request.hasNonNull("ResourceQuery");
        if (queried && request.hasNonNull("Configuration")) {
            throw bad("A resource group can contain either a Configuration or a ResourceQuery, but not both.");
        }
        Map<String, String> resourceQuery = queried ? resourceQuery(request.get("ResourceQuery")) : null;
        List<Map<String, Object>> configuration = queried ? List.of() : configuration(request.get("Configuration"));
        refuseApplicationMembers(request);
        String description = text(request, "Description", false);
        Map<String, String> tags = tags(request.get("Tags"));
        String key = key(region, name);
        if (groups.getForAccount(account, key).isPresent()) {
            throw bad("A resource group with this name already exists.");
        }
        ResourceGroup group = new ResourceGroup(name,
                AwsArnUtils.Arn.of("resource-groups", region, account, "group/" + name).toString(),
                description, tags, configuration, List.of(), UUID.randomUUID().toString(), resourceQuery);
        groups.putForAccount(account, key, group);
        return group;
    }

    public synchronized ResourceGroup get(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetGroup", request);
        return selected(region, account, request);
    }

    public synchronized ResourceGroup query(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetGroupQuery", request);
        return requireQueried(selected(region, account, request));
    }

    private static ResourceGroup requireQueried(ResourceGroup group) {
        if (group.resourceQuery() == null) {
            throw bad("The group is not defined by a resource query.");
        }
        return group;
    }

    /** Replaces the description; a request without one changes nothing. */
    public synchronized ResourceGroup update(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("UpdateGroup", request);
        ResourceGroup group = selected(region, account, request);
        refuseApplicationMembers(request);
        String description = text(request, "Description", false);
        return description == null ? group : store(region, account, group.withDescription(description));
    }

    public synchronized ResourceGroup updateQuery(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("UpdateGroupQuery", request);
        ResourceGroup group = requireQueried(selected(region, account, request));
        return store(region, account, group.withResourceQuery(resourceQuery(request.get("ResourceQuery")),
                UUID.randomUUID().toString()));
    }

    public synchronized ResourceGroup configured(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetGroupConfiguration", request);
        return requireConfigured(selected(region, account, request));
    }

    public synchronized void putConfiguration(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("PutGroupConfiguration", request);
        ResourceGroup group = requireConfigured(selected(region, account, request));
        store(region, account, group.withConfiguration(configuration(request.get("Configuration"))));
    }

    private static ResourceGroup requireConfigured(ResourceGroup group) {
        if (group.resourceQuery() != null) {
            throw bad("The group is defined by a resource query and has no service configuration.");
        }
        return group;
    }

    /** The tags of the group {@code request} names by its ARN. */
    public synchronized Map<String, String> groupTags(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetTags", request);
        return tagged(region, account, request).tags();
    }

    /** Adds the request's tags, replacing the value of a key the group already has, and returns the added ones. */
    public synchronized Map<String, String> tag(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("Tag", request);
        ResourceGroup group = tagged(region, account, request);
        Map<String, String> added = tags(request.get("Tags"));
        Map<String, String> merged = new LinkedHashMap<>(group.tags());
        merged.putAll(added);
        if (merged.size() > MAX_TAGS) {
            throw bad("A resource group can have at most " + MAX_TAGS + " tags.");
        }
        store(region, account, group.withTags(merged));
        return added;
    }

    /** Removes the tags with the request's keys and returns those keys. */
    public synchronized List<String> untag(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("Untag", request);
        ResourceGroup group = tagged(region, account, request);
        List<String> keys = strings(request.get("Keys"), "Keys");
        Map<String, String> remaining = new LinkedHashMap<>(group.tags());
        keys.forEach(remaining::remove);
        store(region, account, group.withTags(remaining));
        return keys;
    }

    private ResourceGroup tagged(String region, String account, JsonNode request) {
        return selected(region, account, JsonNodeFactory.instance.objectNode().set("Group", request.get("Arn")));
    }

    /**
     * Turns group lifecycle events off, which they always are here. AWS closed the feature to accounts that had not
     * used it, so turning it on is refused.
     */
    public void updateAccountSettings(JsonNode request) {
        ResourceGroupsRequestShapes.check("UpdateAccountSettings", request);
        if ("ACTIVE".equals(text(request, "GroupLifecycleEventsDesiredStatus", false))) {
            throw bad("Group lifecycle events are no longer open to new customers.");
        }
    }

    private static void refuseApplicationMembers(JsonNode request) {
        if (request.hasNonNull("Criticality") || request.hasNonNull("Owner") || request.hasNonNull("DisplayName")) {
            throw bad("Unsupported parameter for this operation");
        }
    }

    private ResourceGroup store(String region, String account, ResourceGroup group) {
        groups.putForAccount(account, key(region, group.name()), group);
        return group;
    }

    /**
     * The groups of {@code account} in {@code region} that pass every filter, in name order. {@code maxResults} and
     * {@code nextToken} are the query-string members of ListGroups; the token names the last group of the page
     * before, so it stays valid while groups come and go.
     */
    public synchronized GroupPage groups(String region, String account, JsonNode request,
                                         String maxResults, String nextToken) {
        ResourceGroupsRequestShapes.check("ListGroups", request);
        int maximum = 50;
        if (maxResults != null) {
            if (!maxResults.matches("[0-9]{1,2}") || Integer.parseInt(maxResults) < 1
                    || Integer.parseInt(maxResults) > 50) {
                throw bad("MaxResults must be between 1 and 50.");
            }
            maximum = Integer.parseInt(maxResults);
        }
        JsonNode filters = request.get("Filters");
        // A token carries the filters it was issued for, so a page asked for with other filters is refused
        // rather than answered from the middle of a different listing.
        String scope = Integer.toHexString(
                (filters == null || filters.isNull() || filters.isEmpty() ? "" : filters.toString()).hashCode());
        String after = nextToken == null || nextToken.isEmpty() ? null : groupAfter(nextToken, scope);
        String prefix = region + "::";
        List<ResourceGroup> matching = groups.scanForAccount(account, key -> key.startsWith(prefix)).stream()
                .filter(group -> after == null || group.name().compareTo(after) > 0)
                .filter(group -> matches(group, filters))
                .sorted(Comparator.comparing(ResourceGroup::name))
                .toList();
        if (matching.size() <= maximum) {
            return new GroupPage(matching, null);
        }
        List<ResourceGroup> page = matching.subList(0, maximum);
        return new GroupPage(page, Base64.getEncoder().encodeToString(
                (scope + "/" + page.getLast().name()).getBytes(StandardCharsets.UTF_8)));
    }

    private static String groupAfter(String token, String scope) {
        requireBase64Token(token);
        String position;
        try {
            position = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw bad("NextToken must be a base64 token.");
        }
        String prefix = scope + "/";
        if (!position.startsWith(prefix) || !isGroupName(position.substring(prefix.length()))) {
            throw bad("NextToken does not match this listing and its filters.");
        }
        return position.substring(prefix.length());
    }

    private static void requireBase64Token(String token) {
        if (token.length() > 8192 || !token.matches("[a-zA-Z0-9+/]*={0,2}")) {
            throw bad("NextToken must be a base64 token.");
        }
    }

    private static boolean matches(ResourceGroup group, JsonNode filters) {
        if (filters == null || filters.isNull()) {
            return true;
        }
        for (JsonNode filter : filters) {
            List<String> values = strings(filter.get("Values"), "Values");
            boolean matched = switch (text(filter, "Name", true)) {
                case "resource-type" -> group.resourceQuery() != null
                        && tagQuery(group.resourceQuery().get("Query")).resourceTypes().stream()
                        .anyMatch(values::contains);
                case "configuration-type" -> group.configuration().stream()
                        .anyMatch(item -> values.contains(String.valueOf(item.get("Type"))));
                // No stored group carries an owner, a display name or a criticality: CreateGroup refuses them.
                default -> false;
            };
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    public List<String> capacityReservationMembers(String region, String account, String groupArn) {
        // EC2 holds its capacity lock; GroupResources calls EC2 while holding this service's monitor.
        // Read the immutable storage snapshot without acquiring that monitor in the reverse order.
        if (!AwsArnUtils.looksLikeArn(groupArn)) {
            throw bad("A capacity reservation group ARN is required.");
        }
        return selected(region, account, JsonNodeFactory.instance.objectNode().put("Group", groupArn)).members();
    }

    public synchronized ResourceGroup delete(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("DeleteGroup", request);
        ResourceGroup group = selected(region, account, request);
        groups.deleteForAccount(account, key(region, group.name()));
        pages.values().removeIf(page -> page.generation().equals(group.generation()));
        return group;
    }

    private static void requireMembership(ResourceGroup group) {
        if (group.resourceQuery() != null) {
            throw bad("Resources cannot be added to or removed from a group that is defined by a resource query.");
        }
    }

    /** The distinct ARNs of a request that adds or removes members, in its order. */
    private static Set<String> resourceArns(JsonNode request) {
        JsonNode resources = request.get("ResourceArns");
        if (resources == null || !resources.isArray() || resources.isEmpty() || resources.size() > 10) {
            throw bad("ResourceArns must contain one to ten resource ARNs.");
        }
        Set<String> requested = new LinkedHashSet<>();
        for (JsonNode resource : resources) {
            if (!resource.isString() || JsonNodes.asText(resource).length() > 2048
                    || !AwsArnUtils.isArn(JsonNodes.asText(resource))) {
                throw bad("ResourceArns must contain valid resource ARNs.");
            }
            requested.add(JsonNodes.asText(resource));
        }
        return requested;
    }

    public synchronized Map<String, Object> add(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GroupResources", request);
        ResourceGroup group = selected(region, account, request);
        requireMembership(group);
        Set<String> requested = resourceArns(request);
        List<String> succeeded = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();
        for (String resource : requested) {
            String failure = reservationFailure(region, account, resource);
            if (failure == null) {
                succeeded.add(resource);
            } else {
                failed.add(Map.of("ResourceArn", resource, "ErrorCode", failure,
                        "ErrorMessage", "The reservation identity or state does not allow membership."));
            }
        }
        // Validate every lookup before changing the stored group, including unexpected backend failures.
        Set<String> members = new LinkedHashSet<>(group.members());
        members.addAll(succeeded);
        store(region, account, group.withMembers(new ArrayList<>(members)));
        return Map.of("Succeeded", succeeded, "Failed", failed, "Pending", List.of());
    }

    /** Removes members from a group GroupResources fills; a resource that is not a member is reported as failed. */
    public synchronized Map<String, Object> remove(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("UngroupResources", request);
        ResourceGroup group = selected(region, account, request);
        requireMembership(group);
        Set<String> members = new LinkedHashSet<>(group.members());
        List<String> succeeded = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();
        for (String resource : resourceArns(request)) {
            if (members.remove(resource)) {
                succeeded.add(resource);
            } else {
                failed.add(Map.of("ResourceArn", resource, "ErrorCode", MEMBERSHIP_FAILURE,
                        "ErrorMessage", "The resource is not a member of the group."));
            }
        }
        store(region, account, group.withMembers(new ArrayList<>(members)));
        return Map.of("Succeeded", succeeded, "Failed", failed, "Pending", List.of());
    }

    private String reservationFailure(String region, String account, String resource) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        if (!arn.partition().equals(AwsRegions.partitionFor(region)) || !arn.service().equals("ec2")
                || !arn.resource().startsWith("capacity-reservation/")) {
            return "ResourceArnValidationException";
        }
        if (!arn.region().equals(region)) {
            return "ValidationException";
        }
        if (!arn.accountId().equals(account)
                || !arn.resource().matches("capacity-reservation/cr-[0-9a-f]{17}")) {
            return MEMBERSHIP_FAILURE;
        }
        List<CapacityReservation> found;
        try {
            found = ec2.describeCapacityReservations(region,
                    List.of(arn.resource().substring("capacity-reservation/".length())), Map.of());
        } catch (AwsException error) {
            if ("InvalidCapacityReservationId.NotFound".equals(error.getErrorCode())) {
                return MEMBERSHIP_FAILURE;
            }
            throw error;
        }
        if (found.size() != 1 || !resource.equals(found.getFirst().getCapacityReservationArn())
                || !account.equals(found.getFirst().getOwnerId())) {
            throw new AwsException("InternalServerErrorException", "Reservation lookup returned an inconsistent identity.", 500);
        }
        return "active".equals(found.getFirst().getState()) ? null : MEMBERSHIP_FAILURE;
    }

    public Map<String, Object> list(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("ListGroupResources", request);
        ResourceGroup group = selected(region, account, request);
        // A tag query reads the resources of every service, so it is answered before this service's monitor is held.
        List<String> members = group.resourceQuery() == null ? group.members()
                : taggedResources.apply(region, tagQuery(group.resourceQuery().get("Query")).tagFilters());
        synchronized (this) {
            return page(group, members, request);
        }
    }

    /** The resources a query matches, as a group defined by that query would list them. */
    public Map<String, Object> search(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("SearchResources", request);
        Map<String, String> query = resourceQuery(request.get("ResourceQuery"));
        List<String> matching = taggedResources.apply(region, tagQuery(query.get("Query")).tagFilters());
        Slice slice;
        synchronized (this) {
            slice = slice("search/" + account + "/" + region, "", List.copyOf(query.values()), matching, request);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ResourceIdentifiers", identifiers(slice.arns(), true));
        response.put("QueryErrors", List.of());
        if (slice.nextToken() != null) {
            response.put("NextToken", slice.nextToken());
        }
        return response;
    }

    private Map<String, Object> page(ResourceGroup group, List<String> members, JsonNode request) {
        boolean queried = group.resourceQuery() != null;
        List<String> filter = queried ? queryFilter(request.get("Filters")) : filter(request.get("Filters"));
        Slice slice = slice(group.arn(), group.generation(), filter, members, request);
        List<Map<String, String>> identifiers = identifiers(slice.arns(), queried);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ResourceIdentifiers", identifiers);
        response.put("Resources", identifiers.stream().map(identifier -> Map.of("Identifier", identifier)).toList());
        if (slice.nextToken() != null) {
            response.put("NextToken", slice.nextToken());
        }
        return response;
    }

    // Floci has no table from an ARN to its CloudFormation type, so a queried resource is named by its ARN alone.
    private static List<Map<String, String>> identifiers(List<String> arns, boolean queried) {
        return arns.stream().map(arn -> queried ? Map.of("ResourceArn", arn)
                : Map.of("ResourceArn", arn, "ResourceType", RESOURCE_TYPE)).toList();
    }

    /** The page of {@code members} the request asks for; the caller holds this service's monitor. */
    private Slice slice(String owner, String generation, List<String> filter, List<String> members,
                        JsonNode request) {
        int maximum = 50;
        if (request.has("MaxResults")) {
            JsonNode value = request.get("MaxResults");
            if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value) || JsonNodes.intValue(value) < 1 || JsonNodes.intValue(value) > 50) {
                throw bad("MaxResults must be between 1 and 50.");
            }
            maximum = JsonNodes.intValue(value);
        }
        String token = text(request, "NextToken", false);
        if (token != null) {
            requireBase64Token(token);
        }
        long now = clock.millis();
        pages.values().removeIf(page -> now - page.lastRead() >= PAGE_IDLE_MILLIS);
        List<String> selected;
        if (token == null) {
            selected = members;
        } else {
            Page page = pages.get(token);
            if (page == null || !page.owner().equals(owner)
                    || !page.generation().equals(generation) || !page.filter().equals(filter)) {
                throw bad("NextToken does not match this listing, or has expired.");
            }
            pages.remove(token);
            pages.put(token, new Page(page.owner(), page.generation(), page.filter(), page.remaining(), now));
            Set<String> current = new HashSet<>(members);
            selected = page.remaining().stream().filter(current::contains).toList();
        }
        if (selected.size() <= maximum) {
            return new Slice(selected, null);
        }
        if (pages.size() >= MAX_PAGES) {
            pages.remove(pages.keySet().iterator().next());
        }
        String next = Base64.getEncoder().encodeToString(
                UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
        pages.put(next, new Page(owner, generation, filter,
                List.copyOf(selected.subList(maximum, selected.size())), now));
        return new Slice(selected.subList(0, maximum), next);
    }

    private ResourceGroup selected(String region, String account, JsonNode request) {
        if (request.has("Group") && request.has("GroupName")) {
            throw bad("Specify Group or GroupName, not both.");
        }
        String selected = text(request, request.has("Group") ? "Group" : "GroupName", true);
        String name = selected;
        if (AwsArnUtils.looksLikeArn(selected)) {
            if (!AwsArnUtils.isArn(selected)) {
                throw bad("Invalid group ARN.");
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(selected);
            if (!arn.partition().equals(AwsRegions.partitionFor(region)) || !arn.service().equals("resource-groups")
                    || !arn.region().equals(region) || !arn.accountId().equals(account)
                    || !arn.resource().startsWith("group/")) {
                throw bad("The group ARN must belong to the calling account and region.");
            }
            name = arn.resource().substring("group/".length());
        }
        validName(name);
        ResourceGroup group = groups.getForAccount(account, key(region, name))
                .orElseThrow(() -> new AwsException("NotFoundException", "The resource group was not found.", 404));
        String expected = AwsArnUtils.Arn.of("resource-groups", region, account, "group/" + name).toString();
        if (!group.arn().equals(expected)) {
            throw new AwsException("InternalServerErrorException", "Stored group identity is inconsistent.", 500);
        }
        return group;
    }

    private static List<Map<String, Object>> configuration(JsonNode configuration) {
        if (configuration == null || !configuration.isArray() || configuration.size() != 2) {
            throw bad("A capacity reservation pool Configuration is required.");
        }
        Set<String> types = new LinkedHashSet<>();
        for (JsonNode item : configuration) {
            requireObject(item);
            String type = text(item, "Type", true);
            if (!types.add(type)) {
                throw bad("Configuration types must be distinct.");
            }
            JsonNode parameters = item.get("Parameters");
            if (POOL_TYPE.equals(type)) {
                if (parameters != null && (!parameters.isArray() || !parameters.isEmpty())) {
                    throw bad("CapacityReservationPool does not accept these parameters.");
                }
            } else if (GENERIC_TYPE.equals(type)) {
                if (parameters == null || !parameters.isArray() || parameters.size() != 1) {
                    throw bad("The allowed-resource-types parameter is required.");
                }
                JsonNode parameter = parameters.get(0);
                requireObject(parameter);
                JsonNode values = parameter.get("Values");
                if (!"allowed-resource-types".equals(text(parameter, "Name", true))
                        || values == null || !values.isArray() || values.size() != 1
                        || !values.get(0).isString() || !RESOURCE_TYPE.equals(JsonNodes.asText(values.get(0)))) {
                    throw bad("Only CapacityReservation resources are supported.");
                }
            } else {
                throw bad("Only capacity reservation pool configurations are supported.");
            }
        }
        return List.of(Map.of("Type", POOL_TYPE), Map.of("Type", GENERIC_TYPE, "Parameters",
                List.of(Map.of("Name", "allowed-resource-types", "Values", List.of(RESOURCE_TYPE)))));
    }

    private static Map<String, String> resourceQuery(JsonNode query) {
        String type = text(query, "Type", true);
        if (!TAG_QUERY_TYPE.equals(type)) {
            throw bad("Only TAG_FILTERS_1_0 resource queries are supported.");
        }
        String text = text(query, "Query", true);
        if (!tagQuery(text).resourceTypes().equals(List.of(ALL_SUPPORTED))) {
            throw bad("Only the AWS::AllSupported resource type filter is supported.");
        }
        Map<String, String> stored = new LinkedHashMap<>();
        stored.put("Type", type);
        stored.put("Query", text);
        return stored;
    }

    private static TagQuery tagQuery(String text) {
        JsonNode root;
        try {
            root = QUERY_MAPPER.readTree(text);
        } catch (JacksonException error) {
            throw bad("Query must be a JSON object.");
        }
        requireObject(root);
        List<String> types = strings(root.get("ResourceTypeFilters"), "ResourceTypeFilters");
        List<TagFilter> tagFilters = new ArrayList<>();
        JsonNode filters = root.get("TagFilters");
        if (filters != null && !filters.isNull()) {
            if (!filters.isArray()) {
                throw bad("TagFilters must be a list.");
            }
            for (JsonNode filter : filters) {
                requireObject(filter);
                tagFilters.add(new TagFilter(text(filter, "Key", true), strings(filter.get("Values"), "Values")));
            }
        }
        return new TagQuery(types.isEmpty() ? List.of(ALL_SUPPORTED) : types, tagFilters);
    }

    private static List<String> strings(JsonNode values, String field) {
        if (values == null || values.isNull()) {
            return List.of();
        }
        if (!values.isArray()) {
            throw bad(field + " must be a list of strings.");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isString()) {
                throw bad(field + " must be a list of strings.");
            }
            result.add(JsonNodes.asText(value));
        }
        return result;
    }

    private static List<String> queryFilter(JsonNode filters) {
        if (filters != null && !filters.isNull() && !(filters.isArray() && filters.isEmpty())) {
            throw bad("Filters are not supported for a group that is defined by a resource query.");
        }
        return List.of();
    }

    private static List<String> filter(JsonNode filters) {
        if (filters == null || filters.isArray() && filters.isEmpty()) {
            return List.of();
        }
        if (!filters.isArray() || filters.size() != 1) {
            throw bad("Only one resource-type filter is supported.");
        }
        JsonNode filter = filters.get(0);
        requireObject(filter);
        JsonNode values = filter.get("Values");
        if (!"resource-type".equals(text(filter, "Name", true)) || values == null
                || !values.isArray() || values.isEmpty() || values.size() > 5) {
            throw bad("Invalid resource-type filter.");
        }
        for (JsonNode value : values) {
            if (!value.isString() || !RESOURCE_TYPE.equals(JsonNodes.asText(value))) {
                throw bad("The resource type is not allowed by the group configuration.");
            }
        }
        return List.of(RESOURCE_TYPE);
    }

    private static Map<String, String> tags(JsonNode tags) {
        Map<String, String> result = new LinkedHashMap<>();
        if (tags == null || tags.isNull()) {
            return result;
        }
        if (!tags.isObject() || tags.size() > MAX_TAGS) {
            throw bad("Tags must be an object containing at most " + MAX_TAGS + " entries.");
        }
        tags.properties().iterator().forEachRemaining(entry -> {
            result.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
        });
        return result;
    }

    private static void validName(String name) {
        if (!isGroupName(name)) {
            throw bad("Invalid resource group name.");
        }
    }

    private static boolean isGroupName(String name) {
        return name != null && name.matches("[A-Za-z0-9_.-]{1,300}");
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }

    /**
     * The tags of the group whose ARN is {@code arn} in {@code account}, read in place under the key the handlers read,
     * its name in the ARN's Region, and matched on the whole ARN it records; none when there is no such group. A group
     * is stored whole, so the read is of one whole set.
     */
    Map<String, String> groupTagsInAccount(String account, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith("group/")) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(groups, account,
                        key(parsed.region(), parsed.resource().substring("group/".length())))
                .filter(group -> arn.equals(group.arn()))
                .map(ResourceGroup::tags).orElse(Map.of());
    }

    private static String text(JsonNode object, String field, boolean required) {
        JsonNode value = object.get(field);
        if ((value == null || value.isNull()) && !required) {
            return null;
        }
        if (value == null || !value.isString() || required && JsonNodes.asText(value).isEmpty()) {
            throw bad(field + " must be a string.");
        }
        return JsonNodes.asText(value);
    }

    private static void requireObject(JsonNode request) {
        if (request == null || !request.isObject()) {
            throw bad("A JSON object is required.");
        }
    }

    private static AwsException bad(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    @Override
    public synchronized void clear() {
        groups.clear();
        pages.clear();
    }
}
