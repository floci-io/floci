package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbTransactionConflicts.Item;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbItemLocksTest {

    private static final Item ITEM = new Item("table", "item");

    private final DynamoDbItemLocks locks = new DynamoDbItemLocks();
    private int counter;

    @Test
    void theLastUnlockDropsTheLock() {
        locks.lock(ITEM);
        locks.lock(ITEM);

        locks.unlock(ITEM);
        assertEquals(1, locks.size());

        locks.unlock(ITEM);
        assertEquals(0, locks.size());
    }

    @Test
    void contendingThreadsExcludeEachOtherWhileLocksComeAndGo() throws Exception {
        List<FutureTask<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            FutureTask<Void> task = new FutureTask<>(() -> {
                for (int i = 0; i < 20_000; i++) {
                    locks.lock(ITEM);
                    try {
                        counter++;
                    } finally {
                        locks.unlock(ITEM);
                    }
                }
            }, null);
            tasks.add(task);
            Thread.ofPlatform().daemon().start(task);
        }
        for (FutureTask<Void> task : tasks) {
            task.get(30, TimeUnit.SECONDS);
        }

        assertEquals(160_000, counter);
        assertEquals(0, locks.size());
    }
}
