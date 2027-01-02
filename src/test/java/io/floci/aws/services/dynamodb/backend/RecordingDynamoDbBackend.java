package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A DynamoDB backend with no state: each typed call is recorded with the account and region it
 * was given and answered with a canned value, so a test can see exactly what a consumer asked for.
 */
public final class RecordingDynamoDbBackend implements DynamoDbItemAccess, DynamoDbTableAccess {

    /** One typed call. {@code region} is null for {@code resources}, which takes an account only. */
    public record Invocation(String method, String accountId, String region) {

        public static Invocation of(String method, Scope scope) {
            return new Invocation(method, scope.accountId(), scope.region());
        }
    }

    public static final String TABLE_NAME = "recorded-table";
    public static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/" + TABLE_NAME;
    public static final ExplorerResource RESOURCE = new ExplorerResource(TABLE_ARN, "dynamodb:table", "dynamodb",
            "us-east-1", "000000000000", Instant.EPOCH, Map.of());

    private final List<Invocation> invocations = new CopyOnWriteArrayList<>();

    public List<Invocation> invocations() {
        return List.copyOf(invocations);
    }

    private TableDefinition record(String method, Scope scope) {
        invocations.add(Invocation.of(method, scope));
        TableDefinition table = new TableDefinition();
        table.setTableName(TABLE_NAME);
        table.setTableArn(TABLE_ARN);
        table.setKeySchema(List.of(new KeySchemaElement("id", "HASH")));
        table.setAttributeDefinitions(List.of(new AttributeDefinition("id", "S")));
        return table;
    }

    @Override
    public void putItem(Scope scope, String tableName, JsonNode item, String conditionExpression,
                        JsonNode expressionAttributeNames, JsonNode expressionAttributeValues) {
        record("putItem", scope);
    }

    @Override
    public JsonNode getItem(Scope scope, String tableName, JsonNode key) {
        record("getItem", scope);
        return null;
    }

    @Override
    public void deleteItem(Scope scope, String tableName, JsonNode key, String conditionExpression,
                           JsonNode expressionAttributeNames, JsonNode expressionAttributeValues) {
        record("deleteItem", scope);
    }

    @Override
    public JsonNode updateItem(Scope scope, String tableName, JsonNode key, JsonNode attributeUpdates,
                               String updateExpression, JsonNode expressionAttributeNames,
                               JsonNode expressionAttributeValues, String returnValues, String conditionExpression) {
        record("updateItem", scope);
        return null;
    }

    @Override
    public ScanPage scan(Scope scope, String tableName, String filterExpression, JsonNode expressionAttributeNames,
                         JsonNode expressionAttributeValues, JsonNode scanFilter, Integer limit,
                         JsonNode exclusiveStartKey) {
        record("scan", scope);
        return new ScanPage(List.of(), 0, null);
    }

    @Override
    public TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, Long readCapacity,
                                       Long writeCapacity, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes) {
        return record("createTable", scope);
    }

    @Override
    public TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, boolean onDemand,
                                       ThroughputSpec throughput, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes) {
        return record("createTable", scope);
    }

    @Override
    public TableDefinition updateThroughput(Scope scope, String tableName, ThroughputChange change) {
        return record("updateThroughput", scope);
    }

    @Override
    public TableDefinition enableServerSideEncryption(Scope scope, String tableName, String sseType,
                                                      String kmsMasterKeyId) {
        return record("enableServerSideEncryption", scope);
    }

    @Override
    public TableDefinition setDeletionProtection(Scope scope, String tableName, boolean enabled) {
        return record("setDeletionProtection", scope);
    }

    @Override
    public TableDefinition createOnDemandTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                               List<AttributeDefinition> attributeDefinitions,
                                               List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                               List<LocalSecondaryIndex> localSecondaryIndexes) {
        return record("createOnDemandTable", scope);
    }

    @Override
    public TableDefinition describeTable(Scope scope, String tableName) {
        return record("describeTable", scope);
    }

    @Override
    public Optional<TableDefinition> findTable(Scope scope, String tableName) {
        return Optional.of(record("findTable", scope));
    }

    @Override
    public void deleteTable(Scope scope, String tableName) {
        record("deleteTable", scope);
    }

    @Override
    public TableDefinition enableStream(Scope scope, String tableName, String viewType) {
        return record("enableStream", scope);
    }

    @Override
    public TableDefinition restoreStream(Scope scope, String tableName, String streamArn, String viewType) {
        return record("restoreStream", scope);
    }

    @Override
    public TableDefinition disableStream(Scope scope, String tableName) {
        return record("disableStream", scope);
    }

    @Override
    public TableDefinition enableKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                             String precision) {
        return record("enableKinesisStreamingDestination", scope);
    }

    @Override
    public TableDefinition disableKinesisStreamingDestination(Scope scope, String tableName, String streamArn) {
        return record("disableKinesisStreamingDestination", scope);
    }

    @Override
    public TableDefinition updateKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                             String precision) {
        return record("updateKinesisStreamingDestination", scope);
    }

    @Override
    public TableDefinition updatePointInTimeRecovery(Scope scope, String tableName, boolean enabled,
                                                     Integer recoveryPeriodInDays) {
        return record("updatePointInTimeRecovery", scope);
    }

    @Override
    public TimeToLive timeToLive(Scope scope, String tableName) {
        record("timeToLive", scope);
        return new TimeToLive(false, null);
    }

    @Override
    public void updateTimeToLive(Scope scope, String tableName, String attributeName, boolean enabled) {
        record("updateTimeToLive", scope);
    }

    @Override
    public Optional<String> resourcePolicy(Scope scope, String tableName) {
        record("resourcePolicy", scope);
        return Optional.empty();
    }

    @Override
    public void putResourcePolicy(Scope scope, String tableName, String policy) {
        record("putResourcePolicy", scope);
    }

    @Override
    public void deleteResourcePolicy(Scope scope, String tableName) {
        record("deleteResourcePolicy", scope);
    }

    @Override
    public Map<String, String> listTagsOfResource(Scope scope, String resourceArn) {
        record("listTagsOfResource", scope);
        return Map.of();
    }

    @Override
    public void tagResource(Scope scope, String resourceArn, Map<String, String> tags) {
        record("tagResource", scope);
    }

    @Override
    public void untagResource(Scope scope, String resourceArn, List<String> tagKeys) {
        record("untagResource", scope);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        invocations.add(new Invocation("storedTags", null, null));
        return Map.of();
    }

    @Override
    public Optional<TableDefinition> storedTable(String arn) {
        invocations.add(new Invocation("storedTable", null, null));
        return Optional.empty();
    }

    @Override
    public TableDefinition applyReplicaUpdates(Scope scope, String tableName, List<String> addRegions,
                                               List<String> removeRegions) {
        return record("applyReplicaUpdates", scope);
    }

    @Override
    public TableDefinition addStrongReplicas(Scope scope, String tableName, List<String> replicaRegions,
                                             String witnessRegion) {
        return record("addStrongReplicas", scope);
    }

    @Override
    public TableDefinition removeStrongReplicas(Scope scope, String tableName) {
        return record("removeStrongReplicas", scope);
    }

    @Override
    public TableDefinition setDisassociationProtection(Scope scope, String tableName, boolean enabled) {
        return record("setDisassociationProtection", scope);
    }

    @Override
    public TableDefinition disassociateReplica(Scope scope, String tableName) {
        return record("disassociateReplica", scope);
    }

    @Override
    public List<ExplorerResource> resources(String accountId) {
        invocations.add(new Invocation("resources", accountId, null));
        return List.of(RESOURCE);
    }
}
