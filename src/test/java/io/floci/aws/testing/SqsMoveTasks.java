package io.floci.aws.testing;

import io.floci.aws.services.sqs.SqsService;

import java.time.Duration;

import static org.awaitility.Awaitility.await;

/** Waits for a StartMessageMoveTask task, whose worker runs in the background. */
public final class SqsMoveTasks {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(10);

    private SqsMoveTasks() {
    }

    /** Waits until ListMessageMoveTasks reports {@code status} for the task {@code taskHandle} names. */
    public static void awaitStatus(SqsService sqs, String sourceArn, String taskHandle, String status, String region) {
        await("move task " + status)
                .atMost(TIMEOUT)
                .pollInterval(POLL_INTERVAL)
                .pollInSameThread()
                .until(() -> sqs.listMessageMoveTasks(sourceArn, region).stream()
                        .anyMatch(task -> task.taskHandle().equals(taskHandle) && status.equals(task.status())));
    }
}
