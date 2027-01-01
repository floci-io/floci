package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbKeyCounters.MinuteUnits;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.time.Clock;
import java.util.List;

/**
 * Decides what Contributor Insights counts for the partition keys of a table or global secondary index: the
 * ConsumedThroughputUnits of each key, and how often it was refused. Only tables and indexes with Contributor Insights
 * have a counter, so without one a request has nothing to count. In the mode THROTTLED_KEYS only refusals have one.
 */
final class DynamoDbKeyUsage {

    private final DynamoDbKeyCounters accessed;
    private final DynamoDbKeyCounters refused;

    DynamoDbKeyUsage(Clock clock) {
        this.accessed = new DynamoDbKeyCounters(clock);
        this.refused = new DynamoDbKeyCounters(clock);
    }

    /** Whether the accessed keys of any table or index are counted: the one check a request makes while none are. */
    boolean isOn() {
        return !accessed.isEmpty();
    }

    boolean counts(TableDefinition table) {
        return accessed.has(table, null) || table.getGlobalSecondaryIndexes().stream()
                .anyMatch(index -> accessed.has(table, index.getIndexName()));
    }

    void count(List<DynamoDbKeyCharge> charges) {
        charges.forEach(charge -> accessed.add(charge, charge.throughputUnits()));
    }

    /**
     * Counts a request that is answered with the throttling exception, or the unprocessed items of a batch. Each item
     * counts once for its key, whatever it costs, and also when only the key of another item is hot. A write counts for
     * the key of the table, never for that of an index: "Write throttling caused by insufficient write capacity for a
     * global secondary index is not measured". Where the DynamoDB Developer Guide says nothing, this is what AWS counted
     * on 2027-01-01.
     */
    void countRefused(List<DynamoDbKeyCharge> charges) {
        for (DynamoDbKeyCharge charge : charges) {
            if (!charge.write() || charge.indexName() == null) {
                refused.add(charge, 1);
            }
        }
    }

    /** The minutes that still have counts of accessed keys, the oldest first. */
    List<MinuteUnits> minutes(String arn) {
        return accessed.minutes(arn);
    }

    /** The same for refused keys. */
    List<MinuteUnits> refusedMinutes(String arn) {
        return refused.minutes(arn);
    }

    /** Starts or stops the counters of a table and its indexes as their settings say. A running one keeps its counts. */
    void follow(TableDefinition table) {
        follow(table, null, table.getContributorInsights());
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            follow(table, index.getIndexName(), index.getContributorInsights());
        }
    }

    private void follow(TableDefinition table, String indexName, ContributorInsights insights) {
        boolean enabled = insights != null && insights.isEnabled();
        startOrRemove(refused, table, indexName, enabled);
        startOrRemove(accessed, table, indexName,
                enabled && "ACCESSED_AND_THROTTLED_KEYS".equals(insights.getMode()));
    }

    private static void startOrRemove(DynamoDbKeyCounters counters, TableDefinition table, String indexName,
                                      boolean counted) {
        if (counted) {
            counters.start(table, indexName);
        } else {
            counters.remove(table, indexName);
        }
    }

    void forget(TableDefinition table) {
        forgetIndex(table, null);
        table.getGlobalSecondaryIndexes().forEach(index -> forgetIndex(table, index.getIndexName()));
    }

    void forgetIndex(TableDefinition table, String indexName) {
        accessed.remove(table, indexName);
        refused.remove(table, indexName);
    }

    void forgetAccount(String accountId) {
        accessed.removeAccount(accountId);
        refused.removeAccount(accountId);
    }

    void clear() {
        accessed.clear();
        refused.clear();
    }

    static String arn(TableDefinition table, String indexName) {
        return table.getTableArn() + (indexName == null ? "" : "/index/" + indexName);
    }
}
