package io.floci.aws.services.glue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.model.CustomEntityType;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

final class GlueCustomEntityService {
    private static final String ARN_PREFIX = "customEntityType/";
    private static final int MAX_RESULTS = 1000;
    private static final String INVALID = "InvalidInputException";
    private final AccountAwareStorageBackend<CustomEntityType> store;
    private final RegionResolver regions;
    private final ObjectMapper mapper;
    private final ResourceGroupsTaggingService tagging;
    private final SignedMarkers markers = new SignedMarkers();

    GlueCustomEntityService(StorageFactory storageFactory, RegionResolver regions, ObjectMapper mapper,
                            ResourceGroupsTaggingService tagging) {
        this(storageFactory.create("glue", "custom_entity_types.json", new TypeReference<>() {}), regions, mapper, tagging);
    }

    GlueCustomEntityService(AccountAwareStorageBackend<CustomEntityType> store,
                            RegionResolver regions, ObjectMapper mapper, ResourceGroupsTaggingService tagging) {
        this.store = store;
        this.regions = regions;
        this.mapper = mapper;
        this.tagging = tagging;
    }

    synchronized Map<String, Object> create(JsonNode request, String region) {
        requireObject(request);
        String name = patternString(request.get("Name"), "Name");
        String expression = patternString(request.get("RegexString"), "RegexString");
        List<String> words = contextWords(request.get("ContextWords"));
        Map<String, String> tags = tags(request.get("Tags"));
        String account = regions.getAccountId();
        String key = key(region, name);
        if (store.getForAccount(account, key).isPresent()) {
            throw new AwsException("AlreadyExistsException",
                    "A custom entity type with that name already exists in this account.", 400);
        }
        CustomEntityType pattern = new CustomEntityType(name, expression, words);
        String arn = arn(region, name);
        Map<String, String> previousTags = tagging.storedTags(account, region, arn);
        tagging.replaceResourceTags(arn, tags, region);
        try {
            store.putAllAtomicallyForAccount(account, Map.of(key, pattern));
        } catch (RuntimeException failure) {
            rollback(failure, () -> tagging.replaceResourceTags(arn, previousTags, region));
            throw failure;
        }
        return Map.of("Name", name);
    }

    synchronized Map<String, Object> get(JsonNode request, String region) {
        requireObject(request);
        String name = patternString(request.get("Name"), "Name");
        return get(regions.getAccountId(), region, name).response();
    }

