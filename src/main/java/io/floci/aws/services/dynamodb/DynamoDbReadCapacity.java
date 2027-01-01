package io.floci.aws.services.dynamodb;

import java.util.List;

/** What DynamoDB charges for a read, in read units. */
final class DynamoDbReadCapacity {

    private DynamoDbReadCapacity() {
    }

    /**
     * Half a read unit per 4KB read, doubled for a strongly consistent read, with the
     * half-unit minimum DynamoDB charges even when nothing is found.
     */
    static double units(long bytes, boolean consistentRead) {
        double units = Math.max(1, (bytes + 4095) / 4096) * 0.5;
        return consistentRead ? units * 2 : units;
    }

    /** Each read DynamoDB charges on its own, such as each partition a scan page reads. */
    static double units(List<Long> reads, boolean consistentRead) {
        return reads.stream().mapToDouble(bytes -> units(bytes, consistentRead)).sum();
    }
}
