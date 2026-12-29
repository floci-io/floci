package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.GsiThroughputUpdate;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.OnDemandThroughput;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.Throughput;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.UpdateTableRequest;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What a Create or Update of ReplicaUpdates sets for one replica. The table's own values are those of its home
 * Region, and the values of the other replicas are kept beside them.
 */
record DynamoDbReplicaSettings(String region, String tableClass, String kmsMasterKeyId, ReadLimits limits,
                               List<IndexLimits> indexes) {

    record ReadLimits(Long provisioned, Integer onDemand) {

        static ReadLimits of(JsonNode owner) {
            JsonNode provisioned = owner.path("ProvisionedThroughputOverride").path("ReadCapacityUnits");
            OnDemandThroughput onDemand =
                    NativeDynamoDbJsonHandler.parseOnDemandThroughput(owner.path("OnDemandThroughputOverride"));
            return new ReadLimits(
                    provisioned.isNumber() ? DynamoDbCapacityQuotas.capacityUnits(provisioned, 0) : null,
                    onDemand != null ? onDemand.maxReadRequestUnits() : null);
        }
    }

    record IndexLimits(String indexName, ReadLimits limits) {}

    static DynamoDbReplicaSettings of(JsonNode action) {
        List<IndexLimits> indexes = new ArrayList<>();
        for (JsonNode index : action.path("GlobalSecondaryIndexes")) {
            indexes.add(new IndexLimits(JsonNodes.asText(index.path("IndexName")), ReadLimits.of(index)));
        }
        return new DynamoDbReplicaSettings(JsonNodes.asText(action.path("RegionName")),
                JsonNodes.asText(action.path("TableClassOverride"), null),
                JsonNodes.asText(action.path("KMSMasterKeyId"), null), ReadLimits.of(action), indexes);
    }

    DynamoDbReplicaSettings withKey(String kmsMasterKeyArn) {
        return new DynamoDbReplicaSettings(region, tableClass, kmsMasterKeyArn, limits, indexes);
    }

    void requireToFit(TableDefinition table) {
        NativeDynamoDbTableService.requireNoThroughputOnDemand(table.getBillingMode(), limits.provisioned() != null
                || indexes.stream().anyMatch(index -> index.limits().provisioned() != null));
        DynamoDbCapacityQuotas.requireWithinTableQuota(limits.provisioned(), null, region);
        for (IndexLimits index : indexes) {
            if (table.findGsi(index.indexName()).isEmpty()) {
                throw new AwsException("ValidationException",
                        "The table does not have the specified index: " + index.indexName(), 400);
            }
            DynamoDbCapacityQuotas.requireWithinIndexQuota(index.indexName(), index.limits().provisioned(), null,
                    region);
        }
    }

    void applyTo(TableDefinition table, Consumer<String> homeKey) {
        apply(table, table.getReplicaTableClasses(), "", tableClass, ownClass(table), table::setTableClass);
        apply(table, table.getReplicaKmsKeys(), "", kmsMasterKeyId, null, homeKey);
        apply(table, table.getReplicaReadCapacity(), "", limits.provisioned(),
                table.getProvisionedThroughput().getReadCapacityUnits(),
                table.getProvisionedThroughput()::setReadCapacityUnits);
        apply(table, table.getReplicaOnDemandReadLimits(), "", limits.onDemand(),
                table.getOnDemandMaxReadRequestUnits(), table::setOnDemandMaxReadRequestUnits);
        for (IndexLimits index : indexes) {
            GlobalSecondaryIndex gsi = table.findGsi(index.indexName()).orElseThrow();
            String suffix = "/" + index.indexName();
            apply(table, table.getReplicaIndexReadCapacity(), suffix, index.limits().provisioned(),
                    gsi.getProvisionedThroughput().getReadCapacityUnits(),
                    gsi.getProvisionedThroughput()::setReadCapacityUnits);
            apply(table, table.getReplicaIndexOnDemandReadLimits(), suffix, index.limits().onDemand(),
                    gsi.getOnDemandMaxReadRequestUnits(), gsi::setOnDemandMaxReadRequestUnits);
        }
    }

    // A change of the home Region alone leaves the other replicas with the value they had.
    private <V> void apply(TableDefinition table, Map<String, V> overrides, String suffix, V value, V ownValue,
                           Consumer<V> setOwn) {
        if (value == null) {
            return;
        }
        if (!region.equals(table.getGlobalTableHomeRegion())) {
            overrides.put(region + suffix, value);
            return;
        }
        if (ownValue != null) {
            table.getReplicaRegions().forEach(other -> overrides.putIfAbsent(other + suffix, ownValue));
        }
        setOwn.accept(value);
    }

    /** Drops each override whose setting {@code update} changes for the whole table. */
    static List<Consumer<TableDefinition>> replacedBy(UpdateTableRequest update, TableDefinition table) {
        List<Consumer<TableDefinition>> replaced = new ArrayList<>();
        String tableClass = update.settings().tableClass();
        if (tableClass != null && !tableClass.equals(ownClass(table))) {
            replaced.add(stored -> stored.getReplicaTableClasses().clear());
        }
        if (changesRead(update.provisionedThroughput(), table.getProvisionedThroughput())) {
            replaced.add(stored -> stored.getReplicaReadCapacity().clear());
        }
        if (changesReadLimit(update.settings().onDemandThroughput(), table.getOnDemandMaxReadRequestUnits())) {
            replaced.add(stored -> stored.getReplicaOnDemandReadLimits().clear());
        }
        for (GsiThroughputUpdate index : update.gsiUpdates()) {
            GlobalSecondaryIndex gsi = table.findGsi(index.indexName()).orElse(null);
            if (gsi != null && changesRead(index.provisionedThroughput(), gsi.getProvisionedThroughput())) {
                replaced.add(stored -> forgetIndex(stored.getReplicaIndexReadCapacity(), index.indexName()));
            }
            if (gsi != null && changesReadLimit(index.onDemandThroughput(), gsi.getOnDemandMaxReadRequestUnits())) {
                replaced.add(stored -> forgetIndex(stored.getReplicaIndexOnDemandReadLimits(), index.indexName()));
            }
        }
        return replaced;
    }

    private static boolean changesRead(Throughput update, ProvisionedThroughput current) {
        return update != null && update.readCapacityUnits() != null
                && update.readCapacityUnits() != current.getReadCapacityUnits();
    }

    private static boolean changesReadLimit(OnDemandThroughput update, Integer current) {
        return update != null && update.maxReadRequestUnits() != null
                && !update.maxReadRequestUnits().equals(current);
    }

    static String ownClass(TableDefinition table) {
        return table.getTableClass() != null ? table.getTableClass() : "STANDARD";
    }

    static void forgetIndex(TableDefinition table, String indexName) {
        forgetIndex(table.getReplicaIndexReadCapacity(), indexName);
        forgetIndex(table.getReplicaIndexOnDemandReadLimits(), indexName);
    }

    private static void forgetIndex(Map<String, ?> overrides, String indexName) {
        overrides.keySet().removeIf(key -> key.endsWith("/" + indexName));
    }

    static void forgetReadCapacity(TableDefinition table) {
        table.getReplicaReadCapacity().clear();
        table.getReplicaIndexReadCapacity().clear();
    }

    static void forgetReplica(TableDefinition table, String region) {
        for (Map<String, ?> overrides : allOverrides(table)) {
            overrides.keySet().removeIf(key -> key.equals(region) || key.startsWith(region + "/"));
        }
    }

    static void forgetAll(TableDefinition table) {
        allOverrides(table).forEach(Map::clear);
    }

    private static List<Map<String, ?>> allOverrides(TableDefinition table) {
        return List.of(table.getReplicaTableClasses(), table.getReplicaKmsKeys(), table.getReplicaReadCapacity(),
                table.getReplicaOnDemandReadLimits(), table.getReplicaIndexReadCapacity(),
                table.getReplicaIndexOnDemandReadLimits());
    }

    static void describe(TableDefinition table, String region, ObjectNode replica) {
        String key = table.getReplicaKmsKeys().get(region);
        if (key != null) {
            replica.put("KMSMasterKeyId", key);
        }
        putLimits(replica, table.getReplicaReadCapacity().get(region),
                table.getReplicaOnDemandReadLimits().get(region));
        ArrayNode indexes = JsonNodeFactory.instance.arrayNode();
        for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
            String indexKey = region + "/" + gsi.getIndexName();
            ObjectNode index = JsonNodeFactory.instance.objectNode().put("IndexName", gsi.getIndexName());
            putLimits(index, table.getReplicaIndexReadCapacity().get(indexKey),
                    table.getReplicaIndexOnDemandReadLimits().get(indexKey));
            if (index.size() > 1) {
                indexes.add(index);
            }
        }
        if (!indexes.isEmpty()) {
            replica.set("GlobalSecondaryIndexes", indexes);
        }
        String tableClass = table.getReplicaTableClasses().get(region);
        if (tableClass != null) {
            replica.putObject("ReplicaTableClassSummary").put("TableClass", tableClass);
        }
    }

    private static void putLimits(ObjectNode owner, Long provisioned, Integer onDemand) {
        if (provisioned != null) {
            owner.putObject("ProvisionedThroughputOverride").put("ReadCapacityUnits", provisioned);
        }
        if (onDemand != null) {
            owner.putObject("OnDemandThroughputOverride").put("MaxReadRequestUnits", onDemand);
        }
    }
}
