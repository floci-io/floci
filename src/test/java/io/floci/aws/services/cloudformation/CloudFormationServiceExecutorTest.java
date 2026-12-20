package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudFormationServiceExecutorTest {

    @Test
    void operationExecutorRejectsWorkAfterThreadsAndQueueAreFull() throws Exception {
        ThreadPoolExecutor executor = CloudFormationService.newOperationExecutor();
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < executor.getMaximumPoolSize(); i++) {
                executor.execute(() -> await(release));
            }
            int queueCapacity = executor.getQueue().remainingCapacity();
            for (int i = 0; i < queueCapacity; i++) {
                executor.execute(() -> { });
            }

            assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> { }));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void aThreadAWaitConditionHoldsIsNotCountedAgainstThePool() throws Exception {
        CloudFormationService.OperationExecutor executor = CloudFormationService.newOperationExecutor();
        int threads = executor.getMaximumPoolSize();
        CountDownLatch busy = new CountDownLatch(threads);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch waitDone = new CountDownLatch(1);
        CountDownLatch queuedRan = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                executor.waitStarted();
                busy.countDown();
                try {
                    await(release);
                } finally {
                    executor.waitEnded();
                    waitDone.countDown();
                }
            });
            for (int i = 1; i < threads; i++) {
                executor.execute(() -> {
                    busy.countDown();
                    await(release);
                });
            }
            assertTrue(busy.await(10, TimeUnit.SECONDS), "not every operation thread is busy");

            executor.execute(queuedRan::countDown);

            assertTrue(queuedRan.await(10, TimeUnit.SECONDS), "an operation stayed queued behind a waiting thread");
            release.countDown();
            assertTrue(waitDone.await(10, TimeUnit.SECONDS));
            assertEquals(threads, executor.getCorePoolSize());
            assertEquals(threads, executor.getMaximumPoolSize());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectedCloudFormationOperationUsesAwsErrorCode() {
        AwsException exception = CloudFormationService.operationLimitExceeded();

        assertEquals("LimitExceededException", exception.getErrorCode());
    }

    private static void await(CountDownLatch release) {
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
