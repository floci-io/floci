package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.services.dynamodb.DynamoDbLoneSurrogates;
import io.floci.aws.services.dynamodb.DynamoDbMapOrder;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.DynamoDbStreamService;
import io.floci.aws.services.dynamodb.DynamoDbTtlService;
import io.floci.aws.services.dynamodb.NativeDynamoDbJsonHandler;
import io.floci.aws.services.dynamodb.NativeDynamoDbStreamsJsonHandler;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.quarkus.arc.ClientProxy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The native engine behind the DynamoDB seam. Raw calls go to the native wire handlers and typed
 * calls go straight to {@link DynamoDbService}, each under the scope's account.
 */
@ApplicationScoped
@Typed(NativeDynamoDbBackend.class)
public class NativeDynamoDbBackend implements DynamoDbBackend {

    private final NativeDynamoDbJsonHandler jsonHandler;
    private final NativeDynamoDbStreamsJsonHandler streamsHandler;
    private final NativeDynamoDbTableService tableService;
    private final DynamoDbService dynamoDbService;
    private final DynamoDbStreamService streamService;
    private final DynamoDbTtlService ttlService;
    private final ObjectMapper objectMapper;

    @Inject
    public NativeDynamoDbBackend(NativeDynamoDbJsonHandler jsonHandler,
                                 NativeDynamoDbStreamsJsonHandler streamsHandler,
                                 NativeDynamoDbTableService tableService,
                                 DynamoDbService dynamoDbService, DynamoDbStreamService streamService,
                                 DynamoDbTtlService ttlService, ObjectMapper objectMapper) {
        this.jsonHandler = jsonHandler;
        this.streamsHandler = streamsHandler;
        this.tableService = tableService;
        this.dynamoDbService = dynamoDbService;
        this.streamService = streamService;
        this.ttlService = ttlService;
        this.objectMapper = objectMapper;
    }

    /**
     * Resolves the engine beans so their constructors load persisted items, recover interrupted
     * jobs and rebuild stream buffers now, before any consumer reads, then schedules the TTL sweep.
     */
    @Override
    public void start() {
        ClientProxy.unwrap(dynamoDbService);
        ClientProxy.unwrap(streamService);
        ttlService.start();
    }

    /** A native reset is always allowed. */
    @Override
    public void checkReset() {
    }

    @Override
    public void beforeReset() {
        ttlService.pause();
        dynamoDbService.suspendTableStateWindows();
        dynamoDbService.suspendPointInTimePacking();
    }

    @Override
    public void reset() {
        dynamoDbService.clearProcessState();
    }

    @Override
    public void afterReset() {
        dynamoDbService.resumePointInTimePacking();
        dynamoDbService.finishSuspendedTableStateWindows();
        ttlService.resume();
    }

    @Override
    public void stop() {
        ttlService.stop();
        dynamoDbService.stopKinesisForwarding();
    }

    @Override
    public Reply execute(Call call) throws Exception {
        String region = call.scope().region();
        return RequestScopes.callAsChecked(call.scope().accountId(), () -> reply(switch (call.api()) {
            case DYNAMODB -> jsonHandler.handle(call.action(), call.body(), region);
            case DYNAMODB_STREAMS -> streamsHandler.handle(call.action(), call.body(), region);
        }));
    }

    private Reply reply(Response response) {
        Object entity = response.getEntity();
        JsonNode body;
        if (entity == null) {
            body = null;
        } else if (entity instanceof JsonNode node) {
            body = node;
        } else {
            body = objectMapper.valueToTree(entity);
        }
        return new Reply(response.getStatus(), body, response.getStringHeaders());
    }

    /** A Java consumer's value as a request's would be read, its lone surrogates replaced. */
    private static JsonNode stored(JsonNode node) {
        return DynamoDbLoneSurrogates.replace(node);
    }

    @Override
    public void putItem(Scope scope, String tableName, JsonNode item, String conditionExpression,
                        JsonNode expressionAttributeNames, JsonNode expressionAttributeValues) {
        dynamoDbService.validateConditionExpression(conditionExpression, expressionAttributeNames,
                expressionAttributeValues);
        RequestScopes.runAs(scope.accountId(), () -> dynamoDbService.putItem(tableName,
                DynamoDbMapOrder.sortedItem(stored(item)), conditionExpression,
                stored(expressionAttributeNames), stored(expressionAttributeValues), scope.region(), "NONE"));
    }

