package io.floci.aws.services.sqs;

import io.floci.aws.services.sqs.model.Queue;

import java.util.HashMap;
import java.util.Map;

/** Creates the FIFO queues the SQS unit tests use, passing the {@code FifoQueue=true} CreateQueue asks for. */
final class SqsFifoQueues {

    private SqsFifoQueues() {
    }

    static Queue create(SqsService sqs, String queueName, String region) {
        return create(sqs, queueName, Map.of(), region);
    }

    /** The same queue with {@code attributes} as well. */
    static Queue create(SqsService sqs, String queueName, Map<String, String> attributes, String region) {
        Map<String, String> fifoAttributes = new HashMap<>(attributes);
        fifoAttributes.put("FifoQueue", "true");
        return sqs.createQueue(queueName, fifoAttributes, region);
    }
}
