package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ScheduleDispatcherTest {

    private static final String ARN_PREFIX = "arn:aws:scheduler:eu-central-1:000000000000:schedule/default/";
    private static final String SQS_TARGET_ARN = "arn:aws:sqs:eu-central-1:000000000000:test-queue";
    private static final String DLQ_TARGET_ARN = "arn:aws:sqs:eu-central-1:000000000000:dead-letter";
    private static final String DLQ_QUEUE_URL = "http://localhost:4566/000000000000/dead-letter";
    private static final String TARGET_INPUT = "{\"hello\":\"world\"}";
    private static final String TARGET_REQUEST = "{\"MessageBody\":\"{\\\"hello\\\":\\\"world\\\"}\",\"QueueUrl\":\"http://localhost:4566/000000000000/test-queue\"}";

    private final TestTime time = TestTime.startingAt(Instant.parse("2026-04-21T09:17:45Z"));
    private SchedulerService schedulerService;
    private ScheduleInvoker invoker;
    private SqsService sqsService;
    private ScheduleDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        schedulerService = mock(SchedulerService.class);
        invoker = mock(ScheduleInvoker.class);
        sqsService = mock(SqsService.class);

        dispatcher = new ScheduleDispatcher(schedulerService, invoker, sqsService, config(),
                new RegionResolver("us-east-1", "000000000000"), time.scheduler(), time.clock());
    }

    private static EmulatorConfig config() {
        EmulatorConfig.SchedulerServiceConfig schedulerCfg = mock(EmulatorConfig.SchedulerServiceConfig.class);
        when(schedulerCfg.enabled()).thenReturn(true);
        when(schedulerCfg.invocationEnabled()).thenReturn(true);
        when(schedulerCfg.tickIntervalSeconds()).thenReturn(10L);
        EmulatorConfig.ServicesConfig servicesCfg = mock(EmulatorConfig.ServicesConfig.class);
        when(servicesCfg.scheduler()).thenReturn(schedulerCfg);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.services()).thenReturn(servicesCfg);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        return config;
    }

    private Schedule newSchedule(String name, String expression, String state) {
        Schedule s = new Schedule();
        s.setName(name);
        s.setGroupName("default");
        s.setArn(ARN_PREFIX + name);
        s.setState(state);
        s.setScheduleExpression(expression);
        Target target = new Target();
        target.setArn(SQS_TARGET_ARN);
        target.setRoleArn("arn:aws:iam::000000000000:role/test");
        target.setInput(TARGET_INPUT);
        s.setTarget(target);
        s.setCreationDate(Instant.parse("2026-04-21T09:00:00Z"));
        return s;
    }

    private Schedule failingSchedule(String name, String expression, RetryPolicy retryPolicy) {
        Schedule s = newSchedule(name, expression, "ENABLED");
        s.getTarget().setRetryPolicy(retryPolicy);
        s.getTarget().setDeadLetterConfig(new DeadLetterConfig(DLQ_TARGET_ARN));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));
        doThrow(new RuntimeException("target unavailable")).when(invoker)
                .invoke(eq(s), any(), any(), anyInt());
        when(invoker.materializeRequest(eq(s), any(), any(), anyInt())).thenReturn(TARGET_REQUEST);
        return s;
    }

    private void tickEveryTenSeconds(String start, int ticks) {
        Instant first = Instant.parse(start);
        for (int i = 0; i < ticks; i++) {
            dispatcher.tick(first.plusSeconds(10L * i));
        }
    }

    private List<Map<String, MessageAttributeValue>> deadLetters(int count) {
        ArgumentCaptor<Map<String, MessageAttributeValue>> attributes = ArgumentCaptor.captor();
        verify(sqsService, times(count)).sendMessage(eq(DLQ_QUEUE_URL), eq(TARGET_REQUEST), isNull(),
                isNull(), isNull(), attributes.capture(), eq("eu-central-1"));
        return attributes.getAllValues();
    }

    private static String attribute(Map<String, MessageAttributeValue> attributes, String name) {
        MessageAttributeValue value = attributes.get(name);
        assertNotNull(value, name);
        assertEquals("String", value.getDataType(), name);
        return value.getStringValue();
    }

    @Test
    void dispatchesAtTheFirstTickAfterTheScheduleIsDue() {
        Schedule schedule = newSchedule("timed", "at(2026-04-21T09:18:00)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));
        dispatcher.onStart(null);

        time.advance(Duration.ofSeconds(9));
        verifyNoInteractions(schedulerService);
        time.advance(Duration.ofSeconds(1));
        verify(schedulerService).listAllSchedules();
        verifyNoInteractions(invoker);

        time.advance(Duration.ofSeconds(9));
        verify(schedulerService).listAllSchedules();
        verifyNoInteractions(invoker);
        time.advance(Duration.ofSeconds(1));
        verify(schedulerService, times(2)).listAllSchedules();
        verify(invoker).invoke(eq(schedule), eq(Instant.parse("2026-04-21T09:18:00Z")), anyString(), eq(1));
    }

    @Test
    void deliversADueOneTimeScheduleAfterAFailedScan() {
        Instant scheduledTime = Instant.parse("2026-04-21T09:17:50Z");
        Schedule schedule = newSchedule("recover", "at(2026-04-21T09:17:50)", "ENABLED");
        when(schedulerService.listAllSchedules())
                .thenThrow(new IllegalStateException("schedule store unavailable"))
                .thenReturn(List.of(schedule));
        dispatcher.onStart(null);

        time.advance(Duration.ofSeconds(10));
        verify(schedulerService).listAllSchedules();
        verifyNoInteractions(invoker);

        time.advance(Duration.ofSeconds(10));
        verify(invoker).invoke(eq(schedule), eq(scheduledTime), anyString(), eq(1));
    }

    @Test
    void resetPausesScansAndClearsPendingRetries() {
        Schedule schedule = failingSchedule("reset", "at(2026-04-21T09:17:50)", new RetryPolicy(3600, 1));
        dispatcher.onStart(null);
        time.advance(Duration.ofSeconds(10));
        verify(invoker).invoke(eq(schedule), any(), anyString(), eq(1));

        dispatcher.beforeReset();
        time.advance(Duration.ofSeconds(60));
        verify(schedulerService).listAllSchedules();
        dispatcher.clear();
        dispatcher.afterReset();

        time.advance(Duration.ofSeconds(10));
        verify(schedulerService, times(2)).listAllSchedules();
        verify(invoker, never()).invoke(eq(schedule), any(), anyString(), eq(2));
    }

    @Test
    void productionConstructorDispatchesADueScheduleOnTick() {
        Schedule schedule = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));
        ScheduleDispatcher productionDispatcher = new ScheduleDispatcher(schedulerService, invoker, sqsService,
                config(), new RegionResolver("us-east-1", "000000000000"));

        try {
            productionDispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
            verify(invoker).invoke(eq(schedule), eq(Instant.parse("2026-04-21T09:17:54Z")), anyString(), eq(1));
        } finally {
            productionDispatcher.onStop(null);
        }
    }

    @Test
    void skipsAtScheduleBeforeFireTime() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:17:00Z"));

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void firesAtOnlyOncePerSchedule() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:20:00Z"));

        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());
    }

    // Catches: a restart firing a one-time schedule again, because whether it had fired lived only
    // in the dispatcher's memory. A new dispatcher stands in for the restarted process.
    @Test
    void anAtScheduleStoredAsFiredDoesNotFireAgainAfterARestart() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        s.setLastFiredAt(Instant.parse("2026-04-21T09:18:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T10:00:00Z"));

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void anAtScheduleUpdatedToALaterTimeFiresAgainAtThatTime() {
        Schedule s = newSchedule("at1", "at(2026-04-21T11:00:00)", "ENABLED");
        s.setLastFiredAt(Instant.parse("2026-04-21T09:18:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T10:59:50Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T11:00:00Z"));

        verify(invoker, times(1)).invoke(eq(s), eq(Instant.parse("2026-04-21T11:00:00Z")), any(), anyInt());
    }

    // Catches: every rate schedule firing an immediate catch-up after a restart, since its next fire
    // fell back to its creation date when the last fire was forgotten.
    @Test
    void aRateScheduleResumesOneIntervalAfterItsStoredLastFire() {
        Schedule s = newSchedule("r1", "rate(1 hour)", "ENABLED");
        s.setLastFiredAt(Instant.parse("2026-04-21T12:00:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T12:30:00Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T13:00:00Z"));

        verify(invoker, times(1)).invoke(eq(s), eq(Instant.parse("2026-04-21T13:00:00Z")), any(), anyInt());
    }

    @Test
    void aCronScheduleResumesAtTheNextOccurrenceAfterItsStoredLastFire() {
        Schedule s = newSchedule("c1", "cron(0 * * * ? *)", "ENABLED");
        s.setLastFiredAt(Instant.parse("2026-04-21T12:00:05Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T12:30:00Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T13:00:00Z"));

        verify(invoker, times(1)).invoke(eq(s), eq(Instant.parse("2026-04-21T13:00:00Z")), any(), anyInt());
    }

    @Test
    void aFireIsRecordedInTheStoredSchedule() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(schedulerService).recordFire(eq(s), any(), eq(Instant.parse("2026-04-21T09:18:00Z")));
    }

    @Test
    void deletesAtScheduleWhenActionAfterCompletionIsDelete() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        s.setActionAfterCompletion("DELETE");
        s.setAccountId("000000000000");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(schedulerService, times(1)).deleteScheduleForAccount("000000000000", "at1", "default", "eu-central-1");
    }

    @Test
    void leavesAtScheduleInPlaceWhenActionAfterCompletionIsNotDelete() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        s.setActionAfterCompletion("NONE");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(schedulerService, never()).deleteSchedule(anyString(), anyString(), anyString());
    }

    @Test
    void skipsDisabledSchedules() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "DISABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void skipsBeforeStartDate() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        s.setStartDate(Instant.parse("2026-04-22T00:00:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void skipsAfterEndDate() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        s.setEndDate(Instant.parse("2026-04-21T09:17:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void rateWithoutStartDateFiresAtCreationThenWaitsAnInterval() {
        Schedule schedule = newSchedule("immediate-rate", "rate(5 minutes)", "ENABLED");
        Instant firstFire = schedule.getCreationDate();
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));

        dispatcher.tick(firstFire.minusSeconds(1));
        verifyNoInteractions(invoker);
        dispatcher.tick(firstFire);
        dispatcher.tick(firstFire.plusSeconds(299));
        verify(invoker).invoke(eq(schedule), eq(firstFire), any(), anyInt());
        dispatcher.tick(firstFire.plusSeconds(300));
        verify(invoker).invoke(eq(schedule), eq(firstFire.plusSeconds(300)), any(), anyInt());
        verify(invoker, times(2)).invoke(eq(schedule), any(), any(), anyInt());
    }

    @Test
    void rateWithFutureStartDateFiresAtStartDate() {
        Schedule schedule = newSchedule("future-rate", "rate(10 minutes)", "ENABLED");
        Instant start = schedule.getCreationDate().plusSeconds(60);
        schedule.setStartDate(start);
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));

        dispatcher.tick(start.minusSeconds(1));
        verifyNoInteractions(invoker);
        dispatcher.tick(start.plusSeconds(5));
        verify(invoker).invoke(eq(schedule), eq(start), any(), anyInt());
        dispatcher.tick(start.plusSeconds(604));
        verify(invoker, times(1)).invoke(eq(schedule), any(), any(), anyInt());
        dispatcher.tick(start.plusSeconds(605));
        verify(invoker).invoke(eq(schedule), eq(start.plusSeconds(605)), any(), anyInt());
    }

    @Test
    void rateUsesUpdatedStartDateBeforeFirstFire() {
        Schedule schedule = newSchedule("updated-rate", "rate(10 minutes)", "ENABLED");
        Instant start = schedule.getCreationDate().plusSeconds(60);
        schedule.setStartDate(start);
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));
        dispatcher.tick(start.minusSeconds(1));
        schedule.setStartDate(start.plusSeconds(60));

        dispatcher.tick(start);
        verifyNoInteractions(invoker);
        dispatcher.tick(start.plusSeconds(60));
        verify(invoker).invoke(eq(schedule), eq(start.plusSeconds(60)), any(), anyInt());
    }

    @Test
    void rateWithoutCreationDateFiresOnlyOnceAtFirstTick() {
        Schedule schedule = newSchedule("missing-creation", "rate(5 minutes)", "ENABLED");
        schedule.setCreationDate(null);
        Instant now = Instant.parse("2026-04-21T09:00:00Z");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));

        dispatcher.tick(now);
        dispatcher.tick(now.plusSeconds(1));
        verify(invoker).invoke(eq(schedule), eq(now), any(), anyInt());
        verify(invoker, times(1)).invoke(eq(schedule), any(), any(), anyInt());
    }

    @Test
    void ratesKeepIntervalFromActualDispatchTime() {
        Schedule s = newSchedule("rate1", "rate(5 minutes)", "ENABLED");
        s.setCreationDate(Instant.parse("2026-04-21T09:00:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:04:00Z"));
        verify(invoker).invoke(eq(s), eq(s.getCreationDate()), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:06:00Z"));
        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:11:01Z"));
        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
    }

    @Test
    void firesPreviouslyPersistedWeekRateSchedule() {
        Schedule schedule = newSchedule("legacy-weekly", "rate(1 week)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(schedule));

        dispatcher.tick(schedule.getCreationDate());
        verify(invoker).invoke(eq(schedule), eq(schedule.getCreationDate()), any(), anyInt());
        clearInvocations(invoker);
        dispatcher.tick(Instant.parse("2026-04-28T08:59:59Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());

        Instant firstFire = Instant.parse("2026-04-28T09:00:00Z");
        dispatcher.tick(firstFire);
        verify(invoker).invoke(eq(schedule), eq(firstFire), any(), anyInt());

        Instant secondFire = firstFire.plusSeconds(7 * 24 * 60 * 60);
        dispatcher.tick(secondFire);
        verify(invoker).invoke(eq(schedule), eq(secondFire), any(), anyInt());
    }

    @Test
    void rateWithTimezoneStillUsesElapsedHoursAcrossSpringForward() {
        Schedule s = newSchedule("rate-dst", "rate(1 day)", "ENABLED");
        s.setScheduleExpressionTimezone("America/Los_Angeles");
        s.setCreationDate(Instant.parse("2026-03-07T10:30:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(s.getCreationDate());
        verify(invoker).invoke(eq(s), eq(s.getCreationDate()), any(), anyInt());
        clearInvocations(invoker);
        dispatcher.tick(Instant.parse("2026-03-08T09:30:00Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-03-08T10:30:00Z"));
        verify(invoker).invoke(eq(s), eq(Instant.parse("2026-03-08T10:30:00Z")), any(), anyInt());
    }

    @Test
    void cronWithTimezoneDispatchesAtLocalTime() {
        Schedule s = newSchedule("cron-local", "cron(30 8 * * ? *)", "ENABLED");
        s.setScheduleExpressionTimezone("America/Los_Angeles");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T15:29:00Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T15:30:00Z"));
        verify(invoker).invoke(eq(s), eq(Instant.parse("2026-04-21T15:30:00Z")), any(), anyInt());
    }

    @Test
    void cronWithoutTimezoneDefaultsToUtc() {
        Schedule s = newSchedule("cron-utc", "cron(30 10 * * ? *)", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T10:29:00Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T10:30:00Z"));
        verify(invoker).invoke(eq(s), eq(Instant.parse("2026-04-21T10:30:00Z")), any(), anyInt());
    }

    @Test
    void recurringScheduleRespectsInclusiveStartAndEndDates() {
        Schedule s = newSchedule("bounded", "cron(0 10 * * ? *)", "ENABLED");
        s.setStartDate(Instant.parse("2026-04-21T10:00:00Z"));
        s.setEndDate(Instant.parse("2026-04-22T10:00:00Z"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:59:59Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T10:00:00Z"));
        dispatcher.tick(Instant.parse("2026-04-22T10:00:00Z"));
        dispatcher.tick(Instant.parse("2026-04-23T10:00:00Z"));
        verify(invoker).invoke(eq(s), eq(Instant.parse("2026-04-21T10:00:00Z")), any(), anyInt());
        verify(invoker).invoke(eq(s), eq(Instant.parse("2026-04-22T10:00:00Z")), any(), anyInt());
        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
    }

    @Test
    void disabledRecurringScheduleNeverDispatches() {
        Schedule s = newSchedule("disabled-cron", "cron(0 10 * * ? *)", "DISABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T10:00:00Z"));
        dispatcher.tick(Instant.parse("2026-04-22T10:00:00Z"));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void unsupportedExpressionIsSkippedNotThrown() {
        Schedule s = newSchedule("weird", "every 5 minutes", "ENABLED");
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        assertDoesNotThrow(() -> dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z")));
        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void missingTargetIsSkipped() {
        Schedule s = newSchedule("at1", "at(2026-04-21T09:17:54)", "ENABLED");
        s.setTarget(null);
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
    }

    @Test
    void successfulDeliveryIsNotRetriedOrDeadLettered() {
        Schedule s = newSchedule("delivered", "at(2026-04-21T09:17:54)", "ENABLED");
        s.getTarget().setDeadLetterConfig(new DeadLetterConfig(DLQ_TARGET_ARN));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));

        tickEveryTenSeconds("2026-04-21T09:18:00Z", 3);

        verify(invoker, times(1)).invoke(eq(s), eq(Instant.parse("2026-04-21T09:17:54Z")), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    @Test
    void disabledScheduleIsNeitherInvokedNorDeadLettered() {
        Schedule s = failingSchedule("disabled", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 0));
        s.setState("DISABLED");

        tickEveryTenSeconds("2026-04-21T09:18:00Z", 3);

        verify(invoker, never()).invoke(any(), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    @Test
    void retriesFailedInvocationUntilMaximumRetryAttempts() {
        Schedule s = newSchedule("retry", "at(2026-04-21T09:17:54)", "ENABLED");
        s.getTarget().setRetryPolicy(new RetryPolicy(3600, 1));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s));
        doThrow(new RuntimeException("target unavailable")).when(invoker)
                .invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:21:00Z"));

        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
    }

    @Test
    void eachRetryGetsItsOwnExecutionIdAndAnIncrementingAttemptNumber() {
        Schedule s = failingSchedule("attempts", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 1));
        Instant scheduledAt = Instant.parse("2026-04-21T09:17:54Z");

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));

        ArgumentCaptor<String> executionIds = ArgumentCaptor.captor();
        ArgumentCaptor<Integer> attempts = ArgumentCaptor.captor();
        verify(invoker, times(2)).invoke(eq(s), eq(scheduledAt), executionIds.capture(), attempts.capture());
        assertEquals(List.of(1, 2), attempts.getAllValues());
        String firstExecutionId = executionIds.getAllValues().get(0);
        String retryExecutionId = executionIds.getAllValues().get(1);
        assertTrue(firstExecutionId.matches(UUID_PATTERN), firstExecutionId);
        assertTrue(retryExecutionId.matches(UUID_PATTERN), retryExecutionId);
        assertNotEquals(firstExecutionId, retryExecutionId);
        verify(invoker).materializeRequest(s, scheduledAt, firstExecutionId, 1);
        verify(invoker).materializeRequest(s, scheduledAt, retryExecutionId, 2);
        assertEquals(retryExecutionId, attribute(deadLetters(1).get(0), "EXECUTION_ID"));
    }

    @Test
    void doesNotRetryUntilTheCappedBackoffIsDue() {
        Schedule s = failingSchedule("backoff", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 2));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:18:59Z"));
        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:20:59Z"));
        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
        dispatcher.tick(Instant.parse("2026-04-21T09:21:00Z"));
        verify(invoker, times(3)).invoke(eq(s), any(), any(), anyInt());
    }

    @Test
    void appliesAwsDefaultRetryPolicyWhenTargetHasNone() {
        Schedule s = failingSchedule("no-policy", "at(2026-04-21T09:17:54)", null);

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));

        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    @Test
    void missingMaximumEventAgeDefaultsToOneDay() {
        Schedule s = failingSchedule("default-age", "at(2026-04-21T09:17:54)", new RetryPolicy(null, 1));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T11:18:00Z"));

        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
        Map<String, MessageAttributeValue> attributes = deadLetters(1).get(0);
        assertEquals("MaximumRetryAttempts", attribute(attributes, "EXHAUSTED_RETRY_CONDITION"));
        assertEquals("1", attribute(attributes, "RETRY_ATTEMPTS"));
    }

    @Test
    void retriesStopAtMaximumEventAgeAfterFailedAttempts() {
        Schedule s = failingSchedule("max-age", "at(2026-04-21T09:17:54)", new RetryPolicy(60, null));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:21:00Z"));

        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());
        Map<String, MessageAttributeValue> attributes = deadLetters(1).get(0);
        assertEquals("MaximumEventAgeInSeconds", attribute(attributes, "EXHAUSTED_RETRY_CONDITION"));
        assertEquals("0", attribute(attributes, "RETRY_ATTEMPTS"));
    }

    @Test
    void sendsExhaustedOccurrenceToDeadLetterQueueWithSchedulerAttributes() {
        Schedule s = failingSchedule("dead-letter", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 2));
        doThrow(new AwsException("ThrottlingException", "Rate exceeded", 400))
                .when(invoker).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:21:00Z"));

        verify(invoker, times(3)).invoke(eq(s), any(), any(), anyInt());
        Map<String, MessageAttributeValue> attributes = deadLetters(1).get(0);
        assertEquals(10, attributes.size());
        assertEquals("false", attribute(attributes, "CONTAINS_INVALID_PAYLOAD"));
        assertEquals("ThrottlingException", attribute(attributes, "ERROR_CODE"));
        assertEquals("Rate exceeded", attribute(attributes, "ERROR_MESSAGE"));
        assertFalse(attribute(attributes, "EXECUTION_ID").isBlank());
        assertEquals("MaximumRetryAttempts", attribute(attributes, "EXHAUSTED_RETRY_CONDITION"));
        assertEquals("false", attribute(attributes, "IS_PAYLOAD_TRUNCATED"));
        assertEquals("2", attribute(attributes, "RETRY_ATTEMPTS"));
        assertEquals("2026-04-21T09:17:54Z", attribute(attributes, "SCHEDULED_TIME"));
        assertEquals(s.getArn(), attribute(attributes, "SCHEDULE_ARN"));
        assertEquals(SQS_TARGET_ARN, attribute(attributes, "TARGET_ARN"));
        verify(invoker, never()).invoke(argThat(schedule -> DLQ_TARGET_ARN.equals(schedule.getTarget().getArn())), any());
    }

    private Map<String, MessageAttributeValue> deadLetterWithEmptyBody() {
        ArgumentCaptor<Map<String, MessageAttributeValue>> attributes = ArgumentCaptor.captor();
        verify(sqsService).sendMessage(eq(DLQ_QUEUE_URL), eq("{}"), isNull(), isNull(), isNull(),
                attributes.capture(), eq("eu-central-1"));
        return attributes.getValue();
    }

    @Test
    void aTargetRefusingTheCharactersSendsAnEmptyInvalidPayload() {
        Schedule s = failingSchedule("invalid-characters", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 2));
        doThrow(new AwsException("InvalidMessageContents", "Invalid binary character '#x1'", 400))
                .when(invoker).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        Map<String, MessageAttributeValue> attributes = deadLetterWithEmptyBody();
        assertEquals("true", attribute(attributes, "CONTAINS_INVALID_PAYLOAD"));
        assertEquals("true", attribute(attributes, "IS_PAYLOAD_TRUNCATED"));
        assertEquals("InvalidMessageContents", attribute(attributes, "ERROR_CODE"));
    }

    @Test
    void aRequestSqsWouldRefuseSendsAnEmptyInvalidPayload() {
        Schedule s = failingSchedule("refused-body", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 2));
        doThrow(new AwsException("ResourceNotFoundException", "missing", 404))
                .when(invoker).invoke(eq(s), any(), any(), anyInt());
        when(invoker.materializeRequest(eq(s), any(), any(), anyInt())).thenReturn("{\"Message\":\"a\ufffe\"}");

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        Map<String, MessageAttributeValue> attributes = deadLetterWithEmptyBody();
        assertEquals("true", attribute(attributes, "CONTAINS_INVALID_PAYLOAD"));
        assertEquals("true", attribute(attributes, "IS_PAYLOAD_TRUNCATED"));
        assertEquals("ResourceNotFoundException", attribute(attributes, "ERROR_CODE"));
    }

    @ParameterizedTest
    @CsvSource({"AWS.SimpleQueueService.NonExistentQueue,400", "AccessDenied,403", "ResourceNotFoundException,404"})
    void aRefusalGoesToTheDeadLetterQueueWithoutRetriesOrACondition(String errorCode, int status) {
        Schedule s = failingSchedule("refused", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 2));
        doThrow(new AwsException(errorCode, "refused", status)).when(invoker).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:21:00Z"));

        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());
        Map<String, MessageAttributeValue> attributes = deadLetters(1).get(0);
        assertEquals(9, attributes.size());
        assertFalse(attributes.containsKey("EXHAUSTED_RETRY_CONDITION"));
        assertEquals(errorCode, attribute(attributes, "ERROR_CODE"));
        assertEquals("0", attribute(attributes, "RETRY_ATTEMPTS"));
    }

    @Test
    void aRefusalWithNoRetriesAllowedIsExhaustedByMaximumRetryAttempts() {
        Schedule s = failingSchedule("refused-at-once", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 0));
        doThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                "The specified queue does not exist.", 400)).when(invoker).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        Map<String, MessageAttributeValue> attributes = deadLetters(1).get(0);
        assertEquals("MaximumRetryAttempts", attribute(attributes, "EXHAUSTED_RETRY_CONDITION"));
        assertEquals("0", attribute(attributes, "RETRY_ATTEMPTS"));
    }

    @ParameterizedTest
    @CsvSource({"ThrottlingException,400", "TooManyRequestsException,429",
            "ActiveStatementsExceededException,400", "ProvisionedThroughputExceededException,400",
            "ServiceUnavailable,503"})
    void throttlingAndServerErrorsAreRetried(String errorCode, int status) {
        Schedule s = failingSchedule("retried", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 2));
        doThrow(new AwsException(errorCode, "busy", status)).when(invoker).invoke(eq(s), any(), any(), anyInt());

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));

        verify(invoker, times(2)).invoke(eq(s), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    /** AWS sends the dead-letter message as the execution role: one the role may not send leaves the queue empty. */
    @Test
    void aDeadLetterTheExecutionRoleMayNotSendIsNotSent() {
        Schedule s = failingSchedule("dlq-refused", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 0));
        when(invoker.deadLetterRefusal(eq(s), eq(DLQ_QUEUE_URL), eq(TARGET_REQUEST), eq("eu-central-1")))
                .thenReturn(Optional.of("User: x is not authorized to perform: sqs:SendMessage"));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verifyNoInteractions(sqsService);
    }

    @Test
    void aDeadLetterTheExecutionRoleMaySendIsSent() {
        Schedule s = failingSchedule("dlq-allowed", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 0));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(invoker).deadLetterRefusal(eq(s), eq(DLQ_QUEUE_URL), eq(TARGET_REQUEST), eq("eu-central-1"));
        assertEquals(1, deadLetters(1).size());
    }

    /** Another account's queue is asked for as that account's, in its Region, where only its queue policy allows it. */
    @Test
    void aDeadLetterQueueOfAnotherAccountIsCheckedAsThatAccountsQueue() {
        Schedule s = failingSchedule("dlq-foreign", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 0));
        s.getTarget().setDeadLetterConfig(new DeadLetterConfig("arn:aws:sqs:eu-west-1:111122223333:foreign"));
        when(invoker.deadLetterRefusal(any(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("no queue policy allows it"));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(invoker).deadLetterRefusal(eq(s), eq("http://localhost:4566/111122223333/foreign"),
                eq(TARGET_REQUEST), eq("eu-west-1"));
        verifyNoInteractions(sqsService);
    }

    /**
     * A dead letter that cannot even be checked is logged as one that could not be sent: the occurrence is resolved all
     * the same, so an at schedule set to be deleted after completion is deleted.
     */
    @Test
    void aDeadLetterWhoseCheckThrowsStillResolvesTheOccurrence() {
        Schedule s = failingSchedule("dlq-check-throws", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 0));
        s.setActionAfterCompletion("DELETE");
        s.setAccountId("000000000000");
        when(invoker.deadLetterRefusal(any(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("policy unavailable"));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));

        verify(schedulerService).deleteScheduleForAccount("000000000000", "dlq-check-throws", "default",
                "eu-central-1");
        verifyNoInteractions(sqsService);
    }

    @Test
    void skipsDeadLetterArnsThatAreNotStandardSqsQueues() {
        Schedule fifo = newSchedule("fifo-dlq", "at(2026-04-21T09:17:54)", "ENABLED");
        fifo.getTarget().setRetryPolicy(new RetryPolicy(3600, 0));
        fifo.getTarget().setDeadLetterConfig(new DeadLetterConfig(DLQ_TARGET_ARN + ".fifo"));
        Schedule topic = newSchedule("sns-dlq", "at(2026-04-21T09:17:54)", "ENABLED");
        topic.getTarget().setRetryPolicy(new RetryPolicy(3600, 0));
        topic.getTarget().setDeadLetterConfig(new DeadLetterConfig("arn:aws:sns:eu-central-1:000000000000:dead-letter"));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(fifo, topic));
        doThrow(new RuntimeException("target unavailable")).when(invoker).invoke(any(), any(), any(), anyInt());

        tickEveryTenSeconds("2026-04-21T09:18:00Z", 2);

        verify(invoker, times(2)).invoke(any(), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    @Test
    void failingRateOccurrenceDoesNotBlockNextOccurrence() {
        Schedule s = failingSchedule("rate-retry", "rate(5 minutes)", new RetryPolicy(3600, 1));

        dispatcher.tick(Instant.parse("2026-04-21T09:05:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:10:00Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:12:00Z"));

        verify(invoker, times(4)).invoke(eq(s), any(), any(), anyInt());
        List<Map<String, MessageAttributeValue>> deadLetters = deadLetters(2);
        assertEquals("2026-04-21T09:00:00Z", attribute(deadLetters.get(0), "SCHEDULED_TIME"));
        assertEquals("2026-04-21T09:10:00Z", attribute(deadLetters.get(1), "SCHEDULED_TIME"));
        assertNotEquals(attribute(deadLetters.get(0), "EXECUTION_ID"), attribute(deadLetters.get(1), "EXECUTION_ID"));
    }

    @Test
    void deletesAtScheduleOnlyAfterRetriedDeliverySucceeds() {
        Schedule s = failingSchedule("at-delete", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 1));
        s.setActionAfterCompletion("DELETE");
        s.setAccountId("000000000000");
        when(invoker.invoke(eq(s), any(), any(), anyInt()))
                .thenThrow(new RuntimeException("target unavailable"))
                .thenReturn(TARGET_REQUEST);

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        verify(schedulerService, never()).deleteScheduleForAccount(anyString(), anyString(), anyString(), anyString());

        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        verify(schedulerService, times(1)).deleteScheduleForAccount("000000000000", "at-delete", "default", "eu-central-1");
        verifyNoInteractions(sqsService);
    }

    @Test
    void deletesAtScheduleAfterOccurrenceIsExhausted() {
        Schedule s = failingSchedule("at-exhausted", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 1));
        s.setActionAfterCompletion("DELETE");
        s.setAccountId("000000000000");

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        verify(schedulerService, never()).deleteScheduleForAccount(anyString(), anyString(), anyString(), anyString());

        dispatcher.tick(Instant.parse("2026-04-21T09:19:00Z"));
        verify(schedulerService, times(1)).deleteScheduleForAccount("000000000000", "at-exhausted", "default", "eu-central-1");
        deadLetters(1);
    }

    @Test
    void disablingScheduleMidRetryDropsPendingRetry() {
        Schedule s = failingSchedule("disable-mid-retry", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 3));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        s.setState("DISABLED");
        dispatcher.tick(Instant.parse("2026-04-21T09:18:10Z"));
        s.setState("ENABLED");
        dispatcher.tick(Instant.parse("2026-04-21T09:18:20Z"));

        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    @Test
    void deletingScheduleMidRetryDropsPendingRetry() {
        Schedule s = failingSchedule("delete-mid-retry", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 3));
        when(schedulerService.listAllSchedules()).thenReturn(List.of(s), List.of(), List.of(s));

        tickEveryTenSeconds("2026-04-21T09:18:00Z", 3);

        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }

    @Test
    void updatingScheduleMidRetryDropsPendingRetry() {
        Schedule s = failingSchedule("update-mid-retry", "at(2026-04-21T09:17:54)", new RetryPolicy(3600, 3));
        s.setLastModificationDate(Instant.parse("2026-04-21T09:00:00Z"));

        dispatcher.tick(Instant.parse("2026-04-21T09:18:00Z"));
        s.setLastModificationDate(Instant.parse("2026-04-21T09:18:05Z"));
        dispatcher.tick(Instant.parse("2026-04-21T09:18:10Z"));

        verify(invoker, times(1)).invoke(eq(s), any(), any(), anyInt());
        verifyNoInteractions(sqsService);
    }
}
