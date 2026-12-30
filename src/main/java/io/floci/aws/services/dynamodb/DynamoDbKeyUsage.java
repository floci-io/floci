package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts the ConsumedThroughputUnits of each partition key per minute, for the tables and global secondary
 * indexes whose Contributor Insights tracks accessed keys. Only those have a counter, so without one a request
 * has nothing to count. The counts are in memory only.
 *
 * <p>A minute holds {@value #KEYS_PER_MINUTE} keys, by the Space-Saving method: when it is full, a new key takes the
 * place of the key with the fewest units and starts from that key's count. A count is therefore never too low,
 * and too high by at most the units of the whole minute divided by {@value #KEYS_PER_MINUTE}. A key that used
 * more than that share is always there, a quieter one can be forgotten. Over several minutes the sum of a key
 * can also be too low, by at most the same share of the units of the minutes that forgot it.
 */
final class DynamoDbKeyUsage {

    static final int KEYS_PER_MINUTE = 100;
    static final int MINUTES = 180;

    private static final long MINUTE_MILLIS = 60_000;

    /**
     * What one minute counted: the units of each key, and how many samples these add up, with the smallest and the
     * largest one, all three exact. A sample is one charge, so a write that moves an index key gives the index two.
     */
    record MinuteUnits(Instant start, Map<List<String>, Double> unitsByKey, long samples, double smallest,
                       double largest) {}

    private final Clock clock;
    private final Map<String, Counter> countersByArn = new ConcurrentHashMap<>();

    DynamoDbKeyUsage(Clock clock) {
        this.clock = clock;
    }

    /** Whether any table or index is counted: the one check a request makes while nothing is. */
    boolean isOn() {
        return !countersByArn.isEmpty();
    }

    boolean counts(TableDefinition table) {
        return countersByArn.containsKey(arn(table, null)) || table.getGlobalSecondaryIndexes().stream()
                .anyMatch(index -> countersByArn.containsKey(arn(table, index.getIndexName())));
    }

    void count(List<DynamoDbKeyCharge> charges) {
        for (DynamoDbKeyCharge charge : charges) {
            Counter counter = countersByArn.get(arn(charge.table(), charge.indexName()));
            if (counter != null) {
                counter.add(charge.partitionKey(), charge.throughputUnits());
            }
        }
    }

    /** The minutes that still have counts, the oldest first. */
    List<MinuteUnits> minutes(String arn) {
        Counter counter = countersByArn.get(arn);
        return counter == null ? List.of() : counter.minutes();
    }

    /** Starts or stops the counters of a table and its indexes as their settings say. A running one keeps its counts. */
    void follow(TableDefinition table) {
        follow(arn(table, null), table.getContributorInsights());
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            follow(arn(table, index.getIndexName()), index.getContributorInsights());
        }
    }

    private void follow(String arn, ContributorInsights insights) {
        if (insights != null && insights.isEnabled() && "ACCESSED_AND_THROTTLED_KEYS".equals(insights.getMode())) {
            countersByArn.computeIfAbsent(arn, ignored -> new Counter());
        } else {
            countersByArn.remove(arn);
        }
    }

    void forget(TableDefinition table) {
        countersByArn.remove(arn(table, null));
        table.getGlobalSecondaryIndexes().forEach(index -> forgetIndex(table, index.getIndexName()));
    }

    void forgetIndex(TableDefinition table, String indexName) {
        countersByArn.remove(arn(table, indexName));
    }

    void forgetAccount(String accountId) {
        countersByArn.keySet().removeIf(arn -> accountId.equals(AwsArnUtils.parse(arn).accountId()));
    }

    void clear() {
        countersByArn.clear();
    }

    private static String arn(TableDefinition table, String indexName) {
        return table.getTableArn() + (indexName == null ? "" : "/index/" + indexName);
    }

    private static long minuteOf(long millis) {
        return Math.floorDiv(millis, MINUTE_MILLIS);
    }

    /** The last {@value #MINUTES} minutes of one table or index, each in the slot of its number. */
    private final class Counter {

        private final Minute[] minutes = new Minute[MINUTES];

        synchronized void add(List<String> partitionKey, double units) {
            long number = minuteOf(clock.millis());
            int slot = Math.floorMod(number, MINUTES);
            if (minutes[slot] == null || minutes[slot].number != number) {
                minutes[slot] = new Minute(number);
            }
            minutes[slot].add(partitionKey, units);
        }

        synchronized List<MinuteUnits> minutes() {
            long oldest = minuteOf(clock.millis()) - MINUTES + 1;
            return Arrays.stream(minutes).filter(minute -> minute != null && minute.number >= oldest)
                    .map(Minute::units)
                    .sorted(Comparator.comparing(MinuteUnits::start))
                    .toList();
        }
    }

    private static final class Minute {

        private final long number;
        private final Map<List<String>, Double> unitsByKey = new HashMap<>();
        private long samples;
        private double smallest = Double.MAX_VALUE;
        private double largest;

        private Minute(long number) {
            this.number = number;
        }

        private void add(List<String> partitionKey, double units) {
            Double counted = unitsByKey.get(partitionKey);
            if (counted == null) {
                counted = unitsByKey.size() < KEYS_PER_MINUTE ? 0 : removeQuietest();
            }
            unitsByKey.put(partitionKey, counted + units);
            samples++;
            smallest = Math.min(smallest, units);
            largest = Math.max(largest, units);
        }

        private double removeQuietest() {
            Map.Entry<List<String>, Double> quietest = null;
            for (Map.Entry<List<String>, Double> entry : unitsByKey.entrySet()) {
                if (quietest == null || entry.getValue() < quietest.getValue()) {
                    quietest = entry;
                }
            }
            return unitsByKey.remove(quietest.getKey());
        }

        private MinuteUnits units() {
            return new MinuteUnits(Instant.ofEpochMilli(number * MINUTE_MILLIS), Map.copyOf(unitsByKey), samples,
                    smallest, largest);
        }
    }
}
