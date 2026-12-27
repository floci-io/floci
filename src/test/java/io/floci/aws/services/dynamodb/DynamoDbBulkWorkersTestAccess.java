package io.floci.aws.services.dynamodb;

import io.quarkus.arc.ClientProxy;

import java.util.List;

/**
 * Lets tests outside this package hold back the worker of a bulk operation they start, so it runs only once they have
 * changed what its caller may do, and then run it on their own thread.
 */
public final class DynamoDbBulkWorkersTestAccess {

    private DynamoDbBulkWorkersTestAccess() {
    }

    /** Has {@code service} add each worker it starts to {@code held} rather than run it. */
    public static void hold(DynamoDbBulkOperationService service, List<Runnable> held) {
        ClientProxy.unwrap(service).useWorkers(held::add);
    }

    /** Has {@code service} run its workers on their own threads again, and runs each {@code held} holds here. */
    public static void release(DynamoDbBulkOperationService service, List<Runnable> held) {
        ClientProxy.unwrap(service).useWorkers(work -> Thread.ofVirtual().start(work));
        List<Runnable> waiting = List.copyOf(held);
        held.clear();
        waiting.forEach(Runnable::run);
    }
}
