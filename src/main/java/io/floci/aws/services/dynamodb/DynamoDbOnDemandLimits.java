package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.CreateTableRequest;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.GsiThroughputUpdate;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.OnDemandThroughput;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.UpdateTableRequest;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** The checks of the on-demand limits of a table and its global secondary indexes. */
final class DynamoDbOnDemandLimits {

    /** Removes a limit in UpdateTable. */
    private static final long NO_LIMIT = -1;

    private DynamoDbOnDemandLimits() {
    }

    static void requireInRange(CreateTableRequest request, String region) {
        requireInRange(request.settings().onDemandThroughput(), "table", "table", region);
        for (GlobalSecondaryIndex index : request.globalSecondaryIndexes()) {
            requireNewIndexInRange(index, region);
        }
    }

    /** The limits of an index in UpdateTable. DynamoDB ignores them beside a provisioned throughput. */
    static JsonNode ofIndex(JsonNode index) {
        return index.hasNonNull("ProvisionedThroughput") ? MissingNode.getInstance() : index.path("OnDemandThroughput");
    }

    static boolean anyIn(UpdateTableRequest request) {
        return request.settings().onDemandThroughput() != null
                || request.gsiUpdates().stream().anyMatch(update -> update.onDemandThroughput() != null)
                || request.gsiCreates().stream().anyMatch(index -> !isEmpty(limits(index)));
    }

    static void requireToFit(UpdateTableRequest request, TableDefinition table, String region) {
        OnDemandThroughput limits = request.settings().onDemandThroughput();
        if (isEmpty(limits)) {
            // AWS answers an empty table OnDemandThroughput with InternalFailure.
            throw new AwsException("InternalFailure", null, 500);
        }
        boolean provisioned = !"PAY_PER_REQUEST".equals(
                NativeDynamoDbTableService.billingModeAfter(request.settings().billingMode(), table));
        if (provisioned && limits != null) {
            throw DynamoDbUpdateTableChecks.limitOnProvisionedTable(firstMember(limits));
        }
        requireInRange(limits, "table", null, region);
        for (GsiThroughputUpdate update : request.gsiUpdates()) {
            OnDemandThroughput indexLimits = update.onDemandThroughput();
            if (provisioned && indexLimits != null && !isEmpty(indexLimits)) {
                throw DynamoDbUpdateTableChecks.limitOnProvisionedTable(firstMember(indexLimits), update.indexName());
            }
            requireInRange(indexLimits, "index : " + update.indexName(), null, region);
        }
        for (GlobalSecondaryIndex index : request.gsiCreates()) {
            requireNewIndexInRange(index, region);
        }
    }

    /** The limit after {@code requested}, which is null when the request does not name it. */
    static Long after(Long requested, Long current) {
        if (requested == null) {
            return current;
        }
        return requested == NO_LIMIT ? null : requested;
    }

    static void set(GlobalSecondaryIndex index, OnDemandThroughput limits) {
        if (limits != null) {
            index.setOnDemandMaxReadRequestUnits(limits.maxReadRequestUnits());
            index.setOnDemandMaxWriteRequestUnits(limits.maxWriteRequestUnits());
        }
    }

    static void forget(TableDefinition table) {
        table.setOnDemandMaxReadRequestUnits(null);
        table.setOnDemandMaxWriteRequestUnits(null);
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            set(index, new OnDemandThroughput(null, null));
        }
    }

    private static boolean isEmpty(OnDemandThroughput limits) {
        return limits != null && limits.maxReadRequestUnits() == null && limits.maxWriteRequestUnits() == null;
    }

    private static String firstMember(OnDemandThroughput limits) {
        return limits.maxReadRequestUnits() != null ? "MaxReadRequestUnits" : "MaxWriteRequestUnits";
    }

    private static OnDemandThroughput limits(GlobalSecondaryIndex index) {
        return new OnDemandThroughput(index.getOnDemandMaxReadRequestUnits(), index.getOnDemandMaxWriteRequestUnits());
    }

    // DynamoDB leaves out the space before the colon when it refuses a -1.
    private static void requireNewIndexInRange(GlobalSecondaryIndex index, String region) {
        requireInRange(limits(index), "index : " + index.getIndexName(), "index: " + index.getIndexName(), region);
    }

    /** @param withoutLimit what a refusal of a -1 names, or null where a -1 removes the limit */
    private static void requireInRange(OnDemandThroughput limits, String target, String withoutLimit, String region) {
        if (limits != null) {
            requireInRange("Read", limits.maxReadRequestUnits(), target, withoutLimit, region);
            requireInRange("Write", limits.maxWriteRequestUnits(), target, withoutLimit, region);
        }
    }

    private static void requireInRange(String kind, Long units, String target, String withoutLimit,
                                       String region) {
        if (units == null || (units == NO_LIMIT && withoutLimit == null)) {
            return;
        }
        String requested = "Requested Max" + kind + "RequestUnits for OnDemandThroughput for ";
        if (units < 1) {
            throw invalidParameter(requested + (units == NO_LIMIT ? withoutLimit : target)
                    + " is outside of valid range");
        }
        if (DynamoDbCapacityQuotas.TABLE_MAX_CAPACITY_UNITS < units) {
            throw new AwsException("LimitExceededException", "Subscriber limit exceeded: " + requested + target
                    + " exceeds TableMax" + kind + "CapacityUnits of the account in region " + region, 400);
        }
    }
}
