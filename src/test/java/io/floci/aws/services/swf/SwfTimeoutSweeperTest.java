package io.floci.aws.services.swf;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.ServicesConfig;
import io.floci.aws.config.EmulatorConfig.SwfServiceConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.swf.SwfService.Decision;
import io.floci.aws.services.swf.SwfService.StartWorkflowExecutionRequest;
import io.floci.aws.services.swf.model.SwfDecisionTask;
import io.floci.aws.services.swf.model.SwfHistoryEvent;
import io.floci.aws.services.swf.model.SwfWorkflowType;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.TestTime;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * The sweep interval reaches {@code scheduleWithFixedDelay}, which rejects a non-positive
 * delay. Because the schedule happens in a {@link StartupEvent} observer, an
 * IllegalArgumentException there stops the whole emulator from becoming ready, so a
 * misconfigured interval must not be passed through unchecked.
 */
class SwfTimeoutSweeperTest {

    @Test
    void nonPositiveConfiguredIntervalUsesTheDefaultSweepPeriod() {
        for (long interval : new long[] {0L, -1L, Long.MIN_VALUE}) {
            assertSweepPeriod(interval, Duration.ofSeconds(1));
        }
    }

    @Test
    void positiveConfiguredIntervalSetsTheFirstAndSubsequentSweeps() {
        assertSweepPeriod(30L, Duration.ofSeconds(30));
    }

    @Test
    void timerExpiringBetweenSweepsFiresOnTheNextSweep() {
        TestTime time = TestTime.create();
        String region = "us-east-1";
        String account = "000000000000";
        String domain = "timer-domain";
        String workflowId = "timer-workflow";
        SwfService service = new SwfService(new InMemoryStorageFactory(account),
                new RegionResolver(region, account), time.clock(), mock(LambdaInvoker.class));
        SwfTimeoutSweeper sweeper = new SwfTimeoutSweeper(service, configWithInterval(2L), time.scheduler());
        sweeper.onStart(new StartupEvent());
        String runId = startWorkflow(service, region, domain, workflowId);
        SwfDecisionTask task = service.pollForDecisionTask(region, domain, "decisions", "decider").orElseThrow();
        Decision timer = new Decision("StartTimer", Map.of("timerId", "reminder", "startToFireTimeout", "3"));
        service.respondDecisionTaskCompleted(task.getTaskToken(), List.of(timer), null);

        // The timer is due at three seconds, between the sweeps at two and four seconds.
        time.advance(Duration.ofSeconds(4).minusMillis(1));
        SwfHistoryEvent started = service.getWorkflowExecutionHistory(region, domain, workflowId, runId, false)
                .getLast();
        assertEquals("TimerStarted", started.getEventType());
        assertEquals(1, service.openTimerCount(service.describeWorkflowExecution(region, domain, workflowId, runId)));

        time.advance(Duration.ofMillis(1));
        List<SwfHistoryEvent> fired = service.getWorkflowExecutionHistory(region, domain, workflowId, runId, false)
                .stream().filter(event -> event.getEventType().equals("TimerFired")).toList();
        assertEquals(1, fired.size());
        SwfHistoryEvent firedEvent = fired.getFirst();
        assertEquals("reminder", firedEvent.getAttributes().get("timerId"));
        assertEquals(started.getEventId(), firedEvent.getAttributes().get("startedEventId"));
        assertEquals(0, service.openTimerCount(service.describeWorkflowExecution(region, domain, workflowId, runId)));
    }

    private static String startWorkflow(SwfService service, String region, String domain, String workflowId) {
        service.registerDomain(domain, "timer test", "7", Map.of(), region);
        SwfWorkflowType type = new SwfWorkflowType();
        type.setName("TimerWorkflow");
        type.setVersion("1");
        service.registerWorkflowType(region, domain, type);
        return service.startWorkflowExecution(new StartWorkflowExecutionRequest(region, domain, workflowId,
                type.getName(), type.getVersion(), "decisions", null, null, "300", "10", "TERMINATE", null, null));
    }

