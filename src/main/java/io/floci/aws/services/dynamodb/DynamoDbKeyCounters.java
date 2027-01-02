package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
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
 * Adds up a number for each partition key and minute, for the tables and global secondary indexes that have a counter.
 * In memory only.
 *
 * <p>A minute holds {@value #KEYS_PER_MINUTE} keys, by the Space-Saving method: when it is full, a new key takes the
 * place of the key with the fewest units and starts from that key's count. A count is therefore never too low,
 * and too high by at most the units of the whole minute divided by {@value #KEYS_PER_MINUTE}. A key that used
 * more than that share is always there, a quieter one can be forgotten. Over several minutes the sum of a key
 * can also be too low, by at most the same share of the units of the minutes that forgot it.
 */
final class DynamoDbKeyCounters {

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

    DynamoDbKeyCounters(Clock clock) {
        this.clock = clock;
    }

    boolean isEmpty() {
        return countersByArn.isEmpty();
    }

    /** {@code indexName} is null for the table itself, here and below. */
    boolean has(TableDefinition table, String indexName) {
        return find(table, indexName) != null;
    }

    /** Starts a counter. A running one of the same table keeps its counts. */
    void start(TableDefinition table, String indexName) {
        countersByArn.compute(DynamoDbKeyUsage.arn(table, indexName), (ignored, running) ->
                running != null && running.tableId.equals(table.getTableId()) ? running : new Counter(table.getTableId()));
    }

    void remove(TableDefinition table, String indexName) {
        countersByArn.remove(DynamoDbKeyUsage.arn(table, indexName));
    }

    void removeAccount(String accountId) {
        countersByArn.keySet().removeIf(arn -> accountId.equals(AwsArnUtils.parse(arn).accountId()));
    }

    void clear() {
        countersByArn.clear();
    }

    /**
     * A request can end after its table was deleted and created again. The new table has another ID, so its counter is
     * not the one of the old table.
     */
    private Counter find(TableDefinition table, String indexName) {
        Counter counter = countersByArn.get(DynamoDbKeyUsage.arn(table, indexName));
        return counter != null && counter.tableId.equals(table.getTableId()) ? counter : null;
    }

    /** Adds to the key of the charge, when its table or index has a counter. */
    void add(DynamoDbKeyCharge charge, double units) {
        Counter counter = find(charge.table(), charge.indexName());
        if (counter != null) {
            counter.add(charge.partitionKey(), units);
        }
    }

    /** The minutes that still have counts, the oldest first. */
    List<MinuteUnits> minutes(String arn) {
        Counter counter = countersByArn.get(arn);
        return counter == null ? List.of() : counter.minutes();
    }

    private static long minuteOf(long millis) {
        return Math.floorDiv(millis, MINUTE_MILLIS);
    }

    /** The last {@value #MINUTES} minutes of one table or index, each in the slot of its number. */
    private final class Counter {

        private final String tableId;
        private final Minute[] minutes = new Minute[MINUTES];

        private Counter(String tableId) {
            this.tableId = tableId;
        }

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
