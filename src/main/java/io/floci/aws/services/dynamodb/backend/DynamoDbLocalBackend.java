package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.DynamoDbBatchRequestItems;
import io.floci.aws.services.dynamodb.DynamoDbTableNames;
import io.floci.aws.services.dynamodb.DynamoDbTtlIdentity;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.kinesis.KinesisService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The DynamoDB engine backed by an external, official DynamoDB Local. Wire calls are forwarded
 * through {@link DynamoDbLocalClient} under the caller's account and region; table and stream ARNs
 * are translated between the public shape and Local's fixed {@code ddblocal} shape. Local keeps no
 * tags, so Floci holds them in its own store keyed by account, region and table name.
 */
@ApplicationScoped
@Typed(DynamoDbLocalBackend.class)
public class DynamoDbLocalBackend implements DynamoDbBackend {

    private static final Logger LOG = Logger.getLogger(DynamoDbLocalBackend.class);

    private static final String LOCAL_ARN_PREFIX = "arn:aws:dynamodb:ddblocal:000000000000:"; // partition-literal: DynamoDB Local's fixed ARN prefix
    private static final String LOCAL_REGION = "ddblocal";
    private static final String LOCAL_TTL_EVENT_NAME = "UNKNOWN_TO_SDK_VERSION";
    private static final Duration READINESS_BUDGET = Duration.ofSeconds(30);
    private static final Scope PROBE = new Scope("000000000000", "us-east-1"); // partition-literal: readiness probe namespace, Local accepts any region
    private static final String RESOURCE_POLICIES_UNSUPPORTED =
            "Resource policies are not supported by the DynamoDB Local backend";
    private static final String REPLICAS_UNSUPPORTED = "Replicas are not supported by the DynamoDB Local backend";
    private static final String KINESIS_DESTINATIONS_UNSUPPORTED =
            "Kinesis streaming destinations are not supported by the DynamoDB Local backend";
    private static final Pattern PARTITION = Pattern.compile(AwsArnUtils.PARTITION_REGEX);
    private static final List<String> PUBLIC_ARN_FIELDS = List.of("TableArn", "IndexArn", "LatestStreamArn",
            "StreamArn", "LastEvaluatedStreamArn", "message", "Message");
    private static final List<String> TRANSACT_OPERATIONS = List.of("ConditionCheck", "Delete", "Get", "Put", "Update");

    private final DynamoDbLocalClient client;
    private final AccountAwareStorageBackend<Map<String, String>> tags;
    private final KinesisService kinesisService;
    private final ObjectMapper objectMapper;
    private final ObjectMapper aws;
    private final RegionResolver regionResolver;
    private final Duration readiness;

    @Inject
    public DynamoDbLocalBackend(EmulatorConfig config, StorageFactory storageFactory, KinesisService kinesisService,
                                ObjectMapper objectMapper, RegionResolver regionResolver) {
        this(new DynamoDbLocalClient(validatedEndpoint(config.services().dynamodb().localEndpoint()),
                        Duration.ofSeconds(config.services().dynamodb().localConnectTimeoutSeconds()),
                        Duration.ofSeconds(config.services().dynamodb().localRequestTimeoutSeconds()), objectMapper),
                storageFactory.create("dynamodb", "dynamodb-local-tags.json",
                        new TypeReference<Map<String, Map<String, String>>>() {}),
                kinesisService, objectMapper, regionResolver, READINESS_BUDGET);
    }

    DynamoDbLocalBackend(DynamoDbLocalClient client, AccountAwareStorageBackend<Map<String, String>> tags,
                         KinesisService kinesisService, ObjectMapper objectMapper,
                         RegionResolver regionResolver, Duration readiness) {
        this.client = client;
        this.tags = tags;
        this.kinesisService = kinesisService;
        this.objectMapper = objectMapper;
        this.aws = objectMapper.rebuild().propertyNamingStrategy(PropertyNamingStrategies.UPPER_CAMEL_CASE).build();
        this.regionResolver = regionResolver;
        this.readiness = readiness;
    }

    static URI validatedEndpoint(Optional<String> value) {
        String raw = value.map(String::trim).filter(v -> !v.isEmpty()).orElseThrow(() -> new IllegalStateException(
                "floci.services.dynamodb.local-endpoint is required when floci.services.dynamodb.backend is local"));
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw invalidEndpoint(raw, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw invalidEndpoint(raw, null);
        }
        String host = uri.getHost().replaceFirst("\\.$", "");
        if (AwsPartitions.isDnsSuffix(host) || AwsPartitions.stripKnownDnsSuffix(host).isPresent()) {
            throw new IllegalStateException("floci.services.dynamodb.local-endpoint '" + raw
                    + "' must point at DynamoDB Local, not an AWS endpoint");
        }
        return uri;
    }