    private static void assertSweepPeriod(long configuredSeconds, Duration expectedPeriod) {
        TestTime time = TestTime.create();
        SwfService service = mock(SwfService.class);
        SwfTimeoutSweeper sweeper = new SwfTimeoutSweeper(service, configWithInterval(configuredSeconds),
                time.scheduler());
        sweeper.onStart(new StartupEvent());

        time.advance(expectedPeriod.minusMillis(1));
        verify(service, never()).sweep();
        time.advance(Duration.ofMillis(1));
        verify(service).sweep();
        time.advance(expectedPeriod.minusMillis(1));
        verify(service).sweep();
        time.advance(Duration.ofMillis(1));
        verify(service, times(2)).sweep();
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, false"})
    void disablingTheServiceOrTheTimeoutSweepLeavesTheExecutorIdle(boolean serviceEnabled, boolean sweepEnabled) {
        EmulatorConfig config = configWithInterval(1L);
        SwfServiceConfig swf = config.services().swf();
        doReturn(serviceEnabled).when(swf).enabled();
        doReturn(sweepEnabled).when(swf).timeoutSweepEnabled();
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        SwfTimeoutSweeper sweeper = new SwfTimeoutSweeper(mock(SwfService.class), config, executor);

        sweeper.onStart(new StartupEvent());

        verifyNoInteractions(executor);
    }

    @Test
    void productionWorkerSweepsAndTerminatesOnShutdown() throws Exception {
        SwfService service = mock(SwfService.class);
        CompletableFuture<Thread> firstSweep = new CompletableFuture<>();
        doAnswer(invocation -> {
            firstSweep.complete(Thread.currentThread());
            return null;
        }).when(service).sweep();
        SwfTimeoutSweeper sweeper = new SwfTimeoutSweeper(service, configWithInterval(1L));
        Thread worker;
        try {
            sweeper.onStart(new StartupEvent());
            worker = firstSweep.get(10, TimeUnit.SECONDS);
            assertTrue(worker.isDaemon(), "the timeout sweeper must not hold the JVM open");
        } finally {
            sweeper.onStop(new ShutdownEvent());
        }
        assertTrue(worker.join(Duration.ofSeconds(10)), "the timeout sweep worker must terminate on shutdown");
    }

    @Test
    void scheduledTickContinuesAfterServiceFailure() {
        SwfService service = mock(SwfService.class);
        doThrow(new IllegalStateException("storage temporarily unavailable")).doNothing().when(service).sweep();
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        SwfTimeoutSweeper sweeper = new SwfTimeoutSweeper(service, configWithInterval(1L), executor);
        sweeper.onStart(new StartupEvent());

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(executor).scheduleWithFixedDelay(task.capture(), eq(1L), eq(1L), eq(TimeUnit.SECONDS));
        Runnable scheduledTick = task.getValue();
        assertDoesNotThrow(scheduledTick::run);
        scheduledTick.run();
        verify(service, times(2)).sweep();
    }

    @Test
    void configFixtureRejectsOtherServicePaths() {
        EmulatorConfig config = configWithInterval(30L);

        AssertionError otherService = assertThrows(AssertionError.class, () -> config.services().ecs());
        assertTrue(otherService.getMessage().contains("ecs"));
        assertThrows(AssertionError.class, () -> config.services().rds());
    }

    private static EmulatorConfig configWithInterval(long intervalSeconds) {
        EmulatorConfig config = configView(EmulatorConfig.class);
        ServicesConfig services = configView(ServicesConfig.class);
        SwfServiceConfig swf = configView(SwfServiceConfig.class);
        doReturn(services).when(config).services();
        doReturn(swf).when(services).swf();
        doReturn(true).when(swf).enabled();
        doReturn(true).when(swf).timeoutSweepEnabled();
        doReturn(intervalSeconds).when(swf).timeoutSweepIntervalSeconds();
        return config;
    }

    private static <T> T configView(Class<T> configType) {
        return mock(configType, invocation -> {
            throw new AssertionError("Unexpected configuration access: " + invocation.getMethod());
        });
    }
}
