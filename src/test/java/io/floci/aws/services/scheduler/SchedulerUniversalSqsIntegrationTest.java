package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
class SchedulerUniversalSqsIntegrationTest {

    private static final String UNIVERSAL_SEND_MESSAGE = "arn:aws:scheduler:::aws-sdk:sqs:sendMessage";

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

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"MessageBody\":\"\"|MissingParameter|The request must contain the parameter MessageBody.",
            "\"MessageBody\":\"hi\",\"MessageAttributes\":{\"a\":{\"DataType\":\"String\",\"StringListValues\":[\"v\"]}}"
                    + "|AWS.SimpleQueueService.UnsupportedOperation"
                    + "|Message attribute list values in SendMessage operation are not supported.",
            "\"MessageBody\":\"hi\",\"MessageSystemAttributes\":{\"Foo\":{\"DataType\":\"String\",\"StringValue\":\"x\"}}"
                    + "|InvalidParameterValue|Message system attribute name 'Foo' is invalid."
    })
    void refusedRequestGoesToTheDeadLetterQueueWithSqsErrorAndNothingIsDelivered(
            String members, String errorCode, String errorMessage) {
        String queueUrl = harness.createQueue(uniqueName("usqs-target"));
        String dlqName = uniqueName("usqs-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        String input = "{\"QueueUrl\":\"" + queueUrl + "\"," + members + "}";

        fire(input, dlqName);

        assertEquals(0, sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION).size());
        List<Message> dead = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION);
        assertEquals(1, dead.size());
        Message message = dead.get(0);
        assertEquals(errorCode, message.getMessageAttributes().get("ERROR_CODE").getStringValue());
        assertEquals(errorMessage, message.getMessageAttributes().get("ERROR_MESSAGE").getStringValue());
        assertEquals("0", message.getMessageAttributes().get("RETRY_ATTEMPTS").getStringValue());
        assertFalse(message.getMessageAttributes().containsKey("EXHAUSTED_RETRY_CONDITION"));
        assertEquals(input, message.getBody());
    }

    @Test
    void refusedCharactersLeaveAnEmptyInvalidPayloadInTheDeadLetterQueue() {
        String queueUrl = harness.createQueue(uniqueName("usqs-characters"));
        String dlqName = uniqueName("usqs-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        fire("{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"a\\u0001b\"}", dlqName);

        assertEquals(0, sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION).size());
        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("{}", message.getBody());
        assertEquals("InvalidMessageContents", message.getMessageAttributes().get("ERROR_CODE").getStringValue());
        assertEquals("true", message.getMessageAttributes().get("CONTAINS_INVALID_PAYLOAD").getStringValue());
        assertEquals("true", message.getMessageAttributes().get("IS_PAYLOAD_TRUNCATED").getStringValue());
    }

    @Test
    void aRequestTheDeadLetterQueueWouldRefuseIsLeftOut() {
        String dlqName = uniqueName("usqs-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        fire("{\"QueueUrl\":\"" + dlqUrl + "-missing\",\"MessageBody\":\"a\ufffeb\"}", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("{}", message.getBody());
        assertEquals("AWS.SimpleQueueService.NonExistentQueue",
                message.getMessageAttributes().get("ERROR_CODE").getStringValue());
        assertEquals("true", message.getMessageAttributes().get("CONTAINS_INVALID_PAYLOAD").getStringValue());
        assertEquals("true", message.getMessageAttributes().get("IS_PAYLOAD_TRUNCATED").getStringValue());
    }

    @Test
    void traceHeaderAndBinaryAttributeAreDelivered() {
        String queueUrl = harness.createQueue(uniqueName("usqs-valid"));
        String traceHeader = "Root=1-5759e988-bd862e3fe1be46a994272793";
        String input = "{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"hi\","
                + "\"MessageSystemAttributes\":{\"AWSTraceHeader\":{\"DataType\":\"String\","
                + "\"StringValue\":\"" + traceHeader + "\"}},"
                + "\"MessageAttributes\":{\"bin\":{\"DataType\":\"Binary\",\"BinaryValue\":\"eA==\"}}}";

        fire(input, null);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals("hi", messages.get(0).getBody());
        assertEquals(traceHeader, messages.get(0).getAwsTraceHeader());
        assertArrayEquals("eA==".getBytes(StandardCharsets.UTF_8),
                messages.get(0).getMessageAttributes().get("bin").getBinaryValue());
    }

    @Test
    void delaySecondsDelaysTheMessage() {
        String queueUrl = harness.createQueue(uniqueName("usqs-delay"));
        String input = "{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"hi\",\"DelaySeconds\":900}";

        fire(input, null);

        assertEquals(0, sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION).size());
        Map<String, String> attributes = sqsService.getQueueAttributes(queueUrl,
                List.of("ApproximateNumberOfMessagesDelayed"), REGION);
        assertEquals("1", attributes.get("ApproximateNumberOfMessagesDelayed"));
    }

    private void fire(String input, String dlqName) {
        String scheduleName = uniqueName("usqs");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", UNIVERSAL_SEND_MESSAGE, input);
        Schedule schedule = schedulerService.getSchedule(scheduleName, null, REGION);
        if (dlqName != null) {
            schedule.getTarget().setDeadLetterConfig(new DeadLetterConfig(queueArn(dlqName)));
            schedule.getTarget().setRetryPolicy(new RetryPolicy(3600, 2));
        }
        harness.dispatcherFor(scheduleName).tick(fireAt.plusSeconds(5));
    }
}
