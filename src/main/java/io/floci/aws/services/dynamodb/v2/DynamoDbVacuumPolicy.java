package io.floci.aws.services.dynamodb.v2;

import java.util.function.BooleanSupplier;

/**
 * When a table has too many holes: when they take more space than its items, and much sooner when more than half of
 * the heap is in use.
 *
 * @param smallestHoles holes up to this size are never too many
 */
record DynamoDbVacuumPolicy(long smallestHoles, BooleanSupplier heapIsHalfFull) {

    static final DynamoDbVacuumPolicy USUAL =
            new DynamoDbVacuumPolicy(64 * 1024, DynamoDbVacuumPolicy::isHeapHalfFull);

    boolean tooManyHoles(long holeBytes, long itemBytes) {
        return smallestHoles < holeBytes
                && (itemBytes < holeBytes || itemBytes / 4 < holeBytes && heapIsHalfFull.getAsBoolean());
    }

    /**
     * Garbage counts too, so this can be true too early, which costs some copying. A higher limit is a trap: the holes
     * may fill the heap up to it, and a collector that is left with little room collects all the time.
     */
    private static boolean isHeapHalfFull() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.maxMemory() / 2 < runtime.totalMemory() - runtime.freeMemory();
    }
}
