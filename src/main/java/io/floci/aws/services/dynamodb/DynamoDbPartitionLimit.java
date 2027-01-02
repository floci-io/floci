package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.dynamodb.DynamoDbThrottledException.HotKey;
import io.floci.aws.services.dynamodb.TransactionCanceledException.CancellationReason;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Opt-in throttling of hot partition keys: each partition key of a table or a global secondary index gets the same
 * number of units per second. Writes and reads have a limit each, set by
 * {@code floci.services.dynamodb.partition-write-units-per-second} and {@code partition-read-units-per-second}, and
 * do not take from each other.
 *
 * <p>A key's second starts with its first request. A request passes while its key has units left, and then takes its whole
 * cost, even below zero. The following seconds pay that debt: 400 units at a limit of 100 block the key for four
 * seconds. Unused units are not saved up, so there is no burst as on AWS.
 *
 * <p>An index key without write units left refuses every write to its table, also one that does not touch the index, until
 * it has units again: "If a GSI doesn't have sufficient capacity to handle these updates, DynamoDB throttles writes to
 * the base table". On AWS nearly all writes were refused then, measured on 2026-12-30. An index key without read units
 * refuses only its own reads.
 */
final class DynamoDbPartitionLimit {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    static final DynamoDbPartitionLimit OFF = new DynamoDbPartitionLimit(0, System::nanoTime);

    /** A table created again has another ID, so it starts anew. */
    private record Table(String arn, String id) {}

    /** {@code indexName} is null for a key of the table. */
    private record Key(Table table, String indexName, List<String> partitionKey) {}

    private static final class Units {
        private long secondStart;
        private double left;

        private Units(long secondStart, double left) {
            this.secondStart = secondStart;
            this.left = left;
        }
    }

    private final long unitsPerSecond;
    private final LongSupplier nanoTime;
    // A key that is not in here has all its units, and an index that is not in here blocks no write.
    private final Map<Key, Units> keys = new HashMap<>();
    private final Map<Table, Map<String, Long>> blockedUntilByTableAndIndex = new HashMap<>();
    private long lastSweep;

    DynamoDbPartitionLimit(long unitsPerSecond, LongSupplier nanoTime) {
        this.unitsPerSecond = unitsPerSecond;
        this.nanoTime = nanoTime;
        this.lastSweep = nanoTime.getAsLong();
    }

    static DynamoDbPartitionLimit of(long unitsPerSecond) {
        return unitsPerSecond == 0 ? OFF : new DynamoDbPartitionLimit(unitsPerSecond, System::nanoTime);
    }

    boolean isOn() {
        return unitsPerSecond > 0;
    }

    /**
     * Takes the units of one request from every key it touches, or throws and takes none. One lock for the check and
     * the charge, so parallel requests cannot pass on the same units.
     */
    void admit(List<DynamoDbKeyCharge> charges) {
        // Before the lock, which all requests would share while the limit is off.
        if (!isOn()) {
            return;
        }
        synchronized (this) {
            long now = nanoTime.getAsLong();
            DynamoDbThrottledException refusal = refusal(charges, now);
            if (refusal != null) {
                throw refusal;
            }
            take(charges, now);
        }
    }

    /** The same for charges that take time to compute, which it asks for only while the limit is on. */
    void admit(Supplier<List<DynamoDbKeyCharge>> charges) {
        if (isOn()) {
            admit(charges.get());
        }
    }

    /**
     * Decides what a write transaction answers that fails for {@code reasons} and has members on hot keys. The reason of
     * such a member is the throttling. The transaction is cancelled when another member has a reason of its own, and fails
     * with the plain throttling exception when none has. Measured on AWS on 2026-12-30 for a failed condition, a conflict
     * and an update that is invalid for its item.
     *
     * <p>Without a member on a hot key it returns, and takes the units when a condition failed. {@code chargesByMember}
     * holds a list for each member.
     */
    void admitFailedTransaction(List<CancellationReason> reasons,
                                Supplier<List<List<DynamoDbKeyCharge>>> chargesByMember) {
        if (!isOn()) {
            return;
        }
        List<List<DynamoDbKeyCharge>> charges = chargesByMember.get();
        List<DynamoDbKeyCharge> all = charges.stream().flatMap(List::stream).toList();
        // One lock and one time for all steps, so that no key is used up or refilled between them.
        synchronized (this) {
            long now = nanoTime.getAsLong();
            DynamoDbThrottledException refusal = refusal(all, now);
            if (refusal == null) {
                if (reasons.stream().anyMatch(CancellationReason::isFailedCondition)) {
                    take(all, now);
                }
                return;
            }
            List<CancellationReason> withThrottling = new ArrayList<>(reasons);
            boolean otherReason = false;
            for (int i = 0; i < reasons.size(); i++) {
                DynamoDbThrottledException ofMember = refusal(charges.get(i), now);
                if (ofMember != null) {
                    withThrottling.set(i, ofMember.cancellationReason());
                } else {
                    otherReason |= !reasons.get(i).code().isEmpty();
                }
            }
            throw otherReason ? new TransactionCanceledException(withThrottling) : refusal;
        }
    }

