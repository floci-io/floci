package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.logs.model.LogStream;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.services.cloudwatch.logs.model.SubscriptionFilter;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

@ApplicationScoped
public class CloudWatchLogsHandler {

    private static final Pattern LOG_GROUP_NAME = Pattern.compile("[._/#A-Za-z0-9-]+");
    private static final Pattern QUERY_LOG_GROUP_ARN_WITH_COLON = Pattern.compile("arn:"
            + AwsArnUtils.PARTITION_REGEX + ":logs:[a-z0-9-]+:[0-9]{12}:log-group:(" + LOG_GROUP_NAME.pattern() + "):");

    private final CloudWatchLogsService logsService;
    private final CloudWatchLogsCrossAccountService crossAccountService;
    private final CloudWatchLogsMetricFilterHandler metricFilterHandler;
    private final CloudWatchLogsDeliveryService deliveryService;
    private final CloudWatchLogsDeliveryHandler deliveryHandler;
    private final CloudWatchLogsQueryDefinitionHandler queryDefinitionHandler;
    private final ObjectMapper objectMapper;

    @Inject
    public CloudWatchLogsHandler(CloudWatchLogsService logsService,
                                 CloudWatchLogsCrossAccountService crossAccountService,
                                 CloudWatchLogsMetricFilterService metricFilterService,
                                 CloudWatchLogsDeliveryService deliveryService,
                                 CloudWatchLogsQueryDefinitionService queryDefinitionService,
                                 ObjectMapper objectMapper) {
        this.logsService = logsService;
        this.crossAccountService = crossAccountService;
        this.metricFilterHandler = new CloudWatchLogsMetricFilterHandler(metricFilterService, objectMapper);
        this.deliveryService = deliveryService;
        this.deliveryHandler = new CloudWatchLogsDeliveryHandler(deliveryService, objectMapper);
        this.queryDefinitionHandler = new CloudWatchLogsQueryDefinitionHandler(queryDefinitionService, objectMapper);
        this.objectMapper = objectMapper;
    }

