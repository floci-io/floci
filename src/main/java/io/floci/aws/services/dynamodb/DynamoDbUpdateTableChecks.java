package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in an UpdateTable request before it looks the table up. */
final class DynamoDbUpdateTableChecks {

    static final String INDEX_CHANGE_DURING_IOPS_UPDATE =
            "You cannot create or delete index while updating table IOPS";

    private static final List<String> CHANGES = List.of("ProvisionedThroughput", "BillingMode", "StreamSpecification",
            "GlobalSecondaryIndexUpdates", "VectorIndexUpdates", "SSESpecification", "ReplicaUpdates",
            "DeletionProtectionEnabled", "OnDemandThroughput", "WarmThroughput", "TableClass",
            "GlobalTableSettingsReplicationMode", "DisassociationProtectionEnabled");

    private static final List<String> NO_CHANGE_NEXT_TO_CONSISTENCY =
            List.of("GlobalTableSettingsReplicationMode", "DisassociationProtectionEnabled");

    private static final List<OnlyOperation> ONLY_OPERATIONS = List.of(
            new OnlyOperation("SSESpecification", "Server-Side Encryption"),
            new OnlyOperation("TableClass", "TableClass"),
            new OnlyOperation("DeletionProtectionEnabled", "DeletionProtection"));

    private static final List<String> REPLICA_ACTIONS = List.of("Create", "Update", "Delete", "Disassociate");

    private static final List<String> REPLICA_INDEX_SETTINGS =
            List.of("ProvisionedThroughputOverride", "OnDemandThroughputOverride");

    private static final List<String> REPLICA_SETTINGS = List.of("KMSMasterKeyId", "ProvisionedThroughputOverride",
            "OnDemandThroughputOverride", "TableClassOverride");

    private static final List<String> INDEX_ACTIONS = List.of("Update", "Create", "Delete");

    private static final List<String> VECTOR_INDEX_ACTIONS = List.of("Create", "Delete");

    private DynamoDbUpdateTableChecks() {
    }

    private record OnlyOperation(String member, String label) {
    }

    // MultiRegionConsistency alone is no change, and DynamoDB then leaves it out of the list.
    static void requireAnyChange(JsonNode request) {
        boolean consistency = request.hasNonNull("MultiRegionConsistency");
        if (CHANGES.stream().filter(request::hasNonNull)
                .filter(member -> !consistency || !NO_CHANGE_NEXT_TO_CONSISTENCY.contains(member)).map(request::get)
                .allMatch(change -> change.isArray() && change.isEmpty())) {
            throw new AwsException("ValidationException", "At least one of ProvisionedThroughput, BillingMode, "
                    + "UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, "
                    + "MultiAccountReplicaReady, ReplicaTransitRoleArn, "
                    + (consistency ? "" : "MultiRegionConsistency, ")
                    + "DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required", 400);
        }
    }

    static void requireThroughputToFitBilling(JsonNode request) {
        requireToFitBilling(JsonNodes.asText(request.path("BillingMode"), null), request,
                "ProvisionedThroughput must be specified when BillingMode is PROVISIONED",
                " for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED",
                "ProvisionedThroughput cannot be specified when BillingMode is PAY_PER_REQUEST");
    }

    static void requireToFitBilling(String billingMode, JsonNode capacity, String throughputMissing,
            String limitRefused, String throughputRefused) {
        boolean throughput = capacity.hasNonNull("ProvisionedThroughput");
        String limit = onDemandLimit(capacity);
        if ("PROVISIONED".equals(billingMode) && !throughput) {
            throw invalidParameter(throughputMissing);
        }
        if ("PROVISIONED".equals(billingMode) && limit != null) {
            throw invalidParameter(limit + limitRefused);
        }
        if ("PAY_PER_REQUEST".equals(billingMode) && throughput) {
            throw invalidParameter(throughputRefused);
        }
    }

    static void requireDistinctIndexNames(JsonNode request) {
        Set<String> globalNames = distinctIndexNames(request.path("GlobalSecondaryIndexUpdates"), INDEX_ACTIONS,
                "global secondary");
        Set<String> names = distinctIndexNames(request.path("VectorIndexUpdates"), VECTOR_INDEX_ACTIONS, "vector");
        names.retainAll(globalNames);
        if (!names.isEmpty()) {
            throw invalidParameter("Duplicate IndexName found across different index updates in the same request. "
                    + "Index: " + names.iterator().next());
        }
    }

