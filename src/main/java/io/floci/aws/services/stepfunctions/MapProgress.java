package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.MapRun;

import java.math.BigDecimal;

/**
 * How far a Map has come, and the settings it runs under, which {@code UpdateMapRun} changes while a Map run is in
 * progress. An iteration works on one item, or on a batch of them with an {@code ItemBatcher}.
 */
final class MapProgress {

    private final int itemCount;
    private final int iterationCount;
    private int maxConcurrency;
    private ToleratedFailures tolerated;
    private int runningItems;
    private int succeededItems;
    private int failedItems;
    private int runningIterations;
    private int succeededIterations;
    private int failedIterations;
    private int pendingRedriveItems;
    private int pendingRedriveIterations;
    private Runnable onUpdate = () -> { };

    /** @param maxConcurrency as the state declares it, where 0 is no limit of its own */
    MapProgress(int itemCount, int iterationCount, int maxConcurrency, ToleratedFailures tolerated) {
        this.itemCount = itemCount;
        this.iterationCount = iterationCount;
        this.maxConcurrency = maxConcurrency;
        this.tolerated = tolerated;
    }

    /** Counts an iteration that succeeded before the Map was redriven, which does not run again. */
    synchronized void succeededBefore(int items) {
        succeededIterations++;
        succeededItems += items;
    }

    /** Counts an iteration that ran before the Map was redriven and did not succeed. */
    synchronized void awaitsRedrive(int items) {
        pendingRedriveIterations++;
        pendingRedriveItems += items;
    }

    /** As {@link #started}, for an iteration that {@link #awaitsRedrive}. */
    synchronized void redriven(int items) {
        pendingRedriveIterations--;
        pendingRedriveItems -= items;
        started(items);
    }

    synchronized boolean awaitingRedrive() {
        return pendingRedriveIterations > 0;
    }

    synchronized void started(int items) {
        runningIterations++;
        runningItems += items;
    }

    synchronized void succeeded(int items) {
        runningIterations--;
        runningItems -= items;
        succeededIterations++;
        succeededItems += items;
    }

    synchronized void failed(int items) {
        runningIterations--;
        runningItems -= items;
        failedIterations++;
        failedItems += items;
    }

    synchronized boolean toleratesFailures() {
        return tolerated.declared();
    }

    /** Why the Map fails with more failed items than it tolerates, or null while it does not. */
    synchronized String exceededTolerance() {
        if (!tolerated.declared() || failedItems <= tolerated.threshold(itemCount)) {
            return null;
        }
        return "The map run failed because a tolerated failure threshold was exceeded. "
                + failedItems + " of " + itemCount + " items failed.";
    }

    synchronized int maxConcurrency() {
        return maxConcurrency;
    }

    /** Sets what runs after each {@link #update}, so the iterations follow the new settings at once. */
    synchronized void onUpdate(Runnable action) {
        onUpdate = action;
    }

    /** Changes the settings that are not null. */
    void update(Integer newMaxConcurrency, Long toleratedCount, BigDecimal toleratedPercentage) {
        Runnable action;
        synchronized (this) {
            if (newMaxConcurrency != null) {
                maxConcurrency = newMaxConcurrency;
            }
            tolerated = tolerated.with(toleratedCount, toleratedPercentage);
            action = onUpdate;
        }
        action.run();
    }

    /** Writes the counts and settings of the Map run onto its record. */
    synchronized void describe(MapRun run) {
        run.setItemCount(itemCount);
        run.setRunningCount(runningItems);
        run.setSucceededCount(succeededItems);
        run.setFailedCount(failedItems);
        run.setExecutionCount(iterationCount);
        run.setRunningExecutionCount(runningIterations);
        run.setSucceededExecutionCount(succeededIterations);
        run.setFailedExecutionCount(failedIterations);
        run.setPendingRedriveCount(pendingRedriveItems);
        run.setPendingRedriveExecutionCount(pendingRedriveIterations);
        // ASL spells an unbounded Map as MaxConcurrency 0, or by omitting it; DescribeMapRun reports that same run
        // as Integer.MAX_VALUE.
        run.setMaxConcurrency(maxConcurrency == 0 ? Integer.MAX_VALUE : maxConcurrency);
        run.setToleratedFailureCount(tolerated.reportedCount());
        run.setToleratedFailurePercentage(tolerated.reportedPercentage());
    }
}