    CloudWatchLogsHandler(CloudWatchLogsService logsService, CloudWatchLogsCrossAccountService crossAccountService,
                          CloudWatchLogsMetricFilterService metricFilterService,
                          CloudWatchLogsDeliveryService deliveryService, ObjectMapper objectMapper) {
        this(logsService, crossAccountService, metricFilterService, deliveryService,
                new CloudWatchLogsQueryDefinitionService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                        logsService.regionResolver(),
                        Clock.systemUTC()), objectMapper);
    }

    /** For unit tests that exercise log groups only: deliveries live in memory. */
    CloudWatchLogsHandler(CloudWatchLogsService logsService, CloudWatchLogsCrossAccountService crossAccountService,
                          CloudWatchLogsMetricFilterService metricFilterService, ObjectMapper objectMapper) {
        this(logsService, crossAccountService, metricFilterService,
                new CloudWatchLogsDeliveryService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                        new InMemoryStorage<>(), logsService.regionResolver()),
                objectMapper);
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "CreateLogGroup" -> handleCreateLogGroup(request, region);
            case "DeleteLogGroup" -> handleDeleteLogGroup(request, region);
            case "DescribeLogGroups" -> handleDescribeLogGroups(request, region);
            case "CreateLogStream" -> handleCreateLogStream(request, region);
            case "DeleteLogStream" -> handleDeleteLogStream(request, region);
            case "DescribeLogStreams" -> handleDescribeLogStreams(request, region);
            case "PutLogEvents" -> handlePutLogEvents(request, region);
            case "GetLogEvents" -> handleGetLogEvents(request, region);
            case "FilterLogEvents" -> handleFilterLogEvents(request, region);
            case "PutRetentionPolicy" -> handlePutRetentionPolicy(request, region);
            case "DeleteRetentionPolicy" -> handleDeleteRetentionPolicy(request, region);
            case "PutLogGroupDeletionProtection" -> handlePutLogGroupDeletionProtection(request, region);
            case "TagLogGroup" -> handleTagLogGroup(request, region);
            case "UntagLogGroup" -> handleUntagLogGroup(request, region);
            case "ListTagsLogGroup" -> handleListTagsLogGroup(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "PutSubscriptionFilter" -> handlePutSubscriptionFilter(request, region);
            case "DescribeSubscriptionFilters" -> handleDescribeSubscriptionFilters(request, region);
            case "DeleteSubscriptionFilter" -> handleDeleteSubscriptionFilter(request, region);
            case "PutMetricFilter", "DescribeMetricFilters", "DeleteMetricFilter", "TestMetricFilter" ->
                    metricFilterHandler.handle(action, request, region);
            case "PutDeliverySource", "GetDeliverySource", "DeleteDeliverySource", "DescribeDeliverySources",
                    "PutDeliveryDestination", "GetDeliveryDestination", "DeleteDeliveryDestination",
                    "DescribeDeliveryDestinations", "CreateDelivery", "GetDelivery", "UpdateDeliveryConfiguration",
                    "DeleteDelivery", "DescribeDeliveries" -> deliveryHandler.handle(action, request, region);
            case "AssociateKmsKey" -> handleAssociateKmsKey(request, region);
            case "DisassociateKmsKey" -> handleDisassociateKmsKey(request, region);
            case "PutResourcePolicy" -> handlePutResourcePolicy(request, region);
            case "DescribeResourcePolicies" -> handleDescribeResourcePolicies(request, region);
            case "DeleteResourcePolicy" -> handleDeleteResourcePolicy(request, region);
            case "PutDestination" -> handlePutDestination(request, region);
            case "PutDestinationPolicy" -> handlePutDestinationPolicy(request, region);
            case "DescribeDestinations" -> handleDescribeDestinations(request, region);
            case "DeleteDestination" -> handleDeleteDestination(request, region);
            case "PutAccountPolicy" -> handlePutAccountPolicy(request, region);
            case "DescribeAccountPolicies" -> handleDescribeAccountPolicies(request, region);
            case "DeleteAccountPolicy" -> handleDeleteAccountPolicy(request, region);
            case "GetDataProtectionPolicy" -> handleGetDataProtectionPolicy(request, region);
            case "StartQuery" -> handleStartQuery(request, region);
            case "GetQueryResults" -> handleGetQueryResults(request, region);
            case "StopQuery" -> handleStopQuery(request, region);
            case "PutQueryDefinition", "DescribeQueryDefinitions", "DeleteQueryDefinition" ->
                    queryDefinitionHandler.handle(action, request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleCreateLogGroup(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("logGroupName"));
        requireLogGroupName(name);
        Integer retentionInDays = request.has("retentionInDays")
                ? JsonNodes.asInt(request.path("retentionInDays"), 0) : null;
        boolean deletionProtectionEnabled = JsonNodes.asBoolean(request.path("deletionProtectionEnabled"), false);
        Map<String, String> tags = extractTags(request.path("tags"));
        String kmsKeyId = JsonNodes.asText(request.path("kmsKeyId"), null);
        logsService.createLogGroup(name, retentionInDays, tags, deletionProtectionEnabled, kmsKeyId,
                logGroupClass(request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteLogGroup(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("logGroupName"));
        requireLogGroupName(name);
        logsService.deleteLogGroup(name, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handlePutLogGroupDeletionProtection(JsonNode request, String region) {
        String identifier = JsonNodes.asText(request.path("logGroupIdentifier"), null);
        if (identifier == null || identifier.isBlank()) {
            throw new AwsException("InvalidParameterException", "logGroupIdentifier is required.", 400);
        }
        JsonNode enabled = request.get("deletionProtectionEnabled");
        if (enabled == null || !enabled.isBoolean()) {
            throw new AwsException("InvalidParameterException", "deletionProtectionEnabled is required.", 400);
        }
        String groupName = extractLogGroupNameFromArn(identifier);
        logsService.putLogGroupDeletionProtection(groupName, enabled.booleanValue(false), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    static int describeLimit(JsonNode request, int defaultLimit) {
        Integer limit = explicitIntegerLimit(request);
        if (limit == null) {
            return defaultLimit;
        }
        CloudWatchLogsService.validateDescribeLimit(limit);
        return limit;
    }

    private static Integer explicitIntegerLimit(JsonNode request) {
        if (!request.hasNonNull("limit")) {
            return null;
        }
        JsonNode value = request.get("limit");
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw new AwsException("InvalidParameterException", "limit must be an integer.", 400);
        }
        return JsonNodes.intValue(value);
    }

    /** Both event retrieval operations use their modeled EventsLimit bounds. */
    private static int eventLimit(JsonNode request, String operation) {
        Integer limit = boundedLimit(request, operation);
        return limit == null ? 0 : limit;
    }

    /** StartQuery uses the separately modeled EventsLimitStartQuery bounds. */
    private static Integer startQueryLimit(JsonNode request) {
        return boundedLimit(request, "StartQuery");
    }

    private static Integer boundedLimit(JsonNode request, String operation) {
        JsonNode value = request.get("limit");
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber()) {
            throw new AwsException("InvalidParameterException", "limit must be an integer.", 400);
        }
        CloudWatchLogsRequestShapes.LimitBounds bounds = CloudWatchLogsRequestShapes.limitBounds(operation);
        if (!JsonNodes.canConvertToInt(value)) {
            String violation = value.bigIntegerValue().signum() < 0
                    ? SmithyValidationErrors.valueTooSmall("limit", value.asText(), bounds.min())
                    : SmithyValidationErrors.valueTooLarge("limit", value.asText(), bounds.max());
            throw SmithyValidationErrors.exception("InvalidParameterException", violation);
        }
        int limit = JsonNodes.intValue(value);
        String violation = SmithyValidationErrors.outOfRange("limit", limit, bounds.min(), bounds.max());
        if (violation != null) {
            throw SmithyValidationErrors.exception("InvalidParameterException", violation);
        }
        return limit;
    }

    /**
     * The local group names {@code logGroupIdentifiers} selects, or null when the request has none. An ARN of another
     * account or Region selects no local group, so it contributes no name.
     */
    private List<String> describeIdentifiers(JsonNode request, String region) {
        JsonNode node = request.get("logGroupIdentifiers");
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray() || StreamSupport.stream(node.spliterator(), false).anyMatch(n -> !n.isString())) {
            throw new AwsException("SerializationException", "logGroupIdentifiers must be a list of strings.", 400);
        }
        String violation = SmithyValidationErrors.sizeOutOfRange("logGroupIdentifiers", node.size(), 1, 50);
        if (violation != null) {
            throw SmithyValidationErrors.exception("InvalidParameterException", violation);
        }
        List<String> names = new ArrayList<>();
        for (JsonNode identifier : node) {
            String value = identifier.stringValue(null);
            if (isLocalIdentifier(value, region)) {
                names.add(resolveQueryLogGroupName(value));
            }
        }
        return names;
    }

    private boolean isLocalIdentifier(String identifier, String region) {
        if (!AwsArnUtils.looksLikeArn(identifier)) {
            return true;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(identifier);
            return region.equals(arn.region()) && logsService.regionResolver().getAccountId().equals(arn.accountId());
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    private static String describeNextToken(JsonNode request) {
        if (request.hasNonNull("nextToken") && !request.get("nextToken").isString()) {
            throw CloudWatchLogsService.invalidNextToken();
        }
        return JsonNodes.asText(request.path("nextToken"), null);
    }

    private Response handleDescribeLogGroups(JsonNode request, String region) {
        String prefix = JsonNodes.asText(request.path("logGroupNamePrefix"), null);
        String pattern = stringMember(request, "logGroupNamePattern");
        int limit = describeLimit(request, 50);
        String nextToken = describeNextToken(request);
        List<String> identifiers = describeIdentifiers(request, region);
        PaginatedResult<LogGroup> page = logsService.describeLogGroups(prefix, pattern, logGroupClass(request),
                identifiers, region, limit, nextToken);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode groupsArray = objectMapper.createArrayNode();
        for (LogGroup g : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("logGroupName", g.getLogGroupName());
            node.put("creationTime", g.getCreatedTime());
            String logGroupArn = logsService.buildArn(g.getLogGroupName(), region);
            node.put("arn", logGroupArn + ":*");
            if (pattern == null) {
                node.put("logGroupClass", g.getLogGroupClass());
                node.put("logGroupArn", logGroupArn);
                if (g.getRetentionInDays() != null) {
                    node.put("retentionInDays", g.getRetentionInDays());
                }
                node.put("deletionProtectionEnabled", g.isDeletionProtectionEnabled());
                if (g.getKmsKeyId() != null) {
                    node.put("kmsKeyId", g.getKmsKeyId());
                }
                node.put("storedBytes", logsService.getStoredBytesForLogGroup(g.getLogGroupName(), region));
                node.put("metricFilterCount", metricFilterHandler.metricFilterCount(g.getLogGroupName(), region));
            }
            groupsArray.add(node);
        }
        response.set("logGroups", groupsArray);
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static String logGroupClass(JsonNode request) {
        return stringMember(request, "logGroupClass");
    }

    private static String stringMember(JsonNode request, String member) {
        JsonNode value = request.get(member);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new AwsException("InvalidParameterException", member + " must be a string.", 400);
        }
        return value.stringValue(null);
    }

    private Response handlePutResourcePolicy(JsonNode request, String region) {
        String policyName = JsonNodes.asText(request.path("policyName"), null);
        String resourceArn = JsonNodes.asText(request.path("resourceArn"), null);
        if (resourceArn != null && policyName != null) {
            throw new AwsException("InvalidParameterException",
                    "Both policy name and resource arn cannot be specified", 400);
        }
        if (resourceArn == null && (policyName == null || policyName.isBlank())) {
            throw new AwsException("InvalidParameterException", "policyName is required", 400);
        }
        String policyDocument = JsonNodes.asText(request.path("policyDocument"), null);
        if (policyDocument == null || policyDocument.isBlank()) {
            throw new AwsException("InvalidParameterException", "policyDocument is required.", 400);
        }

        ObjectNode response = objectMapper.createObjectNode();
        ResourcePolicy policy = logsService.putResourcePolicy(policyName, policyDocument, resourceArn,
                JsonNodes.asText(request.path("expectedRevisionId"), null), region);
        response.set("resourcePolicy", buildResourcePolicy(policy));
        if (resourceArn != null) {
            response.put("revisionId", policy.getRevisionId());
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeResourcePolicies(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"), null);
        String scope = JsonNodes.asText(request.path("policyScope"), "ACCOUNT");
        if (!scope.equals("ACCOUNT") && !scope.equals("RESOURCE")) {
            throw new AwsException("InvalidParameterException",
                    "1 validation error detected: Value at 'policyScope' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [ACCOUNT, RESOURCE]", 400);
        }
        if (resourceArn != null && !scope.equals("RESOURCE")) {
            throw new AwsException("InvalidParameterException",
                    "Cannot provide ResourceArn for PolicyScope " + scope, 400);
        }
        ArrayNode policies = objectMapper.createArrayNode();
        logsService.describeResourcePolicies(scope.equals("RESOURCE"), resourceArn, region).forEach(
                policy -> policies.add(buildResourcePolicy(policy)));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourcePolicies", policies);
        return Response.ok(response).build();
    }

    private Response handleDeleteResourcePolicy(JsonNode request, String region) {
        String policyName = JsonNodes.asText(request.path("policyName"), null);
        String resourceArn = JsonNodes.asText(request.path("resourceArn"), null);
        String expectedRevisionId = JsonNodes.asText(request.path("expectedRevisionId"), null);
        if (resourceArn != null) {
            if (expectedRevisionId == null) {
                throw new AwsException("InvalidParameterException",
                        "expectedRevisionId is required when deleting a resource-scoped policy", 400);
            }
            logsService.deleteResourcePolicyByArn(resourceArn, expectedRevisionId, region);
            return Response.ok(objectMapper.createObjectNode()).build();
        }
        if (policyName == null || policyName.isBlank()) {
            throw new AwsException("InvalidParameterException", "policyName is required", 400);
        }
        if (expectedRevisionId != null) {
            throw new AwsException("InvalidParameterException",
                    "expectedRevisionId is only valid when resourceArn is specified", 400);
        }
        logsService.deleteResourcePolicy(policyName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode buildResourcePolicy(ResourcePolicy policy) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("policyName", policy.getPolicyName());
        node.put("policyDocument", policy.getPolicyDocument());
        node.put("lastUpdatedTime", policy.getLastUpdatedTime());
        node.put("policyScope", policy.getResourceArn() != null ? "RESOURCE" : "ACCOUNT");
        if (policy.getResourceArn() != null) {
            node.put("resourceArn", policy.getResourceArn());
            node.put("revisionId", policy.getRevisionId());
        }
        return node;
    }

    private Response handlePutDestination(JsonNode request, String region) {
        LogDestination destination = crossAccountService.putDestination(
                JsonNodes.asText(request.path("destinationName"), null),
                JsonNodes.asText(request.path("targetArn"), null),
                JsonNodes.asText(request.path("roleArn"), null),
                extractTags(request.path("tags")),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("destination", buildDestination(destination));
        return Response.ok(response).build();
    }

    private Response handlePutDestinationPolicy(JsonNode request, String region) {
        crossAccountService.putDestinationPolicy(
                JsonNodes.asText(request.path("destinationName"), null),
                JsonNodes.asText(request.path("accessPolicy"), null), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeDestinations(JsonNode request, String region) {
        PaginatedResult<LogDestination> page = crossAccountService.describeDestinations(
                stringMember(request, "DestinationNamePrefix"),
                describeLimit(request, 50), describeNextToken(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode destinations = response.putArray("destinations");
        for (LogDestination destination : page.items()) {
            destinations.add(buildDestination(destination));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteDestination(JsonNode request, String region) {
        crossAccountService.deleteDestination(stringMember(request, "destinationName"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handlePutAccountPolicy(JsonNode request, String region) {
        AccountPolicy policy = crossAccountService.putAccountPolicy(
                JsonNodes.asText(request.path("policyName"), null),
                JsonNodes.asText(request.path("policyDocument"), null),
                JsonNodes.asText(request.path("policyType"), null),
                JsonNodes.asText(request.path("selectionCriteria"), null),
                JsonNodes.asText(request.path("scope"), null), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("accountPolicy", buildAccountPolicy(policy));
        return Response.ok(response).build();
    }

    private Response handleDescribeAccountPolicies(JsonNode request, String region) {
        String policyType = JsonNodes.asText(request.path("policyType"), null);
        String policyName = JsonNodes.asText(request.path("policyName"), null);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode policies = response.putArray("accountPolicies");
        for (AccountPolicy policy : crossAccountService.describeAccountPolicies(policyType, policyName, region)) {
            policies.add(buildAccountPolicy(policy));
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteAccountPolicy(JsonNode request, String region) {
        crossAccountService.deleteAccountPolicy(stringMember(request, "policyName"),
                stringMember(request, "policyType"), request.path("dryRun").asBoolean(false), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode buildDestination(LogDestination destination) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("destinationName", destination.getDestinationName());
        node.put("targetArn", destination.getTargetArn());
        node.put("roleArn", destination.getRoleArn());
        node.put("arn", destination.getArn());
        node.put("creationTime", destination.getCreationTime());
        if (destination.getAccessPolicy() != null) {
            node.put("accessPolicy", destination.getAccessPolicy());
        }
        return node;
    }

    private ObjectNode buildAccountPolicy(AccountPolicy policy) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("accountId", policy.getAccountId());
        node.put("policyName", policy.getPolicyName());
        node.put("policyDocument", policy.getPolicyDocument());
        node.put("policyType", policy.getPolicyType());
        node.put("scope", policy.getScope());
        node.put("lastUpdatedTime", policy.getLastUpdatedTime());
        if (policy.getSelectionCriteria() != null) {
            node.put("selectionCriteria", policy.getSelectionCriteria());
        }
        return node;
    }

    private Response handleCreateLogStream(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        String streamName = JsonNodes.asText(request.path("logStreamName"));
        requireLogStreamNames(groupName, streamName);
        logsService.createLogStream(groupName, streamName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteLogStream(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        String streamName = JsonNodes.asText(request.path("logStreamName"));
        requireLogStreamNames(groupName, streamName);
        logsService.deleteLogStream(groupName, streamName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static void requireLogGroupName(String group) {
        if (group.isEmpty() || group.length() > 512 || !LOG_GROUP_NAME.matcher(group).matches()) {
            throw new AwsException("InvalidParameterException", "Invalid logGroupName.", 400);
        }
    }

    private static void requireLogStreamNames(String group, String stream) {
        requireLogGroupName(group);
        int streamLength = stream.codePointCount(0, stream.length());
        if (streamLength < 1 || streamLength > 512 || stream.indexOf(':') >= 0 || stream.indexOf('*') >= 0) {
            throw new AwsException("InvalidParameterException", "Invalid logStreamName.", 400);
        }
    }

    private Response handleDescribeLogStreams(JsonNode request, String region) {
        String groupName = resolveLogGroupName(request);
        String prefix = JsonNodes.asText(request.path("logStreamNamePrefix"), null);
        String orderBy = JsonNodes.asText(request.path("orderBy"), null);
        boolean descending = JsonNodes.asBoolean(request.path("descending"), false);
        int limit = describeLimit(request, 0);
        String nextToken = request.has("nextToken") ? JsonNodes.asText(request.path("nextToken"), null) : null;
        CloudWatchLogsService.DescribeLogStreamsResult result =
                logsService.describeLogStreams(groupName, prefix, orderBy, descending, limit, nextToken, region);

        String logGroupArn = logsService.buildArn(groupName, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode streamsArray = objectMapper.createArrayNode();
        for (LogStream s : result.logStreams()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("logStreamName", s.getLogStreamName());
            node.put("arn", logGroupArn + ":log-stream:" + s.getLogStreamName());
            node.put("creationTime", s.getCreatedTime());
            node.put("lastIngestionTime", s.getLastIngestionTime());
            node.put("uploadSequenceToken", s.getUploadSequenceToken());
            node.put("storedBytes", s.getStoredBytes());
            if (s.getFirstEventTimestamp() != null) {
                node.put("firstEventTimestamp", s.getFirstEventTimestamp());
            }
            if (s.getLastEventTimestamp() != null) {
                node.put("lastEventTimestamp", s.getLastEventTimestamp());
            }
            streamsArray.add(node);
        }
        response.set("logStreams", streamsArray);
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handlePutLogEvents(JsonNode request, String region) {
        String groupName = resolveLogGroupName(request);
        String streamName = JsonNodes.asText(request.path("logStreamName"));

        List<Map<String, Object>> events = new ArrayList<>();
        requireListSize(request.path("logEvents"), "logEvents", 1, 10000);
        // AWS fails a batch whose timestamps run backwards, and the sample batch of the reference
        // repeats one timestamp across its first two events, so the order held to is non-decreasing.
        long previousTimestamp = Long.MIN_VALUE;
        for (JsonNode evt : request.path("logEvents")) {
            long timestamp = JsonNodes.asLong(evt.path("timestamp"), 0L);
            if (timestamp < previousTimestamp) {
                throw new AwsException("InvalidParameterException",
                        "Log events in a single PutLogEvents request must be in chronological order.", 400);
            }
            previousTimestamp = timestamp;
            Map<String, Object> event = new HashMap<>();
            event.put("timestamp", timestamp);
            event.put("message", JsonNodes.asText(evt.path("message")));
            events.add(event);
        }

        String nextToken = logsService.putLogEvents(groupName, streamName, events, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("nextSequenceToken", nextToken);
        return Response.ok(response).build();
    }

    private Response handleGetLogEvents(JsonNode request, String region) {
        String groupName = resolveLogGroupName(request);
        String streamName = resolveLogStreamName(JsonNodes.asText(request.path("logStreamName"), null));
        Long startTime = request.has("startTime") ? JsonNodes.asLong(request.path("startTime"), 0L) : null;
        Long endTime = request.has("endTime") ? JsonNodes.asLong(request.path("endTime"), 0L) : null;
        int limit = eventLimit(request, "GetLogEvents");
        boolean startFromHead = JsonNodes.asBoolean(request.path("startFromHead"), false);
        String nextToken = request.has("nextToken") ? JsonNodes.asText(request.path("nextToken"), null) : null;

        CloudWatchLogsService.LogEventsResult result =
                logsService.getLogEvents(groupName, streamName, startTime, endTime, limit, startFromHead, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("events", buildEventsArray(result.events()));
        response.put("nextForwardToken", result.nextForwardToken());
        response.put("nextBackwardToken", result.nextBackwardToken());
        return Response.ok(response).build();
    }

    private Response handleFilterLogEvents(JsonNode request, String region) {
        String groupName = resolveLogGroupName(request);
        Long startTime = request.has("startTime") ? JsonNodes.asLong(request.path("startTime"), 0L) : null;
        Long endTime = request.has("endTime") ? JsonNodes.asLong(request.path("endTime"), 0L) : null;
        String filterPattern = JsonNodes.asText(request.path("filterPattern"), null);
        int limit = eventLimit(request, "FilterLogEvents");
        String nextToken = request.has("nextToken") ? JsonNodes.asText(request.path("nextToken"), null) : null;

        String streamNamePrefix = JsonNodes.asText(request.path("logStreamNamePrefix"), null);
        List<String> streamNames = new ArrayList<>();
        if (request.hasNonNull("logStreamNames")) {
            if (streamNamePrefix != null) {
                throw new AwsException("InvalidParameterException",
                        "Cannot call FilterLogEvents with both logStreamNames and logStreamNamePrefix", 400);
            }
            requireListSize(request.path("logStreamNames"), "logStreamNames", 1, 100);
        }
        request.path("logStreamNames").forEach(n -> streamNames.add(resolveLogStreamName(JsonNodes.asText(n, null))));
        // After the logStreamNames check, so a request that check refuses gets its message rather than this one.
        if (groupName == null || groupName.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "logGroupName or logGroupIdentifier is required.", 400);
        }

        CloudWatchLogsService.FilteredLogEventsResult result =
                logsService.filterLogEvents(groupName, streamNames, streamNamePrefix, startTime, endTime,
                        filterPattern, limit, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("events", buildFilteredEventsArray(result.events()));
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Logs Insights Queries ────────────────────────────

    private Response handleStartQuery(JsonNode request, String region) {
        // AWS requires exactly one of logGroupName / logGroupNames / logGroupIdentifiers.
        // The zero-selector case is enforced by the service (it throws when the resolved group
        // list is empty); here we reject the other invalid shape: more than one selector type.
        if (presentSelectorCount(request) > 1) {
            throw new AwsException("InvalidParameterException",
                    "Exactly one of logGroupName, logGroupNames, or logGroupIdentifiers may be specified.",
                    400);
        }

        List<String> logGroupNames = new ArrayList<>();
        request.path("logGroupNames").forEach(n -> logGroupNames.add(extractLogGroupNameFromArn(JsonNodes.asText(n))));
        if (request.has("logGroupName")) {
            logGroupNames.add(extractLogGroupNameFromArn(JsonNodes.asText(request.path("logGroupName"))));
        }
        request.path("logGroupIdentifiers").forEach(n -> logGroupNames.add(resolveQueryLogGroupName(JsonNodes.asText(n))));

        long startTime = JsonNodes.asLong(request.path("startTime"), 0L);
        long endTime = JsonNodes.asLong(request.path("endTime"), 0L);
        String queryString = JsonNodes.asText(request.path("queryString"), "");
        Integer limit = startQueryLimit(request);

        String queryId = logsService.startQuery(logGroupNames, startTime, endTime, queryString, limit, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("queryId", queryId);
        return Response.ok(response).build();
    }

    private static String resolveQueryLogGroupName(String identifier) {
        // Grafana strips only the '*' from DescribeLogGroups' ARN. Keep this tolerance identifier-only.
        Matcher arn = QUERY_LOG_GROUP_ARN_WITH_COLON.matcher(identifier == null ? "" : identifier);
        if (arn.matches()) {
            String name = arn.group(1);
            if (name.length() <= 512) {
                return name;
            }
        }
        return extractLogGroupNameFromArn(identifier);
    }

    /**
     * Counts how many of the three mutually exclusive StartQuery log-group selector <em>fields</em> the
     * request carries: {@code logGroupName}, {@code logGroupNames}, {@code logGroupIdentifiers}. A field
     * counts if it is present at all — even a blank string or empty array — using the same presence rule
     * ({@code has}) as the merge path below, so a serialized-but-empty selector cannot slip past the
     * mutual-exclusivity check. A single empty/blank selector yields no groups and is rejected downstream
     * by the service. (The AWS SDK omits unset list fields, so a well-formed single-selector request
     * still carries exactly one field.)
     */
    private int presentSelectorCount(JsonNode request) {
        int count = 0;
        if (request.has("logGroupName")) {
            count++;
        }
        if (request.has("logGroupNames")) {
            count++;
        }
        if (request.has("logGroupIdentifiers")) {
            count++;
        }
        return count;
    }

    private Response handleGetQueryResults(JsonNode request, String region) {
        String queryId = JsonNodes.asText(request.path("queryId"));
        CloudWatchLogsService.QueryState state = logsService.getQueryResults(queryId);

        ArrayNode results = objectMapper.createArrayNode();
        for (LinkedHashMap<String, String> row : state.rows()) {
            ArrayNode rowArray = objectMapper.createArrayNode();
            row.forEach((field, value) -> {
                ObjectNode fieldNode = objectMapper.createObjectNode();
                fieldNode.put("field", field);
                fieldNode.put("value", value);
                rowArray.add(fieldNode);
            });
            results.add(rowArray);
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.set("results", results);
        response.put("status", state.status());
        ObjectNode statistics = objectMapper.createObjectNode();
        statistics.put("recordsMatched", (double) state.recordsMatched());
        statistics.put("recordsScanned", (double) state.recordsScanned());
        statistics.put("bytesScanned", 0.0);
        response.set("statistics", statistics);
        return Response.ok(response).build();
    }

    private Response handleStopQuery(JsonNode request, String region) {
        String queryId = JsonNodes.asText(request.path("queryId"));
        boolean success = logsService.stopQuery(queryId);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("success", success);
        return Response.ok(response).build();
    }

    private Response handleAssociateKmsKey(JsonNode request, String region) {
        String groupName = resolveKmsTargetLogGroupName(request);
        String kmsKeyId = JsonNodes.asText(request.path("kmsKeyId"), null);
        logsService.associateKmsKey(groupName, kmsKeyId, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDisassociateKmsKey(JsonNode request, String region) {
        logsService.disassociateKmsKey(resolveKmsTargetLogGroupName(request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /**
     * Associate/DisassociateKmsKey are the odd ones out in the Logs API: their ARN
     * alternative is {@code resourceIdentifier}, not the {@code logGroupIdentifier}
     * the query operations take. AWS requires exactly one of logGroupName or
     * resourceIdentifier — neither, or both, is an InvalidParameterException.
     */
    private String resolveKmsTargetLogGroupName(JsonNode request) {
        // A present-but-blank member counts as PRESENT: the model pins both fields to
        // min length 1, so blank never silently degrades to "absent" and hands the
        // mutation to the other identifier.
        boolean hasName = request.hasNonNull("logGroupName");
        boolean hasResourceIdentifier = request.hasNonNull("resourceIdentifier");
        if (hasName == hasResourceIdentifier) {
            throw new AwsException("InvalidParameterException",
                    "Exactly one of logGroupName or resourceIdentifier is required.", 400);
        }
        String value = JsonNodes.asText(request.path(hasName ? "logGroupName" : "resourceIdentifier"));
        if (value.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    (hasName ? "logGroupName" : "resourceIdentifier") + " must not be blank.", 400);
        }
        // resourceIdentifier also models the account-wide "arn:...:query-result:*" form,
        // which targets encryption of future GetQueryResults output rather than a log
        // group. That is a genuinely separate feature Floci does not implement; reject it
        // explicitly rather than letting extractLogGroupNameFromArn (which only recognizes
        // :log-group:) pass it through unchanged and turn it into a misleading
        // ResourceNotFoundException naming a log group the caller never specified.
        if (!hasName && value.contains(":query-result:")) {
            throw new AwsException("InvalidParameterException",
                    "resourceIdentifier of the query-result form is not supported.", 400);
        }
        return extractLogGroupNameFromArn(value);
    }

    private Response handlePutRetentionPolicy(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        requireLogGroupName(groupName);
        int days = Math.clamp(JsonNodes.asLong(request.path("retentionInDays"), 0), -1, Integer.MAX_VALUE);
        logsService.putRetentionPolicy(groupName, days, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteRetentionPolicy(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        requireLogGroupName(groupName);
        logsService.deleteRetentionPolicy(groupName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleTagLogGroup(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        Map<String, String> tags = extractTags(request.path("tags"));
        logsService.tagLogGroup(groupName, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagLogGroup(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        List<String> tagKeys = new ArrayList<>();
        request.path("tags").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        logsService.untagLogGroup(groupName, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsLogGroup(JsonNode request, String region) {
        String groupName = JsonNodes.asText(request.path("logGroupName"));
        Map<String, String> tags = logsService.listTagsLogGroup(groupName, region);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode tagsNode = objectMapper.createObjectNode();
        tags.forEach(tagsNode::put);
        response.set("tags", tagsNode);
        return Response.ok(response).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"));
        if (deliveryService.isDeliveryArn(resourceArn, region)) {
            ObjectNode response = objectMapper.createObjectNode();
            response.set("tags", objectMapper.valueToTree(deliveryService.listTags(resourceArn, region)));
            return Response.ok(response).build();
        }
        if (CloudWatchLogsCrossAccountService.isCrossAccountDestinationArn(resourceArn)) {
            ObjectNode response = objectMapper.createObjectNode();
            response.set("tags", objectMapper.valueToTree(crossAccountService.listDestinationTags(resourceArn, region)));
            return Response.ok(response).build();
        }
        String groupName = logsService.resolveTagTarget(resourceArn, region).name();
        Map<String, String> tags = logsService.listTagsLogGroup(groupName, region);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode tagsNode = objectMapper.createObjectNode();
        tags.forEach(tagsNode::put);
        response.set("tags", tagsNode);
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"));
        Map<String, String> tags = extractTags(request.path("tags"));
        if (deliveryService.isDeliveryArn(resourceArn, region)) {
            deliveryService.tag(resourceArn, tags, region);
            return Response.ok(objectMapper.createObjectNode()).build();
        }
        if (CloudWatchLogsCrossAccountService.isCrossAccountDestinationArn(resourceArn)) {
            crossAccountService.tagDestination(resourceArn, tags, region);
            return Response.ok(objectMapper.createObjectNode()).build();
        }
        String groupName = logsService.resolveTagTarget(resourceArn, region).name();
        logsService.tagLogGroup(groupName, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"));
        List<String> tagKeys = new ArrayList<>();
        request.path("tagKeys").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        if (deliveryService.isDeliveryArn(resourceArn, region)) {
            deliveryService.untag(resourceArn, tagKeys, region);
            return Response.ok(objectMapper.createObjectNode()).build();
        }
        if (CloudWatchLogsCrossAccountService.isCrossAccountDestinationArn(resourceArn)) {
            crossAccountService.untagDestination(resourceArn, tagKeys, region);
            return Response.ok(objectMapper.createObjectNode()).build();
        }
        String groupName = logsService.resolveTagTarget(resourceArn, region).name();
        logsService.untagLogGroup(groupName, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handlePutSubscriptionFilter(JsonNode request, String region) {
        String logGroupName = JsonNodes.asText(request.path("logGroupName"));
        String filterName = JsonNodes.asText(request.path("filterName"));
        String filterPattern = JsonNodes.asText(request.path("filterPattern"));
        String destinationArn = JsonNodes.asText(request.path("destinationArn"));
        String distribution = request.has("distribution") ? JsonNodes.asText(request.path("distribution"), null) : null;
        if (distribution != null && !"Random".equals(distribution) && !"ByLogStream".equals(distribution)) {
            throw new AwsException("InvalidParameterException",
                    "distribution must be Random or ByLogStream.", 400);
        }

        logsService.putSubscriptionFilter(logGroupName, filterName, filterPattern, destinationArn, distribution, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeSubscriptionFilters(JsonNode request, String region) {
        String logGroupName = JsonNodes.asText(request.path("logGroupName"));
        String filterNamePrefix = JsonNodes.asText(request.path("filterNamePrefix"), null);
        String nextToken = request.has("nextToken") ? JsonNodes.asText(request.path("nextToken"), null) : null;
        int limit = JsonNodes.asInt(request.path("limit"), 0);

        CloudWatchLogsService.DescribeSubscriptionFiltersResult result =
                logsService.describeSubscriptionFilters(logGroupName, filterNamePrefix, nextToken, limit, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode filtersArray = objectMapper.createArrayNode();
        for (SubscriptionFilter f : result.subscriptionFilters()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("filterName", f.getFilterName());
            node.put("logGroupName", f.getLogGroupName());
            node.put("filterPattern", f.getFilterPattern());
            node.put("destinationArn", f.getDestinationArn());
            if (f.getDistribution() != null) {
                node.put("distribution", f.getDistribution());
            }
            node.put("creationTime", f.getCreationTime());
            filtersArray.add(node);
        }
        response.set("subscriptionFilters", filtersArray);
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteSubscriptionFilter(JsonNode request, String region) {
        String logGroupName = JsonNodes.asText(request.path("logGroupName"));
        String filterName = JsonNodes.asText(request.path("filterName"));
        logsService.deleteSubscriptionFilter(logGroupName, filterName, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetDataProtectionPolicy(JsonNode request, String region) {
        // Data-protection policies are not modeled. Return HTTP 200 with the resolved
        // logGroupIdentifier and no policyDocument ("no policy set"). Real AWS returns
        // ResourceNotFoundException (HTTP 400) when the resource does not exist — the
        // 200-empty response is a deliberate Floci simplification for read-only callers.
        String identifier = resolveLogGroupName(request);
        ObjectNode response = objectMapper.createObjectNode();
        if (identifier != null) {
            response.put("logGroupIdentifier", identifier);
        }
        // policyDocument intentionally omitted -> no data-protection policy
        return Response.ok(response).build();
    }

    private String resolveLogGroupName(JsonNode request) {
        String name = JsonNodes.asText(request.path("logGroupName"), null);
        if (name == null || name.isBlank()) {
            name = JsonNodes.asText(request.path("logGroupIdentifier"), null);
        }
        return extractLogGroupNameFromArn(name);
    }

    private String resolveLogStreamName(String name) {
        if (name != null && name.contains(":log-stream:")) {
            return name.substring(name.indexOf(":log-stream:") + ":log-stream:".length());
        }
        return name;
    }

    static String extractLogGroupNameFromArn(String arn) {
        if (arn != null && arn.contains(":log-group:")) {
            String name = arn.substring(arn.indexOf(":log-group:") + ":log-group:".length());
            if (name.endsWith(":*")) {
                name = name.substring(0, name.length() - 2);
            }
            return name;
        }
        return arn;
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private ArrayNode buildEventsArray(List<LogEvent> events) {
        ArrayNode array = objectMapper.createArrayNode();
        for (LogEvent e : events) {
            array.add(buildEventNode(e));
        }
        return array;
    }

    /**
     * Serializes FilteredLogEvent, which carries {@code logStreamName} on top of the GetLogEvents
     * shape. The field is what attributes a match back to the stream that emitted it, and real AWS
     * returns it on every FilterLogEvents result; GetLogEvents omits it, so it stays out of
     * {@link #buildEventsArray}.
     */
    private ArrayNode buildFilteredEventsArray(List<CloudWatchLogsService.FilteredEvent> events) {
        ArrayNode array = objectMapper.createArrayNode();
        for (CloudWatchLogsService.FilteredEvent filtered : events) {
            ObjectNode node = buildEventNode(filtered.event());
            node.put("logStreamName", filtered.logStreamName());
            array.add(node);
        }
        return array;
    }

    private ObjectNode buildEventNode(LogEvent e) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("eventId", e.getEventId());
        node.put("timestamp", e.getTimestamp());
        node.put("message", e.getMessage());
        node.put("ingestionTime", e.getIngestionTime());
        return node;
    }

    private Map<String, String> extractTags(JsonNode tagsNode) {
        Map<String, String> tags = new HashMap<>();
        if (tagsNode != null && tagsNode.isObject()) {
            tagsNode.properties().iterator().forEachRemaining(entry -> tags.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return tags;
    }

    /** Enforces a modeled list min/max with the InvalidParameterException these operations model. */
    private static void requireListSize(JsonNode list,
                                        String member, int min, int max) {
        int size = list == null || list.isNull() || !list.isArray() ? 0 : list.size();
        if (size < min || size > max) {
            throw new AwsException("InvalidParameterException",
                    member + " must contain between " + min + " and " + max + " entries.", 400);
        }
    }
}
