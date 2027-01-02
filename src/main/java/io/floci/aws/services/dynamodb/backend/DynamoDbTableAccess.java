package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Typed table operations for Java consumers that manage DynamoDB tables directly. */
public interface DynamoDbTableAccess {

    /** A table's time-to-live setting, as DescribeTimeToLive reports it. */
    record TimeToLive(boolean enabled, String attributeName) {
    }

    /** The provisioned capacity of a table or an index. */
    record CapacityUnits(long readCapacityUnits, long writeCapacityUnits) {
    }

    /** A warm throughput a table or an index should have. A null member is left as it is. */
    record WarmUnits(Long readUnitsPerSecond, Long writeUnitsPerSecond) {
    }

    /** What a template declares for one table or index. A null member is not declared. */
    record ThroughputSpec(CapacityUnits capacity, WarmUnits warm) {
    }

    /** The throughput to apply to a table and to some of its indexes, by index name. */
    record ThroughputChange(ThroughputSpec table, Map<String, ThroughputSpec> indexes) {
    }

    TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                List<AttributeDefinition> attributeDefinitions, Long readCapacity,
                                Long writeCapacity, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                List<LocalSecondaryIndex> localSecondaryIndexes);

    /**
     * Creates a table with the declared throughput. An index takes its own capacity and warm
     * throughput from its {@link GlobalSecondaryIndex}.
     */
    TableDefinition createTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                List<AttributeDefinition> attributeDefinitions, boolean onDemand,
                                ThroughputSpec throughput, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                List<LocalSecondaryIndex> localSecondaryIndexes);

    /** One UpdateTable that changes the capacity and warm throughput of the table and of the named indexes. */
    TableDefinition updateThroughput(Scope scope, String tableName, ThroughputChange change);

    /**
     * Turns server-side encryption on as CreateTable's {@code SSESpecification} does, with its checks.
     * A null {@code sseType} means KMS, and a null {@code kmsMasterKeyId} the AWS managed key.
     */
    TableDefinition enableServerSideEncryption(Scope scope, String tableName, String sseType, String kmsMasterKeyId);

    /** One UpdateTable that turns deletion protection on or off. */
    TableDefinition setDeletionProtection(Scope scope, String tableName, boolean enabled);

    TableDefinition createOnDemandTable(Scope scope, String tableName, List<KeySchemaElement> keySchema,
                                        List<AttributeDefinition> attributeDefinitions,
                                        List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                        List<LocalSecondaryIndex> localSecondaryIndexes);

    TableDefinition describeTable(Scope scope, String tableName);

    Optional<TableDefinition> findTable(Scope scope, String tableName);

    /** Deletes the table, or refuses as DeleteTable does while its deletion protection is on. */
    void deleteTable(Scope scope, String tableName);

    TableDefinition enableStream(Scope scope, String tableName, String viewType);

    /**
     * Puts back the stream a table had before a stack update that is rolled back. When that is not possible, another
     * stream with {@code viewType} takes its place, so the caller compares the ARN.
     */
    TableDefinition restoreStream(Scope scope, String tableName, String streamArn, String viewType);

    TableDefinition disableStream(Scope scope, String tableName);

    TableDefinition enableKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                      String precision);

    TableDefinition disableKinesisStreamingDestination(Scope scope, String tableName, String streamArn);

    TableDefinition updateKinesisStreamingDestination(Scope scope, String tableName, String streamArn,
                                                      String precision);

    /**
     * Turns point-in-time recovery on or off, as UpdateContinuousBackups does. A null
     * {@code recoveryPeriodInDays} keeps the period of a table that already has recovery on.
     */
    TableDefinition updatePointInTimeRecovery(Scope scope, String tableName, boolean enabled,
                                              Integer recoveryPeriodInDays);

    TimeToLive timeToLive(Scope scope, String tableName);

    void updateTimeToLive(Scope scope, String tableName, String attributeName, boolean enabled);

    /** The resource-based policy attached to the table, empty when it has none. */
    Optional<String> resourcePolicy(Scope scope, String tableName);

    /** Attaches {@code policy} to the table, replacing the one it has. */
    void putResourcePolicy(Scope scope, String tableName, String policy);

    /** Detaches the table's resource-based policy; a table with none is left as it is. */
    void deleteResourcePolicy(Scope scope, String tableName);

    Map<String, String> listTagsOfResource(Scope scope, String resourceArn);

    void tagResource(Scope scope, String resourceArn, Map<String, String> tags);

    void untagResource(Scope scope, String resourceArn, List<String> tagKeys);

    /**
     * The tags held for the table {@code arn} names, or for the table whose index it names, as an index inherits its
     * table's tags, in the account and Region the ARN names, read without changing anything; empty for an ARN naming
     * no table or index held, or any other resource.
     */
    Map<String, String> storedTags(String arn);

    /**
     * The table {@code arn} names, in the account and Region the ARN names, read without changing anything; empty for
     * an ARN naming no table held, an index's, or any other resource's.
     */
    Optional<TableDefinition> storedTable(String arn);

    TableDefinition applyReplicaUpdates(Scope scope, String tableName, List<String> addRegions,
                                        List<String> removeRegions);

    /**
     * Makes the scope's table a strongly consistent global table with {@code replicaRegions} and, when not null, a
     * witness in {@code witnessRegion}.
     */
    TableDefinition addStrongReplicas(Scope scope, String tableName, List<String> replicaRegions,
                                      String witnessRegion);

    /** Makes a strongly consistent global table a regional one again. */
    TableDefinition removeStrongReplicas(Scope scope, String tableName);

    TableDefinition setDisassociationProtection(Scope scope, String tableName, boolean enabled);

    /** Makes the table of the scope's Region a regional one that keeps its items. */
    TableDefinition disassociateReplica(Scope scope, String tableName);

    List<ExplorerResource> resources(String accountId);
}
