package io.floci.aws.services.fis;

import java.util.Set;

/**
 * One running {@code aws:kinesis:stream-provisioned-throughput-exception} action.
 *
 * @param percentage the share of matching calls, from 1 to 100, that fail
 * @param streamArns the streams whose calls it impairs, from the action's resolved {@code KinesisStreams} target
 */
record FisStreamFault(int percentage, Set<String> streamArns) {

    static final String ACTION_ID = "aws:kinesis:stream-provisioned-throughput-exception";

    /** The operations AWS's action reference lists. */
    static final Set<String> OPERATIONS = Set.of("GetRecords", "GetShardIterator", "PutRecord", "PutRecords");
}
