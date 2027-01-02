package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in an UpdateTable request. */
final class DynamoDbUpdateTableChecks {

    static final String INDEX_CHANGE_DURING_IOPS_UPDATE =
            "You cannot create or delete index while updating table IOPS";

    private static final List<String> CHANGES = List.of("ProvisionedThroughput", "BillingMode", "StreamSpecification",
            "GlobalSecondaryIndexUpdates", "VectorIndexUpdates", "SSESpecification", "ReplicaUpdates",
            "DeletionProtectionEnabled", "OnDemandThroughput", "WarmThroughput", "TableClass",
            "GlobalTableSettingsReplicationMode", "DisassociationProtectionEnabled");

    private static final List<String> NO_CHANGE_NEXT_TO_CONSISTENCY =
            List.of("GlobalTableSettingsReplicationMode", "DisassociationProtectionEnabled");

    private static final String LIMIT_ON_PROVISIONED_TABLE =
            " for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED";

    private static final List<OnlyOperation> ONLY_OPERATIONS = List.of(
            new OnlyOperation("SSESpecification", "Server-Side Encryption"),
            new OnlyOperation("TableClass", "TableClass"),
            new OnlyOperation("DeletionProtectionEnabled", "DeletionProtection"));

    private static final List<String> REPLICA_ACTIONS = List.of("Create", "Update", "Delete", "Disassociate");

