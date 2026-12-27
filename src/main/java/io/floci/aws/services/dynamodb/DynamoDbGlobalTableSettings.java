package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DescribeGlobalTableSettings and UpdateGlobalTableSettings, the per replica settings of a version 2017.11.29
 * global table. Every replica is served from the one table, so the home region's read capacity and table class are
 * the table's own, another replica's are kept with the table, and write capacity and billing mode are shared by
 * all. Auto scaling settings are the replica's Application Auto Scaling targets and policies.
 */
final class DynamoDbGlobalTableSettings {

    private static final String PAY_PER_REQUEST = "PAY_PER_REQUEST";

    private final DynamoDbReplicaAutoScalingService autoScaling;
    private final ObjectMapper objectMapper;

    DynamoDbGlobalTableSettings(DynamoDbReplicaAutoScalingService autoScaling, ObjectMapper objectMapper) {
        this.autoScaling = autoScaling;
        this.objectMapper = objectMapper;
    }

    ObjectNode describe(String globalTableName, TableDefinition table) {
        boolean onDemand = PAY_PER_REQUEST.equals(table.getBillingMode());
        String tableResource = "table/" + table.getTableName();
        ObjectNode response = objectMapper.createObjectNode();
        response.put("GlobalTableName", globalTableName);
        ArrayNode replicas = response.putArray("ReplicaSettings");
        for (String region : replicaRegions(table)) {
            boolean home = region.equals(table.getGlobalTableHomeRegion());
            ObjectNode replica = replicas.addObject();
            replica.put("RegionName", region);
            replica.put("ReplicaStatus", "ACTIVE");
            replica.putObject("ReplicaBillingModeSummary")
                    .put("BillingMode", onDemand ? PAY_PER_REQUEST : "PROVISIONED");
            ProvisionedThroughput throughput = table.getProvisionedThroughput();
            long read = home ? throughput.getReadCapacityUnits()
                    : table.getReplicaReadCapacity().getOrDefault(region, throughput.getReadCapacityUnits());
            replica.put("ReplicaProvisionedReadCapacityUnits", onDemand ? 0 : read);
            putAutoScaling(replica, "ReplicaProvisionedReadCapacityAutoScalingSettings", tableResource,
                    DynamoDbReplicaAutoScalingService.TABLE_READ, region);
            replica.put("ReplicaProvisionedWriteCapacityUnits", onDemand ? 0 : throughput.getWriteCapacityUnits());
            putAutoScaling(replica, "ReplicaProvisionedWriteCapacityAutoScalingSettings", tableResource,
                    DynamoDbReplicaAutoScalingService.TABLE_WRITE, region);
            ArrayNode indexes = replica.putArray("ReplicaGlobalSecondaryIndexSettings");
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                String indexResource = tableResource + "/index/" + gsi.getIndexName();
                ObjectNode index = indexes.addObject();
                index.put("IndexName", gsi.getIndexName());
                index.put("IndexStatus", gsi.getIndexStatus() != null ? gsi.getIndexStatus() : "ACTIVE");
                long indexRead = gsi.getProvisionedThroughput().getReadCapacityUnits();
                if (!home) {
                    indexRead = table.getReplicaIndexReadCapacity()
                            .getOrDefault(region + "/" + gsi.getIndexName(), indexRead);
                }
                index.put("ProvisionedReadCapacityUnits", onDemand ? 0 : indexRead);
                putAutoScaling(index, "ProvisionedReadCapacityAutoScalingSettings", indexResource,
                        DynamoDbReplicaAutoScalingService.INDEX_READ, region);
                index.put("ProvisionedWriteCapacityUnits",
                        onDemand ? 0 : gsi.getProvisionedThroughput().getWriteCapacityUnits());
                putAutoScaling(index, "ProvisionedWriteCapacityAutoScalingSettings", indexResource,
                        DynamoDbReplicaAutoScalingService.INDEX_WRITE, region);
            }
            String tableClass = table.getTableClass() != null ? table.getTableClass() : "STANDARD";
            replica.putObject("ReplicaTableClassSummary").put("TableClass",
                    home ? tableClass : table.getReplicaTableClasses().getOrDefault(region, tableClass));
        }
        return response;
    }

    /** Refuses a replica or index the global table does not have, and settings a replica could not be given. */
    void validate(JsonNode request, TableDefinition table) {
        requireValidAutoScalingSettings(request);
        DynamoDbService.requireNotCreatingOrDeleting(table);
        boolean onDemand = PAY_PER_REQUEST.equals(billingModeAfter(request, table));
        requireUsableCapacity(request.path("GlobalTableProvisionedWriteCapacityUnits"),
                "globalTableProvisionedWriteCapacityUnits", onDemand);
        for (JsonNode index : request.path("GlobalTableGlobalSecondaryIndexSettingsUpdate")) {
            requireIndex(table, index);
            requireUsableCapacity(index.path("ProvisionedWriteCapacityUnits"), "provisionedWriteCapacityUnits",
                    onDemand);
        }
        List<String> regions = replicaRegions(table);
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            String region = JsonNodes.asText(replica.path("RegionName"), null);
            if (region == null || !regions.contains(region)) {
                throw new AwsException("ReplicaNotFoundException", "Replica not found in region " + region + ".", 400);
            }
            JsonNode read = replica.path("ReplicaProvisionedReadCapacityUnits");
            requireUsableCapacity(read, "replicaProvisionedReadCapacityUnits", onDemand);
            if (read.isNumber()) {
                DynamoDbCapacityQuotas.requireWithinTableQuota(read.asLong(), null, region);
            }
            NativeDynamoDbJsonHandler.requireKnownTableClass(
                    JsonNodes.asText(replica.path("ReplicaTableClass"), null));
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexSettingsUpdate")) {
                requireIndex(table, index);
                JsonNode indexRead = index.path("ProvisionedReadCapacityUnits");
                requireUsableCapacity(indexRead, "provisionedReadCapacityUnits", onDemand);
                if (indexRead.isNumber()) {
                    DynamoDbCapacityQuotas.requireWithinIndexQuota(JsonNodes.asText(index.path("IndexName")),
                            indexRead.asLong(), null, region);
                }
            }
        }
        if (!onDemand && PAY_PER_REQUEST.equals(table.getBillingMode())) {
            requireCapacityToProvision(request, table);
        }
    }

    /**
     * Before the home region's settings change, gives every other replica without settings of its own the values it
     * shows now, so that the change stays in the home region.
     */
    void seedReplicaValues(JsonNode request, TableDefinition table) {
        boolean changesHome = false;
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            changesHome |= JsonNodes.asText(replica.path("RegionName"), "").equals(table.getGlobalTableHomeRegion());
        }
        if (!changesHome) {
            return;
        }
        long read = table.getProvisionedThroughput().getReadCapacityUnits();
        String tableClass = table.getTableClass() != null ? table.getTableClass() : "STANDARD";
        for (String region : replicaRegions(table)) {
            if (region.equals(table.getGlobalTableHomeRegion())) {
                continue;
            }
            table.getReplicaTableClasses().putIfAbsent(region, tableClass);
            if (read > 0) {
                table.getReplicaReadCapacity().putIfAbsent(region, read);
            }
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                long indexRead = gsi.getProvisionedThroughput().getReadCapacityUnits();
                if (indexRead > 0) {
                    table.getReplicaIndexReadCapacity().putIfAbsent(region + "/" + gsi.getIndexName(), indexRead);
                }
            }
        }
    }

    /** The request's auto scaling changes as UpdateTableReplicaAutoScaling takes them, or null if it has none. */
    ObjectNode autoScalingUpdate(JsonNode request, TableDefinition table) {
        ObjectNode update = objectMapper.createObjectNode().put("TableName", table.getTableName());
        copy(request, "GlobalTableProvisionedWriteCapacityAutoScalingSettingsUpdate",
                update, "ProvisionedWriteCapacityAutoScalingUpdate");
        ArrayNode indexes = objectMapper.createArrayNode();
        for (JsonNode index : request.path("GlobalTableGlobalSecondaryIndexSettingsUpdate")) {
            ObjectNode node = objectMapper.createObjectNode();
            node.set("IndexName", index.path("IndexName"));
            if (copy(index, "ProvisionedWriteCapacityAutoScalingSettingsUpdate",
                    node, "ProvisionedWriteCapacityAutoScalingUpdate")) {
                indexes.add(node);
            }
        }
        if (!indexes.isEmpty()) {
            update.set("GlobalSecondaryIndexUpdates", indexes);
        }
        ArrayNode replicas = objectMapper.createArrayNode();
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            ObjectNode node = objectMapper.createObjectNode();
            node.set("RegionName", replica.path("RegionName"));
            boolean changed = copy(replica, "ReplicaProvisionedReadCapacityAutoScalingSettingsUpdate",
                    node, "ReplicaProvisionedReadCapacityAutoScalingUpdate");
            ArrayNode replicaIndexes = objectMapper.createArrayNode();
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexSettingsUpdate")) {
                ObjectNode indexNode = objectMapper.createObjectNode();
                indexNode.set("IndexName", index.path("IndexName"));
                if (copy(index, "ProvisionedReadCapacityAutoScalingSettingsUpdate",
                        indexNode, "ProvisionedReadCapacityAutoScalingUpdate")) {
                    replicaIndexes.add(indexNode);
                }
            }
            if (!replicaIndexes.isEmpty()) {
                node.set("ReplicaGlobalSecondaryIndexUpdates", replicaIndexes);
                changed = true;
            }
            if (changed) {
                replicas.add(node);
            }
        }
        if (!replicas.isEmpty()) {
            update.set("ReplicaUpdates", replicas);
        }
        return update.size() > 1 ? update : null;
    }

    /** The UpdateTable request for what the table itself holds, or null if the update changes none of it. */
    ObjectNode tableUpdate(JsonNode request, TableDefinition table) {
        ObjectNode update = objectMapper.createObjectNode().put("TableName", table.getTableName());
        copy(request, "GlobalTableBillingMode", update, "BillingMode");
        JsonNode write = request.path("GlobalTableProvisionedWriteCapacityUnits");
        JsonNode read = MissingNode.getInstance();
        Map<String, JsonNode> indexWrites = new LinkedHashMap<>();
        Map<String, JsonNode> indexReads = new LinkedHashMap<>();
        for (JsonNode index : request.path("GlobalTableGlobalSecondaryIndexSettingsUpdate")) {
            if (index.path("ProvisionedWriteCapacityUnits").isNumber()) {
                indexWrites.put(JsonNodes.asText(index.path("IndexName")), index.path("ProvisionedWriteCapacityUnits"));
            }
        }
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            if (!JsonNodes.asText(replica.path("RegionName"), "").equals(table.getGlobalTableHomeRegion())) {
                continue;
            }
            read = replica.path("ReplicaProvisionedReadCapacityUnits");
            copy(replica, "ReplicaTableClass", update, "TableClass");
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexSettingsUpdate")) {
                if (index.path("ProvisionedReadCapacityUnits").isNumber()) {
                    indexReads.put(JsonNodes.asText(index.path("IndexName")),
                            index.path("ProvisionedReadCapacityUnits"));
                }
            }
        }
        if (write.isNumber() || read.isNumber()) {
            putThroughput(update, table.getProvisionedThroughput(), read, write);
        }
        ArrayNode indexUpdates = objectMapper.createArrayNode();
        for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
            JsonNode indexRead = indexReads.getOrDefault(gsi.getIndexName(), MissingNode.getInstance());
            JsonNode indexWrite = indexWrites.getOrDefault(gsi.getIndexName(), MissingNode.getInstance());
            if (indexRead.isNumber() || indexWrite.isNumber()) {
                ObjectNode node = indexUpdates.addObject().putObject("Update").put("IndexName", gsi.getIndexName());
                putThroughput(node, gsi.getProvisionedThroughput(), indexRead, indexWrite);
            }
        }
        if (!indexUpdates.isEmpty()) {
            update.set("GlobalSecondaryIndexUpdates", indexUpdates);
        }
        return update.size() > 1 ? update : null;
    }

    void keepReplicaValues(JsonNode request, TableDefinition table) {
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            String region = JsonNodes.asText(replica.path("RegionName"));
            if (region.equals(table.getGlobalTableHomeRegion())) {
                continue;
            }
            JsonNode read = replica.path("ReplicaProvisionedReadCapacityUnits");
            if (read.isNumber()) {
                table.getReplicaReadCapacity().put(region, read.asLong());
            }
            JsonNode tableClass = replica.path("ReplicaTableClass");
            if (tableClass.isString()) {
                table.getReplicaTableClasses().put(region, tableClass.asString());
            }
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexSettingsUpdate")) {
                JsonNode indexRead = index.path("ProvisionedReadCapacityUnits");
                if (indexRead.isNumber()) {
                    table.getReplicaIndexReadCapacity()
                            .put(region + "/" + JsonNodes.asText(index.path("IndexName")), indexRead.asLong());
                }
            }
        }
    }

    private void putAutoScaling(ObjectNode parent, String member, String resourceId, String dimension,
                                String region) {
        autoScaling.putSettings(parent, member, resourceId, dimension, region);
        if (!parent.has(member)) {
            parent.putObject(member).put("AutoScalingDisabled", true);
        }
    }

    private static List<String> replicaRegions(TableDefinition table) {
        return DynamoDbReplicaAutoScalingService.replicaRegions(table, table.getGlobalTableHomeRegion());
    }

    private static String billingModeAfter(JsonNode request, TableDefinition table) {
        return JsonNodes.asText(request.path("GlobalTableBillingMode"), table.getBillingMode());
    }

    private static void requireIndex(TableDefinition table, JsonNode update) {
        String name = JsonNodes.asText(update.path("IndexName"), null);
        if (name == null || table.findGsi(name).isEmpty()) {
            throw new AwsException("IndexNotFoundException", "Index not found: " + name, 400);
        }
    }

    private static void requireUsableCapacity(JsonNode units, String path, boolean onDemand) {
        if (units.isMissingNode() || units.isNull()) {
            return;
        }
        if (!units.isNumber()) {
            throw new AwsException("SerializationException", path + " must be a number", 400);
        }
        if (onDemand) {
            throw new AwsException("ValidationException",
                    "Provisioned capacity cannot be specified when BillingMode is PAY_PER_REQUEST", 400);
        }
        if (units.asLong() < 1) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.valueTooSmall(path, units.asString(), 1));
        }
    }

    /** The model constraints on each AutoScalingSettingsUpdate, reported under this operation's member names. */
    private static void requireValidAutoScalingSettings(JsonNode request) {
        List<String> violations = new ArrayList<>();
        DynamoDbReplicaAutoScalingService.settingsViolations(
                request.path("GlobalTableProvisionedWriteCapacityAutoScalingSettingsUpdate"),
                "globalTableProvisionedWriteCapacityAutoScalingSettingsUpdate", violations);
        int position = 0;
        for (JsonNode index : request.path("GlobalTableGlobalSecondaryIndexSettingsUpdate")) {
            DynamoDbReplicaAutoScalingService.settingsViolations(
                    index.path("ProvisionedWriteCapacityAutoScalingSettingsUpdate"),
                    "globalTableGlobalSecondaryIndexSettingsUpdate." + ++position
                            + ".member.provisionedWriteCapacityAutoScalingSettingsUpdate", violations);
        }
        position = 0;
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            String path = "replicaSettingsUpdate." + ++position + ".member";
            DynamoDbReplicaAutoScalingService.settingsViolations(
                    replica.path("ReplicaProvisionedReadCapacityAutoScalingSettingsUpdate"),
                    path + ".replicaProvisionedReadCapacityAutoScalingSettingsUpdate", violations);
            int indexPosition = 0;
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexSettingsUpdate")) {
                DynamoDbReplicaAutoScalingService.settingsViolations(
                        index.path("ProvisionedReadCapacityAutoScalingSettingsUpdate"),
                        path + ".replicaGlobalSecondaryIndexSettingsUpdate." + ++indexPosition
                                + ".member.provisionedReadCapacityAutoScalingSettingsUpdate", violations);
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /**
     * An on-demand table holds no capacity to fall back on, so provisioning it takes a write and a home read,
     * for the table and for each of its indexes.
     */
    private static void requireCapacityToProvision(JsonNode request, TableDefinition table) {
        boolean homeRead = false;
        Set<String> indexReads = new HashSet<>();
        for (JsonNode replica : request.path("ReplicaSettingsUpdate")) {
            if (!JsonNodes.asText(replica.path("RegionName"), "").equals(table.getGlobalTableHomeRegion())) {
                continue;
            }
            homeRead |= replica.path("ReplicaProvisionedReadCapacityUnits").isNumber();
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexSettingsUpdate")) {
                if (index.path("ProvisionedReadCapacityUnits").isNumber()) {
                    indexReads.add(JsonNodes.asText(index.path("IndexName")));
                }
            }
        }
        if (!homeRead || !request.path("GlobalTableProvisionedWriteCapacityUnits").isNumber()) {
            throw new AwsException("ValidationException",
                    "ProvisionedThroughput must be specified when BillingMode is PROVISIONED", 400);
        }
        Set<String> indexWrites = new HashSet<>();
        for (JsonNode index : request.path("GlobalTableGlobalSecondaryIndexSettingsUpdate")) {
            if (index.path("ProvisionedWriteCapacityUnits").isNumber()) {
                indexWrites.add(JsonNodes.asText(index.path("IndexName")));
            }
        }
        for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
            if (!indexReads.contains(gsi.getIndexName()) || !indexWrites.contains(gsi.getIndexName())) {
                throw new AwsException("ValidationException",
                        "ProvisionedThroughput must be specified for index: " + gsi.getIndexName(), 400);
            }
        }
    }

    private static void putThroughput(ObjectNode parent, ProvisionedThroughput current, JsonNode read,
                                      JsonNode write) {
        parent.putObject("ProvisionedThroughput")
                .put("ReadCapacityUnits", read.isNumber() ? read.asLong() : current.getReadCapacityUnits())
                .put("WriteCapacityUnits", write.isNumber() ? write.asLong() : current.getWriteCapacityUnits());
    }

    private static boolean copy(JsonNode from, String member, ObjectNode to, String as) {
        JsonNode value = from.path(member);
        if (value.isMissingNode() || value.isNull()) {
            return false;
        }
        to.set(as, value);
        return true;
    }
}
