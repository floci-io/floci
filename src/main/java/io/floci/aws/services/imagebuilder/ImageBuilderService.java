package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.imagebuilder.model.IdempotentRecord;
import io.floci.aws.services.imagebuilder.model.InfrastructureConfiguration;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * EC2 Image Builder settings service storing infrastructure configurations and resource tags per account and Region.
 */
@ApplicationScoped
public class ImageBuilderService implements Resettable, TagHandler {

    static final String SERVICE = "imagebuilder";

    private static final String INFRA_CONFIG_RESOURCE_PREFIX = "infrastructure-configuration/";
    private static final String OP_CREATE_INFRA = "CreateInfrastructureConfiguration";
    private static final String OP_UPDATE_INFRA = "UpdateInfrastructureConfiguration";
    private static final int DEFAULT_MAX_RESULTS = 25;
    private static final int MAX_RESULTS_LIMIT = 100;
    private static final Pattern NAME_PATTERN = Pattern.compile("^[-_A-Za-z0-9][-_A-Za-z0-9 ]{1,126}[-_A-Za-z0-9]$");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AccountAwareStorageBackend<InfrastructureConfiguration> infraConfigs;
    private final AccountAwareStorageBackend<IdempotentRecord> idempotentTokens;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object lock = new Object();

    @Inject
    public ImageBuilderService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this(storageFactory.create(SERVICE, "imagebuilder-infra-configs.json",
                        new TypeReference<Map<String, InfrastructureConfiguration>>() { }),
                storageFactory.create(SERVICE, "imagebuilder-idempotent-tokens.json",
                        new TypeReference<Map<String, IdempotentRecord>>() { }),
                regionResolver, clock);
    }

    ImageBuilderService(AccountAwareStorageBackend<InfrastructureConfiguration> infraConfigs,
                        AccountAwareStorageBackend<IdempotentRecord> idempotentTokens,
                        RegionResolver regionResolver,
                        Clock clock) {
        this.infraConfigs = infraConfigs;
        this.idempotentTokens = idempotentTokens;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public ObjectNode createInfrastructureConfiguration(JsonNode body, String region) {
        String name = requireNonBlank(body, "name");
        validateName(name);
        String instanceProfileName = requireNonBlank(body, "instanceProfileName");
        String clientToken = requireNonBlank(body, "clientToken");
        String description = optionalNonEmptyString(body, "description");
        List<String> instanceTypes = optionalStringList(body, "instanceTypes");
        List<String> securityGroupIds = optionalStringList(body, "securityGroupIds");
        String subnetId = optionalString(body, "subnetId");
        Map<String, Object> logging = optionalObjectMap(body, "logging");
        String keyPair = optionalString(body, "keyPair");
        Boolean terminateOnFailure = optionalBoolean(body, "terminateInstanceOnFailure");
        Boolean terminateOnCompletion = optionalBoolean(body, "terminateInstanceOnCompletion");
        String parentInstance = optionalString(body, "parentInstance");
        String snsTopicArn = optionalString(body, "snsTopicArn");
        Map<String, String> resourceTags = optionalStringMap(body, "resourceTags");
        Map<String, Object> metadataOptions = optionalObjectMap(body, "instanceMetadataOptions");
        Map<String, Object> placement = optionalObjectMap(body, "placement");
        Map<String, String> tags = optionalTags(body);
        checkDryRun(body);

        String normalizedName = normalizeName(name);
        String arn = regionResolver.buildArn(SERVICE, region, INFRA_CONFIG_RESOURCE_PREFIX + normalizedName);
        String digest = requestDigest(body, "clientToken");
        String tokenKey = tokenKey(region, OP_CREATE_INFRA, clientToken);

        synchronized (lock) {
            ObjectNode replay = checkIdempotentReplay(tokenKey, clientToken, digest);
            if (replay != null) {
                return replay;
            }

            if (infraConfigs.get(arn).isPresent()) {
                throw new AwsException("ResourceAlreadyExistsException",
                        "Infrastructure configuration with name '" + name + "' already exists.", 400);
            }

            String now = Instant.now(clock).toString();
            InfrastructureConfiguration created = new InfrastructureConfiguration(
                    arn,
                    name,
                    description,
                    instanceTypes,
                    instanceProfileName,
                    securityGroupIds,
                    subnetId,
                    logging,
                    keyPair,
                    terminateOnFailure,
                    terminateOnCompletion,
                    parentInstance,
                    snsTopicArn,
                    now,
                    now,
                    resourceTags,
                    metadataOptions,
                    placement,
                    tags,
                    region);

            infraConfigs.put(arn, created);
            idempotentTokens.put(tokenKey, new IdempotentRecord(OP_CREATE_INFRA, digest, arn, clientToken, false));
            return writeIdempotentResponse(clientToken, arn);
        }
    }

    public ObjectNode getInfrastructureConfiguration(String arn, String region) {
        String checkedArn = requireArn(arn, "infrastructureConfigurationArn");
        synchronized (lock) {
            InfrastructureConfiguration config = requireConfig(checkedArn, region);
            ObjectNode response = MAPPER.createObjectNode();
            response.put("requestId", requestId());
            response.set("infrastructureConfiguration", toDetailNode(config));
            return response;
        }
    }

    public ObjectNode listInfrastructureConfigurations(JsonNode body, String region) {
        JsonNode request = body == null || body.isNull() ? MAPPER.createObjectNode() : body;
        int maxResults = parseMaxResults(request);
        String nextToken = optionalString(request, "nextToken");
        List<String> nameFilters = extractNameFilters(request);

        List<InfrastructureConfiguration> matching = new ArrayList<>();
        synchronized (lock) {
            for (String key : infraConfigs.keys()) {
                InfrastructureConfiguration config = infraConfigs.get(key).orElse(null);
                if (config == null || !region.equals(config.region())) {
                    continue;
                }
                if (matchesNameFilters(config.name(), nameFilters)) {
                    matching.add(config);
                }
            }
        }
        matching.sort(Comparator.comparing(InfrastructureConfiguration::name));

        PaginatedResult<InfrastructureConfiguration> page = Pagination.paginate(
                matching, InfrastructureConfiguration::name, maxResults, nextToken,
                DEFAULT_MAX_RESULTS, MAX_RESULTS_LIMIT, "InvalidParameterValueException");

        ObjectNode response = MAPPER.createObjectNode();
        response.put("requestId", requestId());
        ArrayNode summaries = response.putArray("infrastructureConfigurationSummaryList");
        for (InfrastructureConfiguration config : page.items()) {
            summaries.add(toSummaryNode(config));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return response;
    }

    public ObjectNode updateInfrastructureConfiguration(JsonNode body, String region) {
        String arn = requireArn(optionalString(body, "infrastructureConfigurationArn"),
                "infrastructureConfigurationArn");
        String instanceProfileName = requireNonBlank(body, "instanceProfileName");
        String clientToken = requireNonBlank(body, "clientToken");
        String description = optionalNonEmptyString(body, "description");
        List<String> instanceTypes = optionalStringList(body, "instanceTypes");
        List<String> securityGroupIds = optionalStringList(body, "securityGroupIds");
        String subnetId = optionalString(body, "subnetId");
        Map<String, Object> logging = optionalObjectMap(body, "logging");
        String keyPair = optionalString(body, "keyPair");
        Boolean terminateOnFailure = optionalBoolean(body, "terminateInstanceOnFailure");
        Boolean terminateOnCompletion = optionalBoolean(body, "terminateInstanceOnCompletion");
        String parentInstance = optionalString(body, "parentInstance");
        String snsTopicArn = optionalString(body, "snsTopicArn");
        Map<String, String> resourceTags = optionalStringMap(body, "resourceTags");
        Map<String, Object> metadataOptions = optionalObjectMap(body, "instanceMetadataOptions");
        Map<String, Object> placement = optionalObjectMap(body, "placement");
        checkDryRun(body);

        String digest = requestDigest(body, "clientToken");
        String tokenKey = tokenKey(region, OP_UPDATE_INFRA, clientToken);

        synchronized (lock) {
            ObjectNode replay = checkIdempotentReplay(tokenKey, clientToken, digest);
            if (replay != null) {
                return replay;
            }

            InfrastructureConfiguration current = requireConfig(arn, region);
            String now = Instant.now(clock).toString();
            InfrastructureConfiguration updated = current.withUpdatedFields(
                    description,
                    instanceTypes,
                    instanceProfileName,
                    securityGroupIds,
                    subnetId,
                    logging,
                    keyPair,
                    terminateOnFailure,
                    terminateOnCompletion,
                    parentInstance,
                    snsTopicArn,
                    now,
                    resourceTags,
                    metadataOptions,
                    placement);

            infraConfigs.put(arn, updated);
            idempotentTokens.put(tokenKey, new IdempotentRecord(OP_UPDATE_INFRA, digest, arn, clientToken, false));
            return writeIdempotentResponse(clientToken, arn);
        }
    }

    public ObjectNode deleteInfrastructureConfiguration(String arn, String region) {
        String checkedArn = requireArn(arn, "infrastructureConfigurationArn");
        synchronized (lock) {
            requireConfig(checkedArn, region);
            infraConfigs.delete(checkedArn);
            for (String key : idempotentTokens.keys()) {
                IdempotentRecord record = idempotentTokens.get(key).orElse(null);
                if (record != null && checkedArn.equals(record.arn()) && !record.deleted()) {
                    idempotentTokens.put(key, record.markDeleted());
                }
            }
            ObjectNode response = MAPPER.createObjectNode();
            response.put("requestId", requestId());
            response.put("infrastructureConfigurationArn", checkedArn);
            return response;
        }
    }

    public void unsupportedBuildOperation(String operation) {
        throw new AwsException("UnsupportedOperation",
                operation + " is not yet supported by Floci.", 400);
    }

    @Override
    public String serviceKey() {
        return SERVICE;
    }

    @Override
    public Map<String, String> listTags(String region, String resourceArn) {
        synchronized (lock) {
            InfrastructureConfiguration config = requireConfig(resourceArn, region);
            return config.tags() == null ? Map.of() : new TreeMap<>(config.tags());
        }
    }

    @Override
    public void tagResource(String region, String resourceArn, Map<String, String> tags) {
        synchronized (lock) {
            InfrastructureConfiguration config = requireConfig(resourceArn, region);
            Map<String, String> merged = new TreeMap<>();
            if (config.tags() != null) {
                merged.putAll(config.tags());
            }
            if (tags != null) {
                merged.putAll(tags);
            }
            infraConfigs.put(resourceArn, config.withTags(merged));
        }
    }

    @Override
    public void untagResource(String region, String resourceArn, List<String> tagKeys) {
        synchronized (lock) {
            InfrastructureConfiguration config = requireConfig(resourceArn, region);
            Map<String, String> remaining = new TreeMap<>();
            if (config.tags() != null) {
                remaining.putAll(config.tags());
            }
            if (tagKeys != null) {
                for (String key : tagKeys) {
                    remaining.remove(key);
                }
            }
            infraConfigs.put(resourceArn, config.withTags(remaining));
        }
    }

    Map<String, String> storedTags(String arn) {
        synchronized (lock) {
            InfrastructureConfiguration config = infraConfigs.get(arn).orElse(null);
            if (config == null || config.tags() == null) {
                return Map.of();
            }
            return new LinkedHashMap<>(config.tags());
        }
    }

    @Override
    public void clear() {
        synchronized (lock) {
            infraConfigs.clear();
            idempotentTokens.clear();
        }
    }

    private ObjectNode checkIdempotentReplay(String tokenKey, String clientToken, String digest) {
        IdempotentRecord existingToken = idempotentTokens.get(tokenKey).orElse(null);
        if (existingToken == null) {
            return null;
        }
        if (existingToken.deleted() || !existingToken.requestDigest().equals(digest)) {
            throw idempotentMismatch(clientToken);
        }
        return writeIdempotentResponse(existingToken.clientToken(), existingToken.arn());
    }

    private InfrastructureConfiguration requireConfig(String arn, String region) {
        InfrastructureConfiguration config = infraConfigs.get(arn).orElse(null);
        if (config == null || !region.equals(config.region())) {
            throw new AwsException("ResourceNotFoundException",
                    "The resource with ARN '" + arn + "' does not exist.", 404);
        }
        return config;
    }

    private static ObjectNode writeIdempotentResponse(String clientToken, String arn) {
        ObjectNode response = MAPPER.createObjectNode();
        response.put("requestId", requestId());
        response.put("clientToken", clientToken);
        response.put("infrastructureConfigurationArn", arn);
        return response;
    }

    private static ObjectNode toDetailNode(InfrastructureConfiguration config) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("arn", config.arn());
        node.put("name", config.name());
        putIfPresent(node, "description", config.description());
        putValueIfPresent(node, "instanceTypes", config.instanceTypes());
        node.put("instanceProfileName", config.instanceProfileName());
        putValueIfPresent(node, "securityGroupIds", config.securityGroupIds());
        putIfPresent(node, "subnetId", config.subnetId());
        putValueIfPresent(node, "logging", config.logging());
        putIfPresent(node, "keyPair", config.keyPair());
        if (config.terminateInstanceOnFailure() != null) {
            node.put("terminateInstanceOnFailure", config.terminateInstanceOnFailure());
        }
        if (config.terminateInstanceOnCompletion() != null) {
            node.put("terminateInstanceOnCompletion", config.terminateInstanceOnCompletion());
        }
        putIfPresent(node, "parentInstance", config.parentInstance());
        putIfPresent(node, "snsTopicArn", config.snsTopicArn());
        node.put("dateCreated", config.dateCreated());
        node.put("dateUpdated", config.dateUpdated());
        putValueIfPresent(node, "resourceTags", config.resourceTags());
        putValueIfPresent(node, "instanceMetadataOptions", config.instanceMetadataOptions());
        putValueIfPresent(node, "placement", config.placement());
        node.set("tags", MAPPER.valueToTree(config.tags() == null ? Map.of() : config.tags()));
        return node;
    }

    private static ObjectNode toSummaryNode(InfrastructureConfiguration config) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("arn", config.arn());
        node.put("name", config.name());
        putIfPresent(node, "description", config.description());
        node.put("dateCreated", config.dateCreated());
        node.put("dateUpdated", config.dateUpdated());
        putValueIfPresent(node, "resourceTags", config.resourceTags());
        node.set("tags", MAPPER.valueToTree(config.tags() == null ? Map.of() : config.tags()));
        putValueIfPresent(node, "instanceTypes", config.instanceTypes());
        node.put("instanceProfileName", config.instanceProfileName());
        putValueIfPresent(node, "placement", config.placement());
        return node;
    }

    private static void putIfPresent(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    private static void putValueIfPresent(ObjectNode node, String field, Object value) {
        if (value != null) {
            node.set(field, MAPPER.valueToTree(value));
        }
    }

    private static String normalizeName(String name) {
        return name.toLowerCase(Locale.ROOT).replace(' ', '-').replace('_', '-');
    }

    private static void validateName(String name) {
        if (!NAME_PATTERN.matcher(name).matches()) {
            throw invalidParameterValue("name",
                    "The value supplied for parameter 'name' is not valid. It must match pattern "
                            + NAME_PATTERN.pattern() + ".");
        }
    }

    private static void checkDryRun(JsonNode body) {
        Boolean dryRun = optionalBoolean(body, "dryRun");
        if (Boolean.TRUE.equals(dryRun)) {
            throw new AwsException("DryRunOperationException",
                    "Request would have succeeded, but dryRun flag is set.", 412);
        }
    }

    private static String requestDigest(JsonNode body, String excludeField) {
        JsonNode canonical = canonicalize(body, excludeField);
        return Digests.sha256Hex(canonical.toString());
    }

    private static JsonNode canonicalize(JsonNode node, String excludeField) {
        if (node == null || !node.isObject()) {
            return node;
        }
        TreeMap<String, JsonNode> sorted = new TreeMap<>();
        node.properties().forEach(entry -> {
            if (excludeField != null && excludeField.equals(entry.getKey())) {
                return;
            }
            sorted.put(entry.getKey(), canonicalize(entry.getValue(), null));
        });
        ObjectNode out = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
            out.set(entry.getKey(), entry.getValue());
        }
        return out;
    }

    private static String tokenKey(String region, String operation, String clientToken) {
        return region + "|" + operation + "|" + clientToken;
    }

    private static AwsException idempotentMismatch(String clientToken) {
        return new AwsException("IdempotentParameterMismatchException",
                "The client token '" + clientToken + "' was already used with different request parameters.", 400);
    }

    private static AwsException invalidRequestMissing(String field) {
        return new AwsException("InvalidRequestException",
                "Your request is invalid. Request must contain ['" + field
                        + "'] properties. Verify your request and try again.", 400);
    }

    private static AwsException invalidParameterValue(String field, String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }

    private static String requireNonBlank(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            throw invalidRequestMissing(field);
        }
        if (!body.get(field).isString()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. Must be a string.");
        }
        String value = body.get(field).stringValue();
        if (value == null || value.isBlank()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. '" + field + "' cannot be empty.");
        }
        return value;
    }

    private static String requireArn(String arn, String paramName) {
        if (arn == null || arn.isBlank()) {
            throw invalidRequestMissing(paramName);
        }
        if (!AwsArnUtils.isArnFor(arn, SERVICE)) {
            throw invalidParameterValue(paramName,
                    "The value supplied for parameter '" + paramName + "' is not valid.");
        }
        return arn;
    }

    private static String optionalString(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isString()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. Must be a string.");
        }
        return node.stringValue();
    }

    private static String optionalNonEmptyString(JsonNode body, String field) {
        String value = optionalString(body, field);
        if (value != null && value.isEmpty()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. '" + field + "' cannot be empty.");
        }
        return value;
    }

    private static Boolean optionalBoolean(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isBoolean()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. Must be a boolean.");
        }
        return node.booleanValue();
    }

    private static List<String> optionalStringList(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isArray()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. Must be a list.");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw invalidParameterValue(field,
                        "The value supplied for parameter '" + field + "' is not valid. Each entry must be a string.");
            }
            values.add(item.stringValue());
        }
        return values;
    }

    private static Map<String, String> optionalStringMap(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isObject()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. Must be a map.");
        }
        Map<String, String> result = new TreeMap<>();
        node.properties().forEach(entry -> {
            if (!entry.getValue().isString()) {
                throw invalidParameterValue(field,
                        "The value supplied for parameter '" + field + "' is not valid. Each value must be a string.");
            }
            result.put(entry.getKey(), entry.getValue().stringValue());
        });
        return result;
    }

    private static Map<String, String> optionalTags(JsonNode body) {
        Map<String, String> tags = optionalStringMap(body, "tags");
        return tags == null ? new TreeMap<>() : tags;
    }

    private static Map<String, Object> optionalObjectMap(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isObject()) {
            throw invalidParameterValue(field,
                    "The value supplied for parameter '" + field + "' is not valid. Must be an object.");
        }
        return MAPPER.convertValue(node, new TypeReference<Map<String, Object>>() { });
    }

    private static int parseMaxResults(JsonNode body) {
        if (body == null || !body.has("maxResults") || body.get("maxResults").isNull()) {
            return DEFAULT_MAX_RESULTS;
        }
        JsonNode node = body.get("maxResults");
        if (!node.isInt()) {
            throw invalidParameterValue("maxResults",
                    "The value supplied for parameter 'maxResults' is not valid. Must be an integer.");
        }
        int value = node.intValue();
        if (value < 1 || value > MAX_RESULTS_LIMIT) {
            throw invalidParameterValue("maxResults",
                    "The value supplied for parameter 'maxResults' is not valid. "
                            + "It must be between 1 and " + MAX_RESULTS_LIMIT + ".");
        }
        return value;
    }

    private static List<String> extractNameFilters(JsonNode body) {
        List<String> values = new ArrayList<>();
        JsonNode filters = body.path("filters");
        if (!filters.isArray()) {
            return values;
        }
        for (JsonNode filter : filters) {
            String filterName = optionalString(filter, "name");
            if (!"name".equals(filterName)) {
                throw invalidParameterValue("filters",
                        "The value supplied for parameter 'filters' is not valid. "
                                + "Unknown filter name '" + filterName + "'.");
            }
            JsonNode filterValues = filter.path("values");
            if (filterValues.isArray()) {
                for (JsonNode val : filterValues) {
                    if (val.isString()) {
                        values.add(val.stringValue());
                    }
                }
            }
        }
        return values;
    }

    private static boolean matchesNameFilters(String name, List<String> filters) {
        if (filters.isEmpty()) {
            return true;
        }
        for (String filter : filters) {
            if (matchesWildcard(name, filter)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesWildcard(String value, String pattern) {
        if (pattern.indexOf('*') < 0) {
            return value.equals(pattern);
        }
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.matches(regex.toString(), value);
    }

    private static String requestId() {
        return UUID.randomUUID().toString();
    }
}