    private static Set<String> distinctIndexNames(JsonNode updates, List<String> actions, String kind) {
        Set<String> names = new HashSet<>();
        for (JsonNode update : updates) {
            for (String action : actions) {
                String name = JsonNodes.asText(update.path(action).path("IndexName"), null);
                if (name != null && !names.add(name)) {
                    throw invalidParameter("Only one " + kind + " index update per index is allowed "
                            + "simultaneously. Index: " + name);
                }
            }
        }
        return names;
    }

    static void requireOneActionPerIndex(JsonNode request) {
        JsonNode updates = request.path("GlobalSecondaryIndexUpdates");
        if (updates.isArray() && updates.isEmpty()) {
            throw invalidParameter("List of GlobalSecondaryIndexUpdates is empty");
        }
        for (JsonNode update : updates) {
            long actions = INDEX_ACTIONS.stream().filter(update::hasNonNull).count();
            if (actions == 0) {
                throw invalidParameter("One of GlobalSecondaryIndexUpdate.Update, GlobalSecondaryIndexUpdate.Create, "
                        + "GlobalSecondaryIndexUpdate.Delete must not be null");
            }
            if (actions > 1) {
                throw invalidParameter("Only one global secondary index action is allowed per "
                        + "GlobalSecondaryIndexUpdate object");
            }
        }
    }

    static void requireNewIndexToFitBilling(JsonNode request, JsonNode index) {
        requireIndexToFitBilling(request, index, "should not");
    }

    static void requireIndexUpdateToFitBilling(JsonNode request, JsonNode index) {
        // DynamoDB writes "cannot not" here.
        requireIndexToFitBilling(request, index, "cannot not");
        if (index.hasNonNull("WarmThroughput") && (request.hasNonNull("BillingMode")
                || index.hasNonNull("ProvisionedThroughput") || index.hasNonNull("OnDemandThroughput"))) {
            throw invalidParameter("WarmThroughput must be the only operation in the request for index: "
                    + JsonNodes.asText(index.path("IndexName")));
        }
    }

    private static void requireIndexToFitBilling(JsonNode request, JsonNode index, String refusal) {
        String name = JsonNodes.asText(index.path("IndexName"));
        requireToFitBilling(JsonNodes.asText(request.path("BillingMode"), null), index,
                "ProvisionedThroughput is not specified for index: " + name,
                " for OnDemandThroughput for index : " + name
                        + " cannot be specified when table BillingMode is PROVISIONED",
                "ProvisionedThroughput " + refusal + " be specified for index: " + name
                        + " when BillingMode is PAY_PER_REQUEST");
    }

    static void requireSeparateGlobalTableChange(JsonNode request) {
        boolean besideReplicas = hasChangeBeside(request, "ReplicaUpdates");
        if (request.hasNonNull("GlobalTableWitnessUpdates")) {
            if (besideReplicas) {
                throw invalidParameter("Requests that modify replicas or witnesses must not also modify other fields");
            }
            if (!"STRONG".equals(JsonNodes.asText(request.path("MultiRegionConsistency"), null))) {
                throw invalidParameter("MultiRegionConsistency must be set as STRONG when GlobalTableWitnessUpdates "
                        + "parameter is present.");
            }
        }
        if (besideReplicas && (request.hasNonNull("ReplicaUpdates") || request.hasNonNull("MultiRegionConsistency"))) {
            throw invalidParameter("Replica modification must be the only operation in the request");
        }
        requireOnlyChange(request, "DisassociationProtectionEnabled", "DisassociateProtectionEnabled");
        requireOnlyChange(request, "GlobalTableSettingsReplicationMode", "GlobalTableSettingsReplicationMode");
    }

