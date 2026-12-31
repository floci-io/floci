package io.floci.aws.services.dynamodb;

import java.util.ArrayList;
import java.util.List;

final class ManualWindowTimer implements DynamoDbService.WindowTimer {
    private final List<Long> delays = new ArrayList<>();
    private final List<Runnable> tasks = new ArrayList<>();

    @Override
    public synchronized void schedule(long delayMs, Runnable task) {
        delays.add(delayMs);
        tasks.add(task);
    }

    synchronized List<Long> delays() {
        return new ArrayList<>(delays);
    }

    void endWindow(int index) {
        Runnable task;
        synchronized (this) {
            task = tasks.get(index);
        }
        task.run();
    }

    void endWindows() {
        List<Runnable> copy;
        synchronized (this) {
            copy = new ArrayList<>(tasks);
        }
        for (Runnable task : copy) {
            task.run();
        }
    }
}
