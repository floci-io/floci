package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbKeyCounters.MinuteUnits;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.time.Clock;
import java.util.List;

/**
 * Decides what Contributor Insights counts for the partition keys of a table or global secondary index: the
 * ConsumedThroughputUnits of each key. Only tables and indexes whose Contributor Insights tracks accessed keys have a
 * counter, so without one a request has nothing to count.
 */
final class DynamoDbKeyUsage {

    private final DynamoDbKeyCounters accessed;

    DynamoDbKeyUsage(Clock clock) {
        this.accessed = new DynamoDbKeyCounters(clock);
    }

    /** Whether any table or index is counted: the one check a request makes while nothing is. */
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

    /** The minutes that still have counts, the oldest first. */
    List<MinuteUnits> minutes(String arn) {
        return accessed.minutes(arn);
    }

    /** Starts or stops the counters of a table and its indexes as their settings say. A running one keeps its counts. */
    void follow(TableDefinition table) {
        follow(table, null, table.getContributorInsights());
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            follow(table, index.getIndexName(), index.getContributorInsights());
        }
    }

    private void follow(TableDefinition table, String indexName, ContributorInsights insights) {
        if (insights != null && insights.isEnabled() && "ACCESSED_AND_THROTTLED_KEYS".equals(insights.getMode())) {
            accessed.start(table, indexName);
        } else {
            accessed.remove(table, indexName);
        }
    }

    void forget(TableDefinition table) {
        forgetIndex(table, null);
        table.getGlobalSecondaryIndexes().forEach(index -> forgetIndex(table, index.getIndexName()));
    }

    void forgetIndex(TableDefinition table, String indexName) {
        accessed.remove(table, indexName);
    }

    void forgetAccount(String accountId) {
        accessed.removeAccount(accountId);
    }

    void clear() {
        accessed.clear();
    }

    static String arn(TableDefinition table, String indexName) {
        return table.getTableArn() + (indexName == null ? "" : "/index/" + indexName);
    }
}