    static void requireReplicaActionsToCombine(JsonNode request, String region, boolean unknownRegionsAllowed) {
        if (request.path("ReplicaUpdates").isEmpty()) {
            return;
        }
        Set<String> actions = new HashSet<>();
        List<String> regions = new ArrayList<>();
        boolean updateWithoutSetting = false;
        for (JsonNode update : request.get("ReplicaUpdates")) {
            for (String action : REPLICA_ACTIONS) {
                if (update.hasNonNull(action)) {
                    actions.add(action);
                    regions.add(JsonNodes.asText(update.get(action).path("RegionName"), null));
                }
            }
            updateWithoutSetting |= update.hasNonNull("Update") && !changesReplica(update.get("Update"));
        }
        boolean consistency = request.hasNonNull("MultiRegionConsistency");
        boolean create = actions.contains("Create");
        boolean disassociate = actions.contains("Disassociate");
        if (actions.isEmpty() || updateWithoutSetting || disassociate && consistency) {
            throw invalidReplicaUpdate("There are no actions specified in the Replica Update Action of the request.");
        }
        if (actions.size() > 1) {
            throw invalidReplicaUpdate(
                    "Update table operation with more than one type of replica actions not allowed.");
        }
        if (consistency && !create) {
            throw invalidReplicaUpdate(
                    "Only Replica Create actions are supported when MultiRegionConsistency parameter is provided.");
        }
        List<String> witnesses = new ArrayList<>();
        for (JsonNode update : request.path("GlobalTableWitnessUpdates")) {
            if (update.hasNonNull("Delete")) {
                throw invalidReplicaUpdate(
                        "Only Witness Create actions are supported when MultiRegionConsistency parameter is provided.");
            }
            if (update.hasNonNull("Create")) {
                witnesses.add(JsonNodes.asText(update.get("Create").path("RegionName")));
            }
        }
        if (new HashSet<>(regions).size() < regions.size()) {
            throw invalidReplicaUpdate("Cannot add, delete, or update duplicate regions through ReplicaUpdates.");
        }
        boolean strong = "STRONG".equals(JsonNodes.asText(request.path("MultiRegionConsistency"), null));
        if (strong) {
            requireStrongReplicaCount(regions, witnesses);
        } else if (create && regions.size() > 1) {
            throw invalidReplicaUpdate(
                    "Update table operation with more than one create or delete replica actions not allowed");
        }
        if ((create || actions.contains("Delete")) && regions.contains(region)) {
            throw invalidReplicaUpdate(DynamoDbService.LOCAL_REPLICA_UPDATE_ERROR);
        }
        regions.addAll(witnesses);
        if (unknownRegionsAllowed) {
            regions.removeIf(named -> !named.isBlank());
        }
        requireSupportedRegions(regions, region, strong);
        if (disassociate) {
            requireLocalDisassociation(request, region);
        }
    }

    private static boolean changesReplica(JsonNode update) {
        for (JsonNode index : update.path("GlobalSecondaryIndexes")) {
            if (REPLICA_INDEX_SETTINGS.stream().anyMatch(index::hasNonNull)) {
                return true;
            }
        }
        return REPLICA_SETTINGS.stream().anyMatch(update::hasNonNull);
    }

    private static void requireStrongReplicaCount(List<String> replicas, List<String> witnesses) {
        if (replicas.size() + witnesses.size() != 2 || replicas.isEmpty()) {
            throw invalidReplicaUpdate(
                    "Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.");
        }
        if (replicas.containsAll(witnesses) && !witnesses.isEmpty()) {
            throw invalidReplicaUpdate("Cannot target multiple regions with the same action");
        }
    }

    // DynamoDB lists the Regions in the order of a HashSet.
    private static void requireSupportedRegions(List<String> named, String region, boolean strong) {
        Set<String> supported = new HashSet<>(AwsRegions.advertised(AwsRegions.partitionFor(region)));
        Set<String> unsupported = new HashSet<>(named);
        unsupported.removeAll(supported);
        unsupported.remove(region);
        if (unsupported.isEmpty()) {
            return;
        }
        if (strong) {
            throw invalidReplicaUpdate("Unsupported Region(s) specified for global tables with "
                    + "MultiRegionConsistency set to STRONG: " + unsupported + ".");
        }
        throw invalidReplicaUpdate("Region " + unsupported.iterator().next() + " is not supported. The latest "
                + "version of global tables are only supported in the following regions: " + supported + ".");
    }

    static boolean disassociatesReplica(JsonNode request) {
        for (JsonNode update : request.path("ReplicaUpdates")) {
            if (update.hasNonNull("Disassociate")) {
                return true;
            }
        }
        return false;
    }