    /** Throws what {@link #admit} would throw for this charge, but takes nothing. */
    void requireUnits(DynamoDbKeyCharge charge) {
        if (!isOn()) {
            return;
        }
        DynamoDbThrottledException refusal = refusal(List.of(charge));
        if (refusal != null) {
            throw refusal;
        }
    }

    /** What {@link #admit} throws for these charges, null when it takes them. Takes nothing. */
    synchronized DynamoDbThrottledException refusal(List<DynamoDbKeyCharge> charges) {
        return refusal(charges, nanoTime.getAsLong());
    }

    /** Called under the lock, and so is the clock: a time from before the wait for it could refuse a key that is free again. */
    private DynamoDbThrottledException refusal(List<DynamoDbKeyCharge> charges, long now) {
        sweep(now);
        List<HotKey> hotKeys = new ArrayList<>();
        for (DynamoDbKeyCharge charge : charges) {
            Units units = refilled(key(charge), now);
            if (units != null && units.left <= 0) {
                hotKeys.add(new HotKey(charge.table(), charge.indexName(), charge.write()));
            }
            blockedUntilByTableAndIndex.getOrDefault(id(charge.table()), Map.of()).forEach((index, until) -> {
                if (until - now > 0) {
                    hotKeys.add(new HotKey(charge.table(), index, charge.write()));
                }
            });
        }
        return hotKeys.isEmpty() ? null : DynamoDbThrottledException.of(hotKeys, charges);
    }

    private void take(List<DynamoDbKeyCharge> charges, long now) {
        charges.forEach(charge -> take(charge, now));
    }

    private void take(DynamoDbKeyCharge charge, long now) {
        // An index deleted since the request read its table. Its key would block writes that no longer reach it.
        if (charge.indexName() != null && charge.table().getGlobalSecondaryIndexes().stream()
                .noneMatch(index -> charge.indexName().equals(index.getIndexName()))) {
            return;
        }
        Key key = key(charge);
        Units units = refilled(key, now);
        if (units == null) {
            units = new Units(now, unitsPerSecond);
            keys.put(key, units);
        }
        units.left -= charge.units();
        if (charge.write() && key.indexName() != null && units.left <= 0) {
            long secondsUntilUnitsAreLeft = (long) Math.floor(-units.left / unitsPerSecond) + 1;
            blockedUntilByTableAndIndex.computeIfAbsent(key.table(), ignored -> new TreeMap<>())
                    .merge(key.indexName(), units.secondStart + secondsUntilUnitsAreLeft * SECOND,
                            (one, other) -> one - other > 0 ? one : other);
        }
    }

    /**
     * The units of the key after the seconds that have passed. A key that has all its units again is forgotten and
     * returns null, like one never seen, so it makes no difference when {@link #sweep} runs.
     */
    private Units refilled(Key key, long now) {
        Units units = keys.get(key);
        if (units != null && refill(units, now)) {
            keys.remove(key);
            return null;
        }
        return units;
    }

    /** Adds the seconds that have passed. Returns whether the key has all its units again. */
    private boolean refill(Units units, long now) {
        long seconds = (now - units.secondStart) / SECOND;
        if (seconds > 0) {
            units.left += (double) seconds * unitsPerSecond;
            units.secondStart += seconds * SECOND;
        }
        return units.left >= unitsPerSecond;
    }

    /** Keeps the memory to the keys of about the last second and those in debt. */
    private void sweep(long now) {
        if (now - lastSweep < SECOND) {
            return;
        }
        lastSweep = now;
        keys.values().removeIf(units -> refill(units, now));
        blockedUntilByTableAndIndex.values().removeIf(indexes -> {
            indexes.values().removeIf(until -> until - now <= 0);
            return indexes.isEmpty();
        });
    }

    private static Key key(DynamoDbKeyCharge charge) {
        return new Key(id(charge.table()), charge.indexName(), charge.partitionKey());
    }

    private static Table id(TableDefinition table) {
        return new Table(table.getTableArn(), table.getTableId());
    }

    void forget(TableDefinition table) {
        forgetTables(id(table)::equals);
    }

    void forgetAccount(String accountId) {
        forgetTables(table -> accountId.equals(AwsArnUtils.parse(table.arn()).accountId()));
    }

    private synchronized void forgetTables(Predicate<Table> forgotten) {
        keys.keySet().removeIf(key -> forgotten.test(key.table()));
        blockedUntilByTableAndIndex.keySet().removeIf(forgotten);
    }

    /** An index created again under the name of a deleted one starts anew. */
    synchronized void forgetIndex(TableDefinition table, String indexName) {
        keys.keySet().removeIf(key -> key.table().equals(id(table)) && indexName.equals(key.indexName()));
        blockedUntilByTableAndIndex.getOrDefault(id(table), new TreeMap<>()).remove(indexName);
    }

    /** Emulator reset. */
    synchronized void clear() {
        keys.clear();
        blockedUntilByTableAndIndex.clear();
    }

    synchronized int trackedKeys() {
        return keys.size();
    }
}