    // https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/global-tables-mrsc.html
    private static final Set<String> STRONG_REGIONS = Set.of(
            "us-east-1", "us-east-2", "us-west-2", // partition-literal: DynamoDB strong consistency region
            "ca-central-1", // partition-literal: DynamoDB strong consistency region
            "eu-west-1", "eu-west-2", "eu-west-3", // partition-literal: DynamoDB strong consistency region
            "eu-central-1", "eu-north-1", "eu-south-2", // partition-literal: DynamoDB strong consistency region
            "ap-northeast-1", "ap-northeast-2", "ap-northeast-3", // partition-literal: DynamoDB strong consistency region
            "ap-south-1", "ap-southeast-1"); // partition-literal: DynamoDB strong consistency region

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
                LIMIT_ON_PROVISIONED_TABLE,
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
                indexLimitOnProvisionedTable(name),
                "ProvisionedThroughput " + refusal + " be specified for index: " + name
                        + " when BillingMode is PAY_PER_REQUEST");
    }

    private static String indexLimitOnProvisionedTable(String indexName) {
        return " for OnDemandThroughput for index : " + indexName
                + " cannot be specified when table BillingMode is PROVISIONED";
    }

    static AwsException readLimitOnProvisionedTable() {
        return invalidParameter("MaxReadRequestUnits" + LIMIT_ON_PROVISIONED_TABLE);
    }

    static AwsException readLimitOnProvisionedTable(String indexName) {
        return invalidParameter("MaxReadRequestUnits" + indexLimitOnProvisionedTable(indexName));
    }

    static AwsException indexThroughputOnDemand(String indexName) {
        return invalidParameter("The only Updates for index: " + indexName + " when TableThroughputMode is "
                + "PAY_PER_REQUEST can be to OnDemandThroughput, WarmThroughput");
    }

    // The guide words the rule so, but AWS does not document the message:
    // https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html#globaltables-kms
    static AwsException replicaKeyOfAnotherType() {
        return invalidReplicaUpdate("All replicas in a global table must be configured with the same type of KMS key "
                + "(AWS owned key, AWS managed key, or Customer managed key).");
    }

    static void requireSeparateGlobalTableChange(JsonNode request, boolean hasWitness) {
        boolean besideReplicas = hasChangeBeside(request, "ReplicaUpdates");
        if (request.hasNonNull("GlobalTableWitnessUpdates")) {
            if (besideReplicas) {
                throw invalidParameter("Requests that modify replicas or witnesses must not also modify other fields");
            }
            if (!isStrong(request) && !(hasWitness && removesWitness(request))) {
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

    static boolean isStrong(JsonNode request) {
        return "STRONG".equals(JsonNodes.asText(request.path("MultiRegionConsistency"), null));
    }

    private static boolean removesWitness(JsonNode request) {
        return !request.hasNonNull("MultiRegionConsistency") && witnessRegion(request, "Delete") != null
                && witnessRegion(request, "Create") == null;
    }

    /** The Region of the witness that the request creates or deletes, or null. */
    static String witnessRegion(JsonNode request, String action) {
        return JsonNodes.asText(request.path("GlobalTableWitnessUpdates").path(0).path(action).path("RegionName"),
                null);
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
        if (actions.isEmpty() || updateWithoutSetting) {
            throw noReplicaAction();
        }
        if (actions.size() > 1) {
            throw invalidReplicaUpdate(
                    "Update table operation with more than one type of replica actions not allowed.");
        }
        if (new HashSet<>(regions).size() < regions.size()) {
            throw invalidReplicaUpdate("Cannot add, delete, or update duplicate regions through ReplicaUpdates.");
        }
        List<String> witnesses = Stream.ofNullable(witnessRegion(request, "Create")).toList();
        boolean deletesWitness = witnessRegion(request, "Delete") != null;
        if (deletesWitness && !witnesses.isEmpty()) {
            throw invalidReplicaUpdate(
                    "Update table operation with more than one type of witness actions not allowed.");
        }
        if (disassociate && consistency) {
            throw noReplicaAction();
        }
        if (consistency && !create) {
            throw invalidReplicaUpdate(
                    "Only Replica Create actions are supported when MultiRegionConsistency parameter is provided.");
        }
        if (consistency && deletesWitness) {
            throw invalidReplicaUpdate(
                    "Only Witness Create actions are supported when MultiRegionConsistency parameter is provided.");
        }
        if (isStrong(request)) {
            requireStrongGroup(regions, witnesses, region, unknownRegionsAllowed);
            return;
        }
        if (create && regions.size() > 1) {
            throw invalidReplicaUpdate(
                    "Update table operation with more than one create or delete replica actions not allowed");
        }
        if (create || actions.contains("Delete")) {
            requireOtherRegions(regions, region);
        }
        regions.addAll(witnesses);
        if (unknownRegionsAllowed) {
            regions.removeIf(named -> !named.isBlank());
        }
        requireSupportedRegions(regions, region);
        if (disassociate) {
            requireLocalDisassociation(request, region);
        }
    }

    /** The replicas and witnesses that make the table of {@code region} a strongly consistent global table. */
    static void requireStrongGroup(List<String> replicas, List<String> witnesses, String region,
                                   boolean unknownRegionsAllowed) {
        requireStrongReplicaCount(replicas, witnesses);
        requireOtherRegions(replicas, region);
        Set<String> unsupported = new HashSet<>(replicas);
        unsupported.addAll(witnesses);
        unsupported.add(region);
        unsupported.removeAll(STRONG_REGIONS);
        if (unknownRegionsAllowed) {
            unsupported.removeIf(named -> !named.isBlank() && !AwsRegions.isRegionId(named));
        }
        if (!unsupported.isEmpty()) {
            throw invalidReplicaUpdate("Unsupported Region(s) specified for global tables with "
                    + "MultiRegionConsistency set to STRONG: " + unsupported + ".");
        }
    }

    private static void requireOtherRegions(List<String> replicas, String region) {
        if (replicas.contains(region)) {
            throw invalidReplicaUpdate(DynamoDbService.LOCAL_REPLICA_UPDATE_ERROR);
        }
    }

    private static AwsException noReplicaAction() {
        return invalidReplicaUpdate("There are no actions specified in the Replica Update Action of the request.");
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
            throw unsupportedStrongReplicaCount();
        }
        if (replicas.containsAll(witnesses) && !witnesses.isEmpty()) {
            throw invalidReplicaUpdate("Cannot target multiple regions with the same action");
        }
    }

    static AwsException unsupportedStrongReplicaCount() {
        return invalidReplicaUpdate(
                "Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.");
    }

    static void requireStrongConsistencyToFit(TableDefinition table, String region, String witnessRegion) {
        if (table.getGlobalTableHomeRegion() != null || region.equals(witnessRegion)) {
            throw unsupportedStrongReplicaCount();
        }
        if (!table.getLocalSecondaryIndexes().isEmpty()) {
            throw unsupportedWithStrongConsistency("local secondary indexes");
        }
        if (table.isTtlEnabled()) {
            throw unsupportedWithStrongConsistency("TimeToLive");
        }
    }

    // AWS documents these limits but not their messages.
    static AwsException unsupportedWithStrongConsistency(String feature) {
        return invalidReplicaUpdate("Unsupported " + feature
                + " for global tables with MultiRegionConsistency set to STRONG.");
    }

    // DynamoDB lists the Regions in the order of a HashSet.
    private static void requireSupportedRegions(List<String> named, String region) {
        Set<String> unsupported = new HashSet<>(named);
        Set<String> supported = new HashSet<>(AwsRegions.advertised(AwsRegions.partitionFor(region)));
        unsupported.removeAll(supported);
        unsupported.remove(region);
        if (unsupported.isEmpty()) {
            return;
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