    @Override
    public JsonNode getItem(Scope scope, String tableName, JsonNode key) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.getItem(tableName, stored(key), scope.region()));
    }

    @Override
    public void deleteItem(Scope scope, String tableName, JsonNode key, String conditionExpression,
                           JsonNode expressionAttributeNames, JsonNode expressionAttributeValues) {
        dynamoDbService.validateConditionExpression(conditionExpression, expressionAttributeNames,
                expressionAttributeValues);
        RequestScopes.runAs(scope.accountId(), () -> dynamoDbService.deleteItem(tableName, stored(key),
                conditionExpression, stored(expressionAttributeNames), stored(expressionAttributeValues),
                scope.region(), "NONE"));
    }

    @Override
    public JsonNode updateItem(Scope scope, String tableName, JsonNode key, JsonNode attributeUpdates,
                               String updateExpression, JsonNode expressionAttributeNames,
                               JsonNode expressionAttributeValues, String returnValues, String conditionExpression) {
        dynamoDbService.validateConditionExpression(conditionExpression, expressionAttributeNames,
                expressionAttributeValues);
        dynamoDbService.validateUpdateExpression(updateExpression, expressionAttributeNames,
                expressionAttributeValues);
        DynamoDbService.UpdateResult result = RequestScopes.callAs(scope.accountId(), () ->
                dynamoDbService.updateItem(tableName, stored(key),
                        DynamoDbMapOrder.sortedAttributeUpdates(stored(attributeUpdates)), updateExpression,
                        stored(expressionAttributeNames),
                        DynamoDbMapOrder.sortedItem(stored(expressionAttributeValues)),
                        returnValues, conditionExpression, scope.region(), "NONE"));
        if ("ALL_NEW".equals(returnValues)) {
            return result.newItem();
        } else if ("ALL_OLD".equals(returnValues)) {
            return result.oldItem();
        } else {
            return null;
        }
    }

    @Override
    public ScanPage scan(Scope scope, String tableName, String filterExpression, JsonNode expressionAttributeNames,
                         JsonNode expressionAttributeValues, JsonNode scanFilter, Integer limit,
                         JsonNode exclusiveStartKey) {
        dynamoDbService.validateFilterExpression(filterExpression, expressionAttributeNames, expressionAttributeValues);
        DynamoDbService.ScanResult result = RequestScopes.callAs(scope.accountId(), () ->
                dynamoDbService.scan(tableName, filterExpression, stored(expressionAttributeNames),
                        stored(expressionAttributeValues), stored(scanFilter), limit, stored(exclusiveStartKey),
                        scope.region()));
        return new ScanPage(result.items(), result.scannedCount(), result.lastEvaluatedKey());
    }

    @Override
    public TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, Long readCapacity,
                                       Long writeCapacity, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes) {
        return RequestScopes.callAs(scope.accountId(), () -> dynamoDbService.createTable(tableName, keySchema,
                attributeDefinitions, readCapacity, writeCapacity, globalSecondaryIndexes, localSecondaryIndexes,
                scope.region()));
    }

    @Override
    public TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, boolean onDemand,
                                       ThroughputSpec throughput, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes) {
        return RequestScopes.callAs(scope.accountId(), () -> tableService.createTable(tableName, keySchema,
                attributeDefinitions, onDemand, throughput, globalSecondaryIndexes, localSecondaryIndexes,
                scope.region()));
    }

    @Override
    public TableDefinition updateThroughput(Scope scope, String tableName, ThroughputChange change) {
        return RequestScopes.callAs(scope.accountId(),
                () -> tableService.updateThroughput(tableName, change, scope.region()));
    }

    @Override
    public TableDefinition enableServerSideEncryption(Scope scope, String tableName, String sseType,
                                                      String kmsMasterKeyId) {
        return RequestScopes.callAs(scope.accountId(),
                () -> tableService.enableServerSideEncryption(tableName, sseType, kmsMasterKeyId, scope.region()));
    }

    @Override
    public TableDefinition setDeletionProtection(Scope scope, String tableName, boolean enabled) {
        return RequestScopes.callAs(scope.accountId(),
                () -> tableService.setDeletionProtection(tableName, enabled, scope.region()));
    }

    @Override
    public TableDefinition createOnDemandTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                               List<AttributeDefinition> attributeDefinitions,
                                               List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                               List<LocalSecondaryIndex> localSecondaryIndexes) {
        return RequestScopes.callAs(scope.accountId(), () -> dynamoDbService.createTable(tableName, keySchema,
                attributeDefinitions, null, null, globalSecondaryIndexes, localSecondaryIndexes,
                List.of(), "PAY_PER_REQUEST", scope.region()));
    }

    @Override
    public TableDefinition describeTable(Scope scope, String tableName) {
        return RequestScopes.callAs(scope.accountId(), () -> dynamoDbService.describeTable(tableName, scope.region()));
    }

    @Override
    public Optional<TableDefinition> findTable(Scope scope, String tableName) {
        return RequestScopes.callAs(scope.accountId(), () -> dynamoDbService.findTable(tableName, scope.region()));
    }

    @Override
    public void deleteTable(Scope scope, String tableName) {
        RequestScopes.runAs(scope.accountId(), () -> dynamoDbService.deleteTable(tableName, scope.region()));
    }

    @Override
    public TableDefinition enableStream(Scope scope, String tableName, String viewType) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.enableStream(tableName, viewType, scope.region()));
    }

    @Override
    public TableDefinition restoreStream(Scope scope, String tableName, String streamArn, String viewType) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.restoreStream(tableName, streamArn, viewType, scope.region()));
    }

    @Override
    public TableDefinition disableStream(Scope scope, String tableName) {
        return RequestScopes.callAs(scope.accountId(), () -> dynamoDbService.disableStream(tableName, scope.region()));
    }

    @Override
    public TableDefinition enableKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                             String precision) {
        return RequestScopes.callAs(scope.accountId(), () -> {
            tableService.enableKinesisStreamingDestination(tableName, streamArn, precision, scope.region());
            return dynamoDbService.describeTable(tableName, scope.region());
        });
    }

    @Override
    public TableDefinition disableKinesisStreamingDestination(Scope scope, String tableName, String streamArn) {
        return RequestScopes.callAs(scope.accountId(), () -> {
            tableService.disableKinesisStreamingDestination(tableName, streamArn, scope.region());
            return dynamoDbService.describeTable(tableName, scope.region());
        });
    }

    @Override
    public TableDefinition updateKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                             String precision) {
        return RequestScopes.callAs(scope.accountId(), () -> {
            tableService.updateKinesisStreamingDestination(tableName, streamArn, precision, scope.region());
            return dynamoDbService.describeTable(tableName, scope.region());
        });
    }

    @Override
    public TableDefinition updatePointInTimeRecovery(Scope scope, String tableName, boolean enabled,
                                                     Integer recoveryPeriodInDays) {
        RequestScopes.runAs(scope.accountId(), () -> dynamoDbService.updateContinuousBackups(
                tableName, enabled, recoveryPeriodInDays, scope.region()));
        return describeTable(scope, tableName);
    }

    // Mirrors the native DescribeTimeToLive: no attribute name is reported while TTL is off.
    @Override
    public TimeToLive timeToLive(Scope scope, String tableName) {
        TableDefinition table = describeTable(scope, tableName);
        boolean enabled = table.isTtlActive();
        return new TimeToLive(enabled, enabled ? table.getTtlAttributeName() : null);
    }

    @Override
    public void updateTimeToLive(Scope scope, String tableName, String attributeName, boolean enabled) {
        RequestScopes.runAs(scope.accountId(),
                () -> dynamoDbService.updateTimeToLive(tableName, attributeName, enabled, scope.region()));
    }

    @Override
    public Optional<String> resourcePolicy(Scope scope, String tableName) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.resourcePolicyOf(tableName, scope.region()));
    }

    @Override
    public void putResourcePolicy(Scope scope, String tableName, String policy) {
        RequestScopes.runAs(scope.accountId(),
                () -> dynamoDbService.putResourcePolicy(tableName, policy, scope.region()));
    }

    @Override
    public void deleteResourcePolicy(Scope scope, String tableName) {
        RequestScopes.runAs(scope.accountId(),
                () -> dynamoDbService.deleteResourcePolicy(tableName, null, scope.region()));
    }

    @Override
    public Map<String, String> listTagsOfResource(Scope scope, String resourceArn) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.listTagsOfResource(resourceArn, scope.region()));
    }

    @Override
    public void tagResource(Scope scope, String resourceArn, Map<String, String> tags) {
        RequestScopes.runAs(scope.accountId(), () -> dynamoDbService.tagResource(resourceArn, tags, scope.region()));
    }

    @Override
    public void untagResource(Scope scope, String resourceArn, List<String> tagKeys) {
        RequestScopes.runAs(scope.accountId(),
                () -> dynamoDbService.untagResource(resourceArn, tagKeys, scope.region()));
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return dynamoDbService.storedTags(arn);
    }

    @Override
    public Optional<TableDefinition> storedTable(String arn) {
        return dynamoDbService.storedTable(arn);
    }

    @Override
    public TableDefinition applyReplicaUpdates(Scope scope, String tableName, List<String> addRegions,
                                               List<String> removeRegions) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.applyReplicaUpdates(tableName, addRegions, removeRegions, scope.region()));
    }

    @Override
    public TableDefinition addStrongReplicas(Scope scope, String tableName, List<String> replicaRegions,
                                             String witnessRegion) {
        return RequestScopes.callAs(scope.accountId(),
                () -> tableService.addStrongReplicas(tableName, replicaRegions, witnessRegion, scope.region()));
    }

    @Override
    public TableDefinition removeStrongReplicas(Scope scope, String tableName) {
        return RequestScopes.callAs(scope.accountId(),
                () -> tableService.removeStrongReplicas(tableName, scope.region()));
    }

    @Override
    public TableDefinition setDisassociationProtection(Scope scope, String tableName, boolean enabled) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.setDisassociationProtection(tableName, enabled, scope.region()));
    }

    @Override
    public TableDefinition disassociateReplica(Scope scope, String tableName) {
        return RequestScopes.callAs(scope.accountId(),
                () -> dynamoDbService.disassociateReplica(tableName, scope.region()));
    }

    @Override
    public List<ExplorerResource> resources(String accountId) {
        return RequestScopes.callAs(accountId, dynamoDbService::getResources);
    }
}