    private static void requireLocalDisassociation(JsonNode request, String region) {
        for (JsonNode update : request.get("ReplicaUpdates")) {
            JsonNode disassociate = update.path("Disassociate");
            if (disassociate.isObject()) {
                if (!region.equals(JsonNodes.asText(disassociate.get("RegionName")))) {
                    throw invalidReplicaUpdate("DisassociateReplicaAction can only disassociate the replica in the "
                            + "region receiving the request.");
                }
                if (!disassociate.hasNonNull("DisassociationMode")) {
                    throw invalidReplicaUpdate(
                            "DisassociationMode must be specified for a Disassociate replica update.");
                }
            }
        }
    }

    private static AwsException invalidReplicaUpdate(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static void requireOnlyChange(JsonNode request, String member, String label) {
        if (request.hasNonNull(member) && hasChangeBeside(request, member)) {
            throw invalidParameter(label + " modification must be the only operation in the request");
        }
    }

    private static boolean hasChangeBeside(JsonNode request, String member) {
        return CHANGES.stream().anyMatch(change -> !change.equals(member) && request.hasNonNull(change));
    }

    static void requireChangesToCombine(JsonNode request) {
        boolean throughput = request.hasNonNull("ProvisionedThroughput");
        boolean billingMode = request.hasNonNull("BillingMode");
        boolean stream = request.hasNonNull("StreamSpecification");
        boolean onDemand = setsOnDemandLimit(request);
        boolean warm = hasWarmThroughput(request);
        boolean indexOnDemand = false;
        boolean indexWarm = false;
        boolean newOrDeletedIndex = request.hasNonNull("VectorIndexUpdates");
        for (JsonNode update : request.path("GlobalSecondaryIndexUpdates")) {
            newOrDeletedIndex |= update.hasNonNull("Create") || update.hasNonNull("Delete");
            indexOnDemand |= setsOnDemandLimit(update.path("Update"));
            indexWarm |= hasWarmThroughput(update.path("Update"));
        }
        if (throughput && stream) {
            throw invalidParameter("You cannot modify stream status while updating table IOPS");
        }
        if (throughput && newOrDeletedIndex) {
            throw invalidParameter(INDEX_CHANGE_DURING_IOPS_UPDATE);
        }
        if (stream && newOrDeletedIndex) {
            throw invalidParameter("You cannot create or delete index while changing stream status");
        }
        boolean otherChange = throughput || billingMode || stream || onDemand || warm || newOrDeletedIndex
                || request.hasNonNull("GlobalSecondaryIndexUpdates");
        List<OnlyOperation> onlyOperations = ONLY_OPERATIONS.stream()
                .filter(operation -> request.hasNonNull(operation.member())).toList();
        if (onlyOperations.size() > 1 || (!onlyOperations.isEmpty() && otherChange)) {
            throw invalidParameter(onlyOperations.getFirst().label()
                    + " modification must be the only operation in the request");
        }
        if ((onDemand || indexOnDemand) && (throughput || stream || warm) || onDemand && indexWarm) {
            throw invalidParameter("OnDemandThroughput can only be combined with BillingMode in an "
                    + "UpdateTable request");
        }
        if ((warm || indexWarm) && (throughput || billingMode || stream)) {
            throw invalidParameter("WarmThroughput must be the only operation in the request");
        }
    }

    private static boolean hasWarmThroughput(JsonNode node) {
        JsonNode warm = node.path("WarmThroughput");
        return warm.hasNonNull("ReadUnitsPerSecond") || warm.hasNonNull("WriteUnitsPerSecond");
    }

    private static boolean setsOnDemandLimit(JsonNode node) {
        JsonNode onDemand = node.path("OnDemandThroughput");
        return onDemand.hasNonNull("MaxReadRequestUnits") || onDemand.hasNonNull("MaxWriteRequestUnits");
    }

    // DynamoDB names the write limit for an empty OnDemandThroughput.
    static String onDemandLimit(JsonNode node) {
        if (!node.hasNonNull("OnDemandThroughput")) {
            return null;
        }
        return node.get("OnDemandThroughput").hasNonNull("MaxReadRequestUnits")
                ? "MaxReadRequestUnits" : "MaxWriteRequestUnits";
    }
}
