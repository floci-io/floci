package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.ROLE_ARN;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Scheduler context attributes in a target's {@code Input} and parameters are replaced on delivery with the
 * schedule ARN, the scheduled time, the execution id and the attempt number.
 */
@QuarkusTest
class SchedulerContextAttributesIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CONTEXT_INPUT = "{\"arn\":\"<aws.scheduler.schedule-arn>\","
            + "\"time\":\"<aws.scheduler.scheduled-time>\","
            + "\"executionId\":\"<aws.scheduler.execution-id>\","
            + "\"attempt\":<aws.scheduler.attempt-number>}";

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
    void atScheduleDeliversInputWithContextAttributesReplaced() throws Exception {
        String queueName = uniqueName("ctx-at-q");
        String queueUrl = harness.createQueue(queueName);
        String scheduleName = uniqueName("ctx-at");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", queueArn(queueName), CONTEXT_INPUT);
        Schedule schedule = schedulerService.getSchedule(scheduleName, null, REGION);

        harness.dispatcherFor(scheduleName).tick(fireAt.plusSeconds(5));

        JsonNode body = singleBody(queueUrl);
        assertEquals(schedule.getArn(), body.path("arn").asString());
        assertEquals(fireAt.toString(), body.path("time").asString());
        assertTrue(body.path("time").asString().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"),
                body.toString());
        assertTrue(body.path("executionId").asString().matches(UUID_PATTERN), body.toString());
        assertEquals(1, body.path("attempt").asInt());
        assertTrue(body.path("attempt").isInt(), body.toString());
    }

    @Test
    void rateScheduleDeliversEachOccurrenceWithItsScheduledTime() throws Exception {
        String queueName = uniqueName("ctx-rate-q");
        String queueUrl = harness.createQueue(queueName);
        String scheduleName = uniqueName("ctx-rate");
        Instant firstFire = harness.createRecurringSchedule(scheduleName, "rate(1 minute)", queueArn(queueName),
                CONTEXT_INPUT);
        Schedule schedule = schedulerService.getSchedule(scheduleName, null, REGION);
        ScheduleDispatcher dispatcher = harness.dispatcherFor(scheduleName);

        dispatcher.tick(firstFire.plusSeconds(1));

        JsonNode body = singleBody(queueUrl);
        assertEquals(schedule.getArn(), body.path("arn").asString());
        assertEquals(firstFire.toString(), body.path("time").asString());
        assertTrue(body.path("executionId").asString().matches(UUID_PATTERN), body.toString());
        assertEquals(1, body.path("attempt").asInt());
    }

    @Test
    void retriedDeliveryCarriesTheNextAttemptNumber() throws Exception {
        String queueName = uniqueName("ctx-retry-q");
        String scheduleName = uniqueName("ctx-retry");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String queueUrl = harness.createQueue(queueName);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", queueArn(queueName), CONTEXT_INPUT);
        ScheduleDispatcher dispatcher = harness.dispatcherFor(scheduleName, 1);

        dispatcher.tick(fireAt.plusSeconds(1));
        dispatcher.tick(fireAt.plusSeconds(120));

        JsonNode body = singleBody(queueUrl);
        assertEquals(2, body.path("attempt").asInt());
        assertEquals(fireAt.toString(), body.path("time").asString());
        assertTrue(body.path("executionId").asString().matches(UUID_PATTERN), body.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deadLetterBodyMatchesLastAttemptContext(boolean expiresByAge) throws Exception {
        String queueName = uniqueName("ctx-missing-q");
        String dlqName = uniqueName("ctx-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        String scheduleName = uniqueName("ctx-dlq-schedule");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", queueArn(queueName), CONTEXT_INPUT);
        Schedule schedule = schedulerService.getSchedule(scheduleName, null, REGION);
        schedule.getTarget().setDeadLetterConfig(new DeadLetterConfig(queueArn(dlqName)));
        schedule.getTarget().setRetryPolicy(expiresByAge ? new RetryPolicy(180, 10) : new RetryPolicy(3600, 1));
        ScheduleDispatcher dispatcher = harness.dispatcherFor(scheduleName, Integer.MAX_VALUE);

        dispatcher.tick(fireAt.plusSeconds(1));
        dispatcher.tick(fireAt.plusSeconds(61));
        if (expiresByAge) {
            dispatcher.tick(fireAt.plusSeconds(181));
        }

        List<Message> messages = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        Message message = messages.get(0);
        JsonNode request = MAPPER.readTree(message.getBody());
        JsonNode input = MAPPER.readTree(request.path("MessageBody").asString());
        assertEquals(2, input.path("attempt").asInt());
        assertEquals(schedule.getArn(), input.path("arn").asString());
        assertEquals(fireAt.toString(), input.path("time").asString());
        assertEquals(input.path("executionId").asString(),
                message.getMessageAttributes().get("EXECUTION_ID").getStringValue());
        assertEquals(input.path("time").asString(),
                message.getMessageAttributes().get("SCHEDULED_TIME").getStringValue());
        assertEquals("1", message.getMessageAttributes().get("RETRY_ATTEMPTS").getStringValue());
        assertEquals(expiresByAge ? "MaximumEventAgeInSeconds" : "MaximumRetryAttempts",
                message.getMessageAttributes().get("EXHAUSTED_RETRY_CONDITION").getStringValue());
    }

    @Test
    void messageGroupIdIsDeliveredWithContextAttributesReplaced() {
        String queueName = uniqueName("ctx-group-q") + ".fifo";
        String queueUrl = harness.createQueue(queueName,
                Map.of("FifoQueue", "true", "ContentBasedDeduplication", "true"));
        Target target = new Target(queueArn(queueName), ROLE_ARN, "<aws.scheduler.execution-id>", null);
        target.setSqsParameters(new SqsParameters("<aws.scheduler.execution-id>.<aws.scheduler.attempt-number>"));

        harness.fireOnce(target, null);

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals(messages.getFirst().getBody() + ".1", messages.getFirst().getMessageGroupId());
    }

    @Test
    void defaultEventHasTheExecutionIdAsItsId() {
        String dlqName = uniqueName("ctx-event-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce(new Target(queueArn(uniqueName("ctx-missing-q")), ROLE_ARN, null, null), dlqName);

        Message message = harness.deadLetter(dlqUrl);
        JsonNode event = MAPPER.readTree(MAPPER.readTree(message.getBody()).path("MessageBody").asString());
        assertEquals("Scheduled Event", event.path("detail-type").asString());
        assertEquals(message.getMessageAttributes().get("EXECUTION_ID").getStringValue(), event.path("id").asString());
    }

    @Test
    void inputWithoutContextAttributesIsDeliveredUnchanged() {
        String queueName = uniqueName("ctx-plain-q");
        String queueUrl = harness.createQueue(queueName);
        String scheduleName = uniqueName("ctx-plain");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String input = "{\"hello\":\"<world>\",\"n\":1}";
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", queueArn(queueName), input);

        harness.dispatcherFor(scheduleName).tick(fireAt.plusSeconds(1));

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        assertEquals(input, messages.get(0).getBody());
    }

    @Test
    void executionIdsDifferBetweenOccurrences() throws Exception {
        String queueName = uniqueName("ctx-ids-q");
        String queueUrl = harness.createQueue(queueName);
        String scheduleName = uniqueName("ctx-ids");
        Instant firstFire = harness.createRecurringSchedule(scheduleName, "rate(1 minute)", queueArn(queueName),
                CONTEXT_INPUT);
        ScheduleDispatcher dispatcher = harness.dispatcherFor(scheduleName);

        dispatcher.tick(firstFire.plusSeconds(1));
        dispatcher.tick(firstFire.plusSeconds(62));

        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(2, messages.size());
        String first = MAPPER.readTree(messages.get(0).getBody()).path("executionId").asString();
        String second = MAPPER.readTree(messages.get(1).getBody()).path("executionId").asString();
        assertNotEquals(first, second);
    }

    private JsonNode singleBody(String queueUrl) throws Exception {
        List<Message> messages = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
        assertEquals(1, messages.size());
        String body = messages.get(0).getBody();
        assertTrue(!body.contains("<aws.scheduler."), body);
        return MAPPER.readTree(body);
    }
}
