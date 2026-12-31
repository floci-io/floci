package io.floci.aws.testing;

import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Queue;

import java.util.HashMap;
import java.util.Map;

/** Creates FIFO queues, passing the {@code FifoQueue=true} CreateQueue needs beside a {@code .fifo} name. */
public final class SqsFifoQueues {

    private SqsFifoQueues() {
    }

    public static Queue create(SqsService sqs, String queueName, String region) {
        return create(sqs, queueName, Map.of(), region);
    }

    /** The same queue with {@code attributes} as well. */
    public static Queue create(SqsService sqs, String queueName, Map<String, String> attributes, String region) {
        Map<String, String> fifoAttributes = new HashMap<>(attributes);
        fifoAttributes.put("FifoQueue", "true");
        return sqs.createQueue(queueName, fifoAttributes, region);
    }
}