    synchronized Map<String, Object> batchGet(JsonNode request, String region) {
        requireObject(request);
        List<String> names = patternStrings(request.get("Names"), "Names", 50);
        String account = regions.getAccountId();
        List<Map<String, Object>> found = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String name : names) {
            Optional<CustomEntityType> definition = store.getForAccount(account, key(region, name));
            if (definition.isPresent()) {
                found.add(definition.get().response());
            } else {
                missing.add(name);
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("CustomEntityTypes", found);
        if (!missing.isEmpty()) {
            response.put("CustomEntityTypesNotFound", missing);
        }
        return response;
    }

    synchronized Map<String, Object> delete(JsonNode request, String region) {
        requireObject(request);
        String name = patternString(request.get("Name"), "Name");
        String account = regions.getAccountId();
        String key = key(region, name);
        CustomEntityType definition = get(account, region, name);
        store.deleteAllAtomicallyForAccounts(Map.of(account, Set.of(key)));
        try {
            tagging.replaceResourceTags(arn(region, name), Map.of(), region);
        } catch (RuntimeException failure) {
            rollback(failure, () -> store.putAllAtomicallyForAccount(account, Map.of(key, definition)));
            throw failure;
        }
        return Map.of("Name", name);
    }

    synchronized Map<String, Object> list(JsonNode request, String region) {
        requireObject(request);
        Integer requestedLimit = Pagination.parseMaxResults(request, "MaxResults", INVALID);
        int limit = requestedLimit == null ? MAX_RESULTS : requestedLimit;
        if (limit < 1 || limit > MAX_RESULTS) {
            throw invalid("MaxResults must be between 1 and " + MAX_RESULTS + ".");
        }
        String token = Pagination.parseNextToken(request, "NextToken", INVALID);
        Map<String, String> filter = tags(request.get("Tags"));
        String account = regions.getAccountId();
        List<CustomEntityType> all = store.scanForAccount(account, key -> key.startsWith(region + "/"))
                .stream()
                .filter(pattern -> filter.isEmpty() || tagging.getTagsForResource(region, arn(region, pattern.name()))
                        .entrySet().containsAll(filter.entrySet()))
                .toList();
        String scope;
        try {
            scope = mapper.writeValueAsString(List.of(account, region, new TreeMap<>(filter)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode a custom-pattern listing scope.", e);
        }
        PaginatedResult<CustomEntityType> page = Pagination.slice(
                all, CustomEntityType::name, limit, token, markers, scope,
                ignored -> invalid("Invalid NextToken."));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("CustomEntityTypes", page.items().stream().map(CustomEntityType::response).toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    private static void rollback(RuntimeException failure, Runnable restorePreviousState) {
        try {
            restorePreviousState.run();
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    static boolean ownsArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "glue") && AwsArnUtils.parse(arn).resource().startsWith(ARN_PREFIX);
    }

    synchronized void tagResource(String arn, Map<String, String> tags, String region) {
        requireTaggable(arn, region);
        tagging.tagResources(List.of(arn), tags, region);
    }

    synchronized void untagResource(String arn, List<String> keys, String region) {
        requireTaggable(arn, region);
        tagging.untagResources(List.of(arn), keys, region);
    }

    synchronized Map<String, String> getTags(String arn, String region) {
        requireTaggable(arn, region);
        return tagging.getTagsForResource(region, arn);
    }

    private void requireTaggable(String arn, String region) {
        String name = AwsArnUtils.parse(arn).resource().substring(ARN_PREFIX.length());
        if (!arn.equals(arn(region, name))) {
            throw new AwsException("EntityNotFoundException", "No custom entity type with ARN " + arn + ".", 400);
        }
        get(regions.getAccountId(), region, name);
    }

    private String arn(String region, String name) {
        return regions.buildArn("glue", region, ARN_PREFIX + name);
    }

    private CustomEntityType get(String account, String region, String name) {
        return store.getForAccount(account, key(region, name)).orElseThrow(() ->
                new AwsException("EntityNotFoundException",
                        "Custom entity type " + name + " was not found.", 400));
    }

    private static String key(String region, String name) {
        return region + "/" + name;
    }

    private static void requireObject(JsonNode request) {
        if (request == null || !request.isObject()) {
            throw invalid("The request must be an object.");
        }
    }

    private static String patternString(JsonNode value, String member) {
        String text = string(value, member, 1, 255);
        if (!text.codePoints().allMatch(point -> point == '\t'
                || point >= 0x20 && point <= 0xD7FF
                || point >= 0xE000 && point <= 0xFFFD
                || point >= 0x10000 && point <= 0x10FFFF)) {
            throw invalid(member + " contains a character outside its supported pattern.");
        }
        return text;
    }

    private static String string(JsonNode value, String member, int minimum, int maximum) {
        if (value == null || !value.isTextual()) {
            throw invalid(member + " must be a string.");
        }
        String text = value.textValue();
        int length = text.codePointCount(0, text.length());
        if (length < minimum || length > maximum) {
            throw invalid(member + " must contain between " + minimum + " and " + maximum + " characters.");
        }
        return text;
    }

    private static List<String> contextWords(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return patternStrings(value, "ContextWords", 20);
    }

    private static List<String> patternStrings(JsonNode value, String member, int maximum) {
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > maximum) {
            throw invalid(member + " must contain between 1 and " + maximum + " strings.");
        }
        List<String> strings = new ArrayList<>();
        for (JsonNode item : value) {
            strings.add(patternString(item, member + "[]"));
        }
        return strings;
    }

    private static Map<String, String> tags(JsonNode value) {
        if (value == null || value.isNull()) {
            return Map.of();
        }
        if (!value.isObject() || value.size() > 50) {
            throw invalid("Tags must be an object containing at most 50 entries.");
        }
        Map<String, String> tags = new LinkedHashMap<>();
        value.properties().forEach(entry -> {
            String key = entry.getKey();
            int length = key.codePointCount(0, key.length());
            if (length < 1 || length > 128) {
                throw invalid("A tag key must contain between 1 and 128 characters.");
            }
            tags.put(key, string(entry.getValue(), "Tags[" + key + "]", 0, 256));
        });
        return Map.copyOf(tags);
    }

    private static AwsException invalid(String message) {
        return new AwsException(INVALID, message, 400);
    }
}
