package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.SqsService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.ROLE_ARN;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SchedulerSqsTargetQueueDelayIntegrationTest {

    private static final String QUEUE_DELAY_SECONDS = "300";

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;

    @BeforeEach
    void createHarness() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
    }

    @Test
    void standardQueueDelaySecondsAppliesToAScheduledSqsTarget() {
        String queueName = uniqueName("sched-queue-delay");
        String queueUrl = harness.createQueue(queueName, Map.of("DelaySeconds", QUEUE_DELAY_SECONDS));

        fireOnce(queueName, null);

        assertEquals(0, sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION).size());
        assertEquals("1", delayedCount(queueUrl));
    }

    @Test
    void fifoQueueDelaySecondsAppliesToAScheduledSqsTarget() {
        String queueName = uniqueName("sched-fifo-delay") + ".fifo";
        String queueUrl = harness.createQueue(queueName, Map.of(
                "FifoQueue", "true",
                "ContentBasedDeduplication", "true",
                "DelaySeconds", QUEUE_DELAY_SECONDS));

        fireOnce(queueName, new SqsParameters("group-1"));

        assertEquals(0, sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION).size());
        assertEquals("1", delayedCount(queueUrl));
    }

    private String delayedCount(String queueUrl) {
        return sqsService.getQueueAttributes(queueUrl, List.of("ApproximateNumberOfMessagesDelayed"), REGION)
                .get("ApproximateNumberOfMessagesDelayed");
    }

    private void fireOnce(String targetQueueName, SqsParameters parameters) {
        Target target = new Target(queueArn(targetQueueName), ROLE_ARN, "queued", null);
        target.setSqsParameters(parameters);
        harness.fireOnce(target, null);
    }
}
