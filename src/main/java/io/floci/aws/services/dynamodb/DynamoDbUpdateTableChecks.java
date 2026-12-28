package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** What DynamoDB refuses in an UpdateTable request before it looks the table up. */
final class DynamoDbUpdateTableChecks {

    static final String INDEX_CHANGE_DURING_IOPS_UPDATE =
            "You cannot create or delete index while updating table IOPS";

    private static final List<String> CHANGES = List.of("ProvisionedThroughput", "BillingMode", "StreamSpecification",
            "GlobalSecondaryIndexUpdates", "SSESpecification", "ReplicaUpdates", "MultiRegionConsistency",
            "DeletionProtectionEnabled", "OnDemandThroughput", "WarmThroughput", "TableClass", "VectorIndexUpdates",
            "GlobalTableWitnessUpdates", "GlobalTableSettingsReplicationMode");

    private static final List<OnlyOperation> ONLY_OPERATIONS = List.of(
            new OnlyOperation("SSESpecification", "Server-Side Encryption"),
            new OnlyOperation("TableClass", "TableClass"),
            new OnlyOperation("DeletionProtectionEnabled", "DeletionProtection"));

    private static final List<String> INDEX_ACTIONS = List.of("Update", "Create", "Delete");

    private DynamoDbUpdateTableChecks() {
    }

    private record OnlyOperation(String member, String label) {
    }

    static void requireAnyChange(JsonNode request) {
        if (CHANGES.stream().filter(request::hasNonNull).map(request::get)
                .allMatch(change -> change.isArray() && change.isEmpty())) {
            throw new AwsException("ValidationException", "At least one of ProvisionedThroughput, BillingMode, "
                    + "UpdateStreamEnabled, GlobalSecondaryIndexUpdates, SSESpecification, ReplicaUpdates, "
                    + "MultiAccountReplicaReady, ReplicaTransitRoleArn, MultiRegionConsistency, "
                    + "DeletionProtectionEnabled, OnDemandThroughput, WarmThroughput or TableClass is required", 400);
        }
    }

    static void requireThroughputToFitBilling(JsonNode request) {
        String billingMode = JsonNodes.asText(request.path("BillingMode"), null);
        boolean throughput = request.hasNonNull("ProvisionedThroughput");
        if ("PROVISIONED".equals(billingMode)) {
            if (!throughput) {
                throw invalidParameter("ProvisionedThroughput must be specified when BillingMode is PROVISIONED");
            }
            String limit = onDemandLimit(request);
            if (limit != null) {
                throw invalidParameter(limit
                        + " for OnDemandThroughput cannot be specified when the table BillingMode is PROVISIONED");
            }
        }
        if ("PAY_PER_REQUEST".equals(billingMode) && throughput) {
            throw invalidParameter("ProvisionedThroughput cannot be specified when BillingMode is PAY_PER_REQUEST");
        }
    }

    static void requireOneActionPerIndex(JsonNode request) {
        JsonNode updates = request.path("GlobalSecondaryIndexUpdates");
        if (updates.isArray() && updates.isEmpty()) {
            throw invalidParameter("List of GlobalSecondaryIndexUpdates is empty");
        }
        Set<String> names = new HashSet<>();
        for (JsonNode update : updates) {
            for (String action : INDEX_ACTIONS) {
                String name = JsonNodes.asText(update.path(action).path("IndexName"), null);
                if (name != null && !names.add(name)) {
                    throw invalidParameter("Only one global secondary index update per index is allowed "
                            + "simultaneously. Index: " + name);
                }
            }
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

    static void requireIndexToFitBilling(JsonNode request, String action, JsonNode index) {
        String billingMode = JsonNodes.asText(request.path("BillingMode"), null);
        String name = JsonNodes.asText(index.path("IndexName"));
        boolean throughput = index.hasNonNull("ProvisionedThroughput");
        if ("PROVISIONED".equals(billingMode)) {
            if (!throughput) {
                throw invalidParameter("ProvisionedThroughput is not specified for index: " + name);
            }
            String limit = onDemandLimit(index);
            if (limit != null) {
                throw invalidParameter(limit + " for OnDemandThroughput for index : " + name
                        + " cannot be specified when table BillingMode is PROVISIONED");
            }
        }
        if ("PAY_PER_REQUEST".equals(billingMode) && throughput) {
            // DynamoDB writes "cannot not" for an update.
            throw invalidParameter("ProvisionedThroughput " + ("Create".equals(action) ? "should not" : "cannot not")
                    + " be specified for index: " + name + " when BillingMode is PAY_PER_REQUEST");
        }
    }

    static void requireChangesToCombine(JsonNode request) {
        boolean throughput = request.hasNonNull("ProvisionedThroughput");
        boolean stream = request.hasNonNull("StreamSpecification");
        boolean onDemand = onDemandLimit(request) != null;
        boolean indexOnDemand = false;
        boolean newOrDeletedIndex = false;
        for (JsonNode update : request.path("GlobalSecondaryIndexUpdates")) {
            newOrDeletedIndex |= update.hasNonNull("Create") || update.hasNonNull("Delete");
            indexOnDemand |= onDemandLimit(update.path("Update")) != null;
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
        boolean otherChange = throughput || stream || onDemand || request.hasNonNull("BillingMode")
                || request.hasNonNull("GlobalSecondaryIndexUpdates");
        List<OnlyOperation> onlyOperations = ONLY_OPERATIONS.stream()
                .filter(operation -> request.hasNonNull(operation.member())).toList();
        if (onlyOperations.size() > 1 || (!onlyOperations.isEmpty() && otherChange)) {
            throw invalidParameter(onlyOperations.getFirst().label()
                    + " modification must be the only operation in the request");
        }
        if ((onDemand || indexOnDemand) && (throughput || stream)) {
            throw invalidParameter("OnDemandThroughput can only be combined with BillingMode in an "
                    + "UpdateTable request");
        }
    }

    private static String onDemandLimit(JsonNode node) {
        JsonNode onDemand = node.path("OnDemandThroughput");
        if (onDemand.hasNonNull("MaxReadRequestUnits")) {
            return "MaxReadRequestUnits";
        }
        return onDemand.hasNonNull("MaxWriteRequestUnits") ? "MaxWriteRequestUnits" : null;
    }
}