    private static IllegalStateException invalidEndpoint(String raw, Exception cause) {
        return new IllegalStateException("floci.services.dynamodb.local-endpoint '" + raw
                + "' is not a valid http or https URL", cause);
    }

    @Override
    public Reply execute(Call call) {
        Scope scope = call.scope();
        String action = call.action();
        JsonNode body = call.body() == null ? objectMapper.createObjectNode() : call.body().deepCopy();
        String iteratorStream = iteratorStream(call.api(), action, body);
        if (!"CreateTable".equals(action)) {
            boolean batchWrite = "BatchWriteItem".equals(action);
            if (call.api() == Api.DYNAMODB && (batchWrite || "BatchGetItem".equals(action))
                    && (body.get("RequestItems") instanceof ObjectNode || !body.hasNonNull("RequestItems"))) {
                DynamoDbBatchRequestItems.requireValid(body, scope.region(), partitionOf(scope), batchWrite);
            }
            requireOneAccount(scope, body);
            toLocal(scope, body);
        }
        Reply served = call.api() != Api.DYNAMODB ? null : switch (action) {
            case "TagResource" -> {
                tagResource(scope, text(body, "ResourceArn"), tagsFrom(body.path("Tags")));
                yield new Reply(200, objectMapper.createObjectNode(), Map.of());
            }
            case "UntagResource" -> {
                List<String> keys = new ArrayList<>();
                body.path("TagKeys").forEach(key -> keys.add(JsonNodes.asText(key)));
                untagResource(scope, text(body, "ResourceArn"), keys);
                yield new Reply(200, objectMapper.createObjectNode(), Map.of());
            }
            case "ListTagsOfResource" -> {
                String resourceArn = text(body, "ResourceArn");
                Map<String, String> found;
                try {
                    found = listTagsOfResource(scope, resourceArn);
                } catch (AwsException e) {
                    if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                        throw e;
                    }
                    throw new AwsException("AccessDeniedException",
                            "User is not authorized to perform: dynamodb:ListTagsOfResource on resource: "
                                    + resourceArn, 400);
                }
                ObjectNode reply = objectMapper.createObjectNode();
                ArrayNode tagList = reply.putArray("Tags");
                found.forEach((key, value) -> tagList.addObject().put("Key", key).put("Value", value));
                yield new Reply(200, reply, Map.of());
            }
            case "UpdateTable" -> {
                if (body.has("ReplicaUpdates")) {
                    throw new AwsException("ValidationException", REPLICAS_UNSUPPORTED, 400);
                }
                yield null;
            }
            default -> null;
        };
        if (served != null) {
            return served;
        }
        Reply reply = send(scope, call.api(), action, body);
        if (reply.status() >= 200 && reply.status() < 300 && call.api() == Api.DYNAMODB) {
            JsonNode replyBody = reply.body() == null ? MissingNode.getInstance() : reply.body();
            String tableName = text(replyBody.path("TableDescription"), "TableName");
            if (tableName != null && "CreateTable".equals(action)) {
                tags.putForAccount(scope.accountId(), key(scope.region(), tableName), tagsFrom(body.path("Tags")));
            } else if (tableName != null && "DeleteTable".equals(action)) {
                tags.deleteForAccount(scope.accountId(), key(scope.region(), tableName));
            }
        }
        toPublic(scope, reply.body());
        if (reply.status() >= 200 && reply.status() < 300 && call.api() == Api.DYNAMODB_STREAMS
                && "GetRecords".equals(action)) {
            markTtlDeletions(reply.body());
        }
        if (iteratorStream != null && reply.status() >= 200 && reply.status() < 300
                && reply.body() instanceof ObjectNode answer) {
            wrapIterator(answer, "ShardIterator", iteratorStream);
            wrapIterator(answer, "NextShardIterator", iteratorStream);
        }
        return reply;
    }

    /**
     * The stream, as Floci names it, that the iterators a Streams request is answered with are taken on: the one
     * GetShardIterator names, and the one GetRecords reads through an iterator Floci handed out
     * ({@link DynamoDbLocalIterators}). Null for any other request, and for an iterator of Local's own.
     */
    private static String iteratorStream(Api api, String action, JsonNode body) {
        if (api != Api.DYNAMODB_STREAMS) {
            return null;
        }
        return switch (action) {
            case "GetShardIterator" -> text(body, "StreamArn");
            case "GetRecords" -> DynamoDbLocalIterators.streamArnOf(text(body, "ShardIterator")).orElse(null);
            default -> null;
        };
    }

    // Local's iterator, handed out with the stream it reads, so a request naming it is read in that stream's account.
    private static void wrapIterator(ObjectNode answer, String field, String streamArn) {
        String iterator = text(answer, field);
        if (iterator != null) {
            answer.put(field, DynamoDbLocalIterators.wrap(streamArn, iterator));
        }
    }

    // DynamoDB Local writes a TTL deletion under an event name the SDK does not know and with no identity.
    private static void markTtlDeletions(JsonNode reply) {
        if (reply == null) {
            return;
        }
        for (JsonNode record : reply.path("Records")) {
            if (record instanceof ObjectNode object && LOCAL_TTL_EVENT_NAME.equals(text(object, "eventName"))) {
                object.put("eventName", "REMOVE");
                DynamoDbTtlIdentity.putOn(object, DynamoDbTtlIdentity.Shape.STREAMS_API);
            }
        }
    }

    private Reply send(Scope scope, Api api, String action, JsonNode body) {
        try {
            return client.send(scope, api, action, body);
        } catch (IOException | JacksonException e) {
            throw notAnswered(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw notAnswered(e);
        }
    }

    private AwsException notAnswered(Exception e) {
        return new AwsException("InternalServerError",
                "DynamoDB Local at " + client.endpoint() + " did not answer: " + e, 500);
    }

    void requireOneAccount(Scope scope, JsonNode body) {
        List<String> tables = new ArrayList<>(body.path("RequestItems").propertyNames());
        List<String> violations = new ArrayList<>();
        JsonNode transactItems = body.path("TransactItems");
        int count = transactItems.isArray() ? transactItems.size() : 0;
        for (int i = 0; i < count; i++) {
            for (String operation : TRANSACT_OPERATIONS) {
                JsonNode tableName = transactItems.get(i).path(operation).path("TableName");
                if (tableName.isString()) {
                    tables.add(JsonNodes.asText(tableName));
                    String member = "transactItems." + (i + 1) + ".member."
                            + Character.toLowerCase(operation.charAt(0)) + operation.substring(1) + ".tableName";
                    String violation = DynamoDbTableNames.itemCallArnViolation(JsonNodes.asText(tableName),
                            scope.region(), partitionOf(scope), member);
                    if (violation != null) {
                        violations.add(violation);
                    }
                }
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        DynamoDbTableNames.requireOneAccount(tables, scope.region(), scope.accountId());
    }

    void toLocal(Scope scope, JsonNode node) {
        if (node instanceof ObjectNode object) {
            if (object.get("RequestItems") instanceof ObjectNode requestItems) {
                ObjectNode renamed = object.objectNode();
                for (Map.Entry<String, JsonNode> entry : requestItems.properties()) {
                    String name = tableName(scope, entry.getKey());
                    if (renamed.replace(name, entry.getValue()) != null) {
                        throw new AwsException("ValidationException",
                                "Table " + name + " is named more than once in RequestItems", 400);
                    }
                }
                object.set("RequestItems", renamed);
            }
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                JsonNode value = field.getValue();
                if (value.isString() && "TableName".equals(field.getKey())) {
                    field.setValue(StringNode.valueOf(tableName(scope, JsonNodes.asText(value))));
                } else if (value.isString()
                        && ("StreamArn".equals(field.getKey()) || "ExclusiveStartStreamArn".equals(field.getKey()))) {
                    field.setValue(StringNode.valueOf(localStreamArn(scope, JsonNodes.asText(value))));
                } else if (value.isString() && "ShardIterator".equals(field.getKey())) {
                    field.setValue(StringNode.valueOf(DynamoDbLocalIterators.unwrap(JsonNodes.asText(value))));
                } else if (value.isContainer()) {
                    toLocal(scope, value);
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(element -> toLocal(scope, element));
        }
    }

    String tableName(Scope scope, String value) {
        if (!AwsArnUtils.looksLikeArn(value)) {
            return value;
        }
        DynamoDbTableNames.requireItemCallArn(value, scope.region(), partitionOf(scope));
        if (PARTITION.matcher(AwsArnUtils.parse(value).partition()).matches()
                && DynamoDbTableNames.namesAnotherAccount(value, scope.accountId())) {
            throw DynamoDbTableNames.callerNotAuthorized();
        }
        return ownTableName(scope, value);
    }

    // A well-formed table ARN of another account, region or partition names no table in this namespace.
    private String ownTableName(Scope scope, String arn) {
        String name = DynamoDbTableNames.resolve(arn);
        DynamoDbTableNames.requireKnownPartition(arn);
        if (!arn.startsWith(publicPrefix(scope))) {
            throw new AwsException("ResourceNotFoundException",
                    "Requested resource not found: Table: " + arn + " not found", 400);
        }
        return name;
    }

    String localStreamArn(Scope scope, String value) {
        if (!AwsArnUtils.isArn(value)) {
            return value;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
        if (!"dynamodb".equals(arn.service()) || !arn.resource().contains("/stream/")) {
            return value;
        }
        if (!value.startsWith(publicPrefix(scope))) {
            throw new AwsException("ResourceNotFoundException",
                    "Requested resource not found: Stream: " + value + " not found", 400);
        }
        return LOCAL_ARN_PREFIX + arn.resource();
    }

    private String partitionOf(Scope scope) {
        return regionResolver.partitionForRegion(scope.region());
    }

    private String publicPrefix(Scope scope) {
        return regionResolver.buildArn("dynamodb", scope.region(), scope.accountId(), "");
    }

    void toPublic(Scope scope, JsonNode node) {
        toPublic(node, publicPrefix(scope), scope.region());
    }

    private static void toPublic(JsonNode node, String prefix, String region) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : object.properties()) {
                JsonNode value = field.getValue();
                if (value.isString() && PUBLIC_ARN_FIELDS.contains(field.getKey())) {
                    field.setValue(StringNode.valueOf(JsonNodes.asText(value).replace(LOCAL_ARN_PREFIX, prefix)));
                } else if (value.isString() && "awsRegion".equals(field.getKey())
                        && LOCAL_REGION.equals(JsonNodes.asText(value))) {
                    field.setValue(StringNode.valueOf(region));
                } else if (value.isContainer()) {
                    toPublic(value, prefix, region);
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(element -> toPublic(element, prefix, region));
        }
    }

    private JsonNode call(Scope scope, String action, ObjectNode body) {
        return execute(new Call(scope, Api.DYNAMODB, action, body)).successBody();
    }

    private ObjectNode body(String tableName, Object... nameValuePairs) {
        ObjectNode body = aws.createObjectNode().put("TableName", tableName);
        for (int i = 0; i < nameValuePairs.length; i += 2) {
            Object value = nameValuePairs[i + 1];
            if (value == null || value instanceof NullNode || value instanceof MissingNode) {
                continue;
            }
            String name = (String) nameValuePairs[i];
            body.set(name, value instanceof JsonNode node ? node : aws.valueToTree(value));
        }
        return body;
    }

    @Override
    public void putItem(Scope scope, String tableName, JsonNode item, String conditionExpression,
                        JsonNode expressionAttributeNames, JsonNode expressionAttributeValues) {
        call(scope, "PutItem", body(tableName, "Item", item, "ConditionExpression", conditionExpression,
                "ExpressionAttributeNames", expressionAttributeNames,
                "ExpressionAttributeValues", expressionAttributeValues));
    }

    @Override
    public JsonNode getItem(Scope scope, String tableName, JsonNode key) {
        return present(call(scope, "GetItem", body(tableName, "Key", key)).get("Item"));
    }

    @Override
    public void deleteItem(Scope scope, String tableName, JsonNode key, String conditionExpression,
                           JsonNode expressionAttributeNames, JsonNode expressionAttributeValues) {
        call(scope, "DeleteItem", body(tableName, "Key", key, "ConditionExpression", conditionExpression,
                "ExpressionAttributeNames", expressionAttributeNames,
                "ExpressionAttributeValues", expressionAttributeValues));
    }

    @Override
    public JsonNode updateItem(Scope scope, String tableName, JsonNode key, JsonNode attributeUpdates,
                               String updateExpression, JsonNode expressionAttributeNames,
                               JsonNode expressionAttributeValues, String returnValues, String conditionExpression) {
        JsonNode reply = call(scope, "UpdateItem", body(tableName, "Key", key, "AttributeUpdates", attributeUpdates,
                "UpdateExpression", updateExpression, "ExpressionAttributeNames", expressionAttributeNames,
                "ExpressionAttributeValues", expressionAttributeValues, "ReturnValues", returnValues,
                "ConditionExpression", conditionExpression));
        if ("ALL_NEW".equals(returnValues) || "ALL_OLD".equals(returnValues)) {
            return present(reply.get("Attributes"));
        }
        return null;
    }

    @Override
    public ScanPage scan(Scope scope, String tableName, String filterExpression, JsonNode expressionAttributeNames,
                         JsonNode expressionAttributeValues, JsonNode scanFilter, Integer limit,
                         JsonNode exclusiveStartKey) {
        JsonNode reply = call(scope, "Scan", body(tableName, "FilterExpression", filterExpression,
                "ExpressionAttributeNames", expressionAttributeNames,
                "ExpressionAttributeValues", expressionAttributeValues, "ScanFilter", scanFilter, "Limit", limit,
                "ExclusiveStartKey", exclusiveStartKey));
        List<JsonNode> items = new ArrayList<>();
        reply.path("Items").forEach(items::add);
        return new ScanPage(items, JsonNodes.asInt(reply.path("ScannedCount"), 0), present(reply.get("LastEvaluatedKey")));
    }

    private static JsonNode present(JsonNode node) {
        return node == null || node.isNull() ? null : node;
    }

    @Override
    public TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, Long readCapacity,
                                       Long writeCapacity, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes) {
        CapacityUnits capacity = readCapacity != null && writeCapacity != null
                ? new CapacityUnits(readCapacity, writeCapacity) : null;
        return createLocalTable(scope, tableName, keySchema, attributeDefinitions, capacity, null,
                globalSecondaryIndexes, localSecondaryIndexes);
    }

    @Override
    public TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, boolean onDemand,
                                       ThroughputSpec throughput, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes) {
        return createLocalTable(scope, tableName, keySchema, attributeDefinitions,
                onDemand ? null : throughput.capacity(), throughput.warm(), globalSecondaryIndexes,
                localSecondaryIndexes);
    }

    private TableDefinition createLocalTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                             List<AttributeDefinition> attributeDefinitions, CapacityUnits capacity,
                                             WarmUnits warm, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                             List<LocalSecondaryIndex> localSecondaryIndexes) {
        ObjectNode body = body(tableName, "KeySchema", keySchema, "AttributeDefinitions", attributeDefinitions);
        if (capacity != null) {
            body.put("BillingMode", "PROVISIONED").set("ProvisionedThroughput", capacity(capacity));
        } else {
            body.put("BillingMode", "PAY_PER_REQUEST");
        }
        if (warm != null) {
            body.set("WarmThroughput", warm(warm));
        }
        if (globalSecondaryIndexes != null && !globalSecondaryIndexes.isEmpty()) {
            ArrayNode indexes = body.putArray("GlobalSecondaryIndexes");
            for (GlobalSecondaryIndex gsi : globalSecondaryIndexes) {
                ObjectNode index = index(indexes, gsi.getIndexName(), gsi.getKeySchema(), gsi.getProjectionType(),
                        gsi.getNonKeyAttributes());
                if (capacity != null) {
                    long read = gsi.getProvisionedThroughput().getReadCapacityUnits();
                    long write = gsi.getProvisionedThroughput().getWriteCapacityUnits();
                    index.set("ProvisionedThroughput",
                            read > 0 && write > 0 ? capacity(new CapacityUnits(read, write)) : capacity(capacity));
                }
                if (gsi.getWarmReadUnitsPerSecond() != null || gsi.getWarmWriteUnitsPerSecond() != null) {
                    index.set("WarmThroughput",
                            warm(new WarmUnits(gsi.getWarmReadUnitsPerSecond(), gsi.getWarmWriteUnitsPerSecond())));
                }
            }
        }
        if (localSecondaryIndexes != null && !localSecondaryIndexes.isEmpty()) {
            ArrayNode indexes = body.putArray("LocalSecondaryIndexes");
            for (LocalSecondaryIndex lsi : localSecondaryIndexes) {
                index(indexes, lsi.getIndexName(), lsi.getKeySchema(), lsi.getProjectionType(),
                        lsi.getNonKeyAttributes());
            }
        }
        return table(call(scope, "CreateTable", body).path("TableDescription"));
    }

    @Override
    public TableDefinition updateThroughput(Scope scope, String tableName, ThroughputChange change) {
        ObjectNode body = body(tableName);
        if (change.table().capacity() != null) {
            body.set("ProvisionedThroughput", capacity(change.table().capacity()));
        }
        if (change.table().warm() != null) {
            body.set("WarmThroughput", warm(change.table().warm()));
        }
        if (!change.indexes().isEmpty()) {
            ArrayNode updates = body.putArray("GlobalSecondaryIndexUpdates");
            change.indexes().forEach((indexName, spec) -> {
                ObjectNode update = updates.addObject().putObject("Update").put("IndexName", indexName);
                if (spec.capacity() != null) {
                    update.set("ProvisionedThroughput", capacity(spec.capacity()));
                }
                if (spec.warm() != null) {
                    update.set("WarmThroughput", warm(spec.warm()));
                }
            });
        }
        return table(call(scope, "UpdateTable", body).path("TableDescription"));
    }

    // ponytail: Local keeps no encryption setting and answers an UpdateTable that only sets one with
    // "Nothing to update", so the setting gets CreateTable's checks and the table is left as it is.
    @Override
    public TableDefinition enableServerSideEncryption(Scope scope, String tableName, String sseType,
                                                      String kmsMasterKeyId) {
        NativeDynamoDbTableService.requireValidSseSpecification(sseType, kmsMasterKeyId);
        return describeTable(scope, tableName);
    }

    @Override
    public TableDefinition setDeletionProtection(Scope scope, String tableName, boolean enabled) {
        return table(call(scope, "UpdateTable", body(tableName, "DeletionProtectionEnabled", enabled))
                .path("TableDescription"));
    }

    private ObjectNode capacity(CapacityUnits capacity) {
        return aws.createObjectNode()
                .put("ReadCapacityUnits", capacity.readCapacityUnits())
                .put("WriteCapacityUnits", capacity.writeCapacityUnits());
    }

    private ObjectNode warm(WarmUnits warm) {
        ObjectNode node = aws.createObjectNode();
        if (warm.readUnitsPerSecond() != null) {
            node.put("ReadUnitsPerSecond", warm.readUnitsPerSecond());
        }
        if (warm.writeUnitsPerSecond() != null) {
            node.put("WriteUnitsPerSecond", warm.writeUnitsPerSecond());
        }
        return node;
    }

    @Override
    public TableDefinition createOnDemandTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                               List<AttributeDefinition> attributeDefinitions,
                                               List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                               List<LocalSecondaryIndex> localSecondaryIndexes) {
        return createTable(scope, tableName, keySchema, attributeDefinitions, null, null, globalSecondaryIndexes,
                localSecondaryIndexes);
    }

    private ObjectNode index(ArrayNode indexes, String indexName, List<KeySchemaElement> keySchema,
                             String projectionType, List<String> nonKeyAttributes) {
        ObjectNode index = indexes.addObject().put("IndexName", indexName);
        index.set("KeySchema", aws.valueToTree(keySchema));
        ObjectNode projection = index.putObject("Projection")
                .put("ProjectionType", projectionType == null ? "ALL" : projectionType);
        if (nonKeyAttributes != null && !nonKeyAttributes.isEmpty()) {
            projection.set("NonKeyAttributes", aws.valueToTree(nonKeyAttributes));
        }
        return index;
    }

    @Override
    public TableDefinition describeTable(Scope scope, String tableName) {
        return table(call(scope, "DescribeTable", body(tableName)).path("Table"));
    }

    @Override
    public Optional<TableDefinition> findTable(Scope scope, String tableName) {
        try {
            return Optional.of(describeTable(scope, tableName));
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public void deleteTable(Scope scope, String tableName) {
        call(scope, "DeleteTable", body(tableName));
    }

    @Override
    public TableDefinition enableStream(Scope scope, String tableName, String viewType) {
        String type = viewType == null ? "NEW_AND_OLD_IMAGES" : viewType;
        TableDefinition current = describeTable(scope, tableName);
        if (current.isStreamEnabled()) {
            if (viewType == null || type.equals(current.getStreamViewType())) {
                return current;
            }
            // The view type of a live stream cannot change, so another one starts a new stream
            updateStream(scope, tableName, false, null);
        }
        return updateStream(scope, tableName, true, type);
    }

    /** DynamoDB Local cannot turn an earlier stream back on, so the table gets a live one of the same view type. */
    @Override
    public TableDefinition restoreStream(Scope scope, String tableName, String streamArn, String viewType) {
        return enableStream(scope, tableName, viewType);
    }

    @Override
    public TableDefinition disableStream(Scope scope, String tableName) {
        TableDefinition current = describeTable(scope, tableName);
        if (!current.isStreamEnabled()) {
            return current;
        }
        return updateStream(scope, tableName, false, null);
    }

    private TableDefinition updateStream(Scope scope, String tableName, boolean enabled, String viewType) {
        ObjectNode body = body(tableName);
        ObjectNode spec = body.putObject("StreamSpecification").put("StreamEnabled", enabled);
        if (viewType != null) {
            spec.put("StreamViewType", viewType);
        }
        return table(call(scope, "UpdateTable", body).path("TableDescription"));
    }

    @Override
    public TableDefinition updatePointInTimeRecovery(Scope scope, String tableName, boolean enabled,
                                                     Integer recoveryPeriodInDays) {
        if (enabled) {
            LOG.warnv("DynamoDB Local has no point-in-time recovery, leaving it off for table {0}", tableName);
        }
        return describeTable(scope, tableName);
    }

    @Override
    public TimeToLive timeToLive(Scope scope, String tableName) {
        JsonNode description = call(scope, "DescribeTimeToLive", body(tableName)).path("TimeToLiveDescription");
        return new TimeToLive("ENABLED".equals(text(description, "TimeToLiveStatus")),
                text(description, "AttributeName"));
    }

    @Override
    public void updateTimeToLive(Scope scope, String tableName, String attributeName, boolean enabled) {
        ObjectNode body = body(tableName);
        body.putObject("TimeToLiveSpecification").put("AttributeName", attributeName).put("Enabled", enabled);
        call(scope, "UpdateTimeToLive", body);
    }

    private TableDefinition table(JsonNode description) {
        TableDefinition table = aws.convertValue(description, TableDefinition.class);
        JsonNode spec = description.path("StreamSpecification");
        table.setStreamEnabled(JsonNodes.asBoolean(spec.path("StreamEnabled"), false));
        table.setStreamViewType(text(spec, "StreamViewType"));
        table.setStreamArn(table.isStreamEnabled() ? text(description, "LatestStreamArn") : null);
        table.setTableId(JsonNodes.asText(description.path("TableId")));
        return table;
    }

    @Override
    public Optional<String> resourcePolicy(Scope scope, String tableName) {
        return Optional.empty();
    }

    @Override
    public void putResourcePolicy(Scope scope, String tableName, String policy) {
        throw new AwsException("ValidationException", RESOURCE_POLICIES_UNSUPPORTED, 400);
    }

    @Override
    public void deleteResourcePolicy(Scope scope, String tableName) {
    }

    @Override
    public Map<String, String> listTagsOfResource(Scope scope, String resourceArn) {
        return new LinkedHashMap<>(tags.getForAccount(scope.accountId(), existingTableKey(scope, resourceArn))
                .orElse(Map.of()));
    }

    // ponytail: no tag limits or tag-key validation; Floci records what callers send.
    @Override
    public void tagResource(Scope scope, String resourceArn, Map<String, String> tagsToAdd) {
        String key = existingTableKey(scope, resourceArn);
        synchronized (tags) {
            Map<String, String> current = new LinkedHashMap<>(tags.getForAccount(scope.accountId(), key).orElse(Map.of()));
            current.putAll(tagsToAdd);
            tags.putForAccount(scope.accountId(), key, current);
        }
    }

    @Override
    public void untagResource(Scope scope, String resourceArn, List<String> tagKeys) {
        String key = existingTableKey(scope, resourceArn);
        synchronized (tags) {
            Map<String, String> current = new LinkedHashMap<>(tags.getForAccount(scope.accountId(), key).orElse(Map.of()));
            tagKeys.forEach(current::remove);
            tags.putForAccount(scope.accountId(), key, current);
        }
    }

    /**
     * The tags Floci records for the table {@code arn} names in the account and Region it names, matched on the whole
     * ARN, or for the table whose index it names, when DynamoDB Local describes that table, and for an index as
     * holding it, as ListTagsOfResource asks it; none for a table DynamoDB Local no longer has.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "dynamodb")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        boolean index = parts.length == 4 && "index".equals(parts[2]);
        if (!"table".equals(parts[0]) || parts.length != 2 && !index) {
            return Map.of();
        }
        String tableArn = regionResolver.buildArn("dynamodb", parsed.region(), parsed.accountId(),
                "table/" + parts[1]);
        if (!arn.equals(index ? tableArn + "/index/" + parts[3] : tableArn)) {
            return Map.of();
        }
        Map<String, String> held = AccountAwareStorageBackend.readInAccount(tags, parsed.accountId(),
                key(parsed.region(), parts[1])).orElse(Map.of());
        if (held.isEmpty() || !findTable(new Scope(parsed.accountId(), parsed.region()), parts[1])
                .map(table -> !index || table.holdsIndex(parts[3])).orElse(false)) {
            return Map.of();
        }
        return held;
    }

    /**
     * The table {@code arn} names, matched on the whole ARN in the account and Region it names, as DynamoDB Local
     * describes it; empty for an index's ARN, any other, or a table DynamoDB Local does not have.
     */
    @Override
    public Optional<TableDefinition> storedTable(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "dynamodb")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (parts.length != 2 || !"table".equals(parts[0]) || !arn.equals(
                regionResolver.buildArn("dynamodb", parsed.region(), parsed.accountId(), parsed.resource()))) {
            return Optional.empty();
        }
        return findTable(new Scope(parsed.accountId(), parsed.region()), parts[1]);
    }

    private String existingTableKey(Scope scope, String resourceArn) {
        if (!AwsArnUtils.looksLikeArn(resourceArn)) {
            throw new AwsException("ValidationException", "Invalid TableArn", 400);
        }
        String name = ownTableName(scope, resourceArn);
        describeTable(scope, name);
        return key(scope.region(), name);
    }

    /**
     * DynamoDB Local has no Kinesis forwarding. The three destination calls leave the table as it is
     * and log a warning, so a template declaring {@code KinesisStreamSpecification} deploys on this
     * backend without forwarding. Enabling still needs the stream to exist, as on AWS.
     */
    @Override
    public TableDefinition enableKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                             String precision) {
        try {
            RequestScopes.runAs(scope.accountId(), () -> kinesisService.describeStreamByArn(streamArn, scope.region()));
        } catch (AwsException e) {
            throw new AwsException("ResourceNotFoundException", "Kinesis stream not found: " + streamArn, 400);
        }
        return ignoredKinesisDestinationCall(scope, tableName, streamArn);
    }

    @Override
    public TableDefinition disableKinesisStreamingDestination(Scope scope, String tableName, String streamArn) {
        return ignoredKinesisDestinationCall(scope, tableName, streamArn);
    }

    @Override
    public TableDefinition updateKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                             String precision) {
        return ignoredKinesisDestinationCall(scope, tableName, streamArn);
    }

    private TableDefinition ignoredKinesisDestinationCall(Scope scope, String tableName, String streamArn) {
        LOG.warnv("{0}; the destination {1} of table {2} is ignored", KINESIS_DESTINATIONS_UNSUPPORTED, streamArn,
                tableName);
        return describeTable(scope, tableName);
    }

    @Override
    public TableDefinition applyReplicaUpdates(Scope scope, String tableName, List<String> addRegions,
                                               List<String> removeRegions) {
        throw new AwsException("ValidationException", REPLICAS_UNSUPPORTED, 400);
    }

    @Override
    public TableDefinition addStrongReplicas(Scope scope, String tableName, List<String> replicaRegions,
                                             String witnessRegion) {
        throw new AwsException("ValidationException", REPLICAS_UNSUPPORTED, 400);
    }

    @Override
    public TableDefinition removeStrongReplicas(Scope scope, String tableName) {
        throw new AwsException("ValidationException", REPLICAS_UNSUPPORTED, 400);
    }

    @Override
    public TableDefinition setDisassociationProtection(Scope scope, String tableName, boolean enabled) {
        throw new AwsException("ValidationException", REPLICAS_UNSUPPORTED, 400);
    }

    @Override
    public TableDefinition disassociateReplica(Scope scope, String tableName) {
        throw new AwsException("ValidationException", REPLICAS_UNSUPPORTED, 400);
    }

    // ponytail: Local cannot list its namespaces, so regions come from the tag store: a region Floci
    // has no table record for (made directly on Local, or lost with memory storage) is not listed.
    @Override
    public List<ExplorerResource> resources(String accountId) {
        List<String> regions = tags.keysForAccount(accountId).stream()
                .map(k -> k.substring(0, k.indexOf('/')))
                .distinct()
                .sorted()
                .toList();
        List<ExplorerResource> resources = new ArrayList<>();
        for (String region : regions) {
            Scope scope = new Scope(accountId, region);
            String start = null;
            do {
                ObjectNode request = objectMapper.createObjectNode();
                if (start != null) {
                    request.put("ExclusiveStartTableName", start);
                }
                JsonNode page = call(scope, "ListTables", request);
                for (JsonNode tableName : page.path("TableNames")) {
                    String name = JsonNodes.asText(tableName);
                    resources.add(new ExplorerResource(
                            regionResolver.buildArn("dynamodb", region, accountId, "table/" + name),
                            "dynamodb:table", "dynamodb", region, accountId, Instant.now(),
                            tags.getForAccount(accountId, key(region, name)).orElse(Map.of())));
                }
                start = text(page, "LastEvaluatedTableName");
            } while (start != null);
        }
        return resources;
    }

    @Override
    public void start() {
        long deadline = System.nanoTime() + readiness.toNanos();
        while (true) {
            if (ready(deadline)) {
                LOG.infov("DynamoDB backend: DynamoDB Local at {0}", client.endpoint());
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for DynamoDB Local at "
                        + client.endpoint(), e);
            }
        }
    }

    private boolean ready(long deadline) {
        Reply reply;
        try {
            reply = client.send(PROBE, Api.DYNAMODB, "ListTables", objectMapper.createObjectNode().put("Limit", 1),
                    Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
        } catch (JacksonException | IOException e) {
            if (System.nanoTime() - deadline >= 0) {
                throw new IllegalStateException("DynamoDB Local at " + client.endpoint() + " is not reachable after "
                        + readiness.toSeconds() + "s", e);
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for DynamoDB Local at " + client.endpoint(), e);
        }
        if (reply.status() >= 200 && reply.status() < 300) {
            return true;
        }
        throw new IllegalStateException("DynamoDB Local at " + client.endpoint() + " answered ListTables with status "
                + reply.status() + ": " + reply.body());
    }

    @Override
    public void checkReset() {
        throw new AwsException("UnsupportedOperation", "The DynamoDB Local backend keeps its data outside Floci; "
                + "reset the external DynamoDB Local instance instead", 409);
    }

    @Override
    public void beforeReset() {
    }

    @Override
    public void reset() {
    }

    @Override
    public void afterReset() {
    }

    @Override
    public void stop() {
        client.close();
    }

    private static String key(String region, String tableName) {
        return region + "/" + tableName;
    }

    private static Map<String, String> tagsFrom(JsonNode tagList) {
        Map<String, String> result = new LinkedHashMap<>();
        tagList.forEach(tag -> result.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value"))));
        return result;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
