package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the race between an in-flight cron tick and a concurrent DeleteRule/DisableRule:
 * the tick's self-rescheduling must not resurrect a timer for a rule that stopped
 * scheduling (deleted or disabled) while target delivery was still in progress.
 * The timer is driven by hand through a mocked Vertx, so no real time passes.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RuleSchedulerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String RULE_ARN = "arn:aws:events:us-east-1:000000000000:rule/default/timer-stop-rule";
    private static final String EVERY_MINUTE_CRON = "cron(0/1 * * * ? *)";
    private static final Instant JUST_BEFORE_MINUTE_BOUNDARY = Instant.parse("2026-06-15T12:00:59.000Z");

    @Test
    void deletedRuleDoesNotResurrectCronTimerDuringInFlightTick() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setTimer(anyLong(), fire.capture())).thenReturn(1L, 2L);

        AtomicReference<Rule> currentRule = new AtomicReference<>(enabledRule());
        AtomicReference<RuleScheduler> schedulerRef = new AtomicReference<>();
        // AWS DeleteRule lands mid-delivery. EventBridgeService.deleteRule always calls
        // RuleScheduler.stopScheduler before removing the rule; mirror that ordering here.
        StoppingInvoker invoker = new StoppingInvoker(() -> {
            schedulerRef.get().stopScheduler(RULE_ARN);
            currentRule.set(null);
        });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        schedulerRef.set(scheduler);
        scheduler.startScheduler(RULE_ARN, EVERY_MINUTE_CRON, () -> toScheduleData(currentRule.get()));

        fire.getValue().handle(1L);

        assertEquals(1, invoker.invocationCount());
        verify(vertx, times(1)).setTimer(anyLong(), any());
        assertFalse(scheduler.isRunning(RULE_ARN), "deleted rule must not have its cron timer re-armed");
    }

    @Test
    void disabledRuleDoesNotResurrectCronTimerDuringInFlightTick() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setTimer(anyLong(), fire.capture())).thenReturn(1L, 2L);

        Rule rule = enabledRule();
        AtomicReference<RuleScheduler> schedulerRef = new AtomicReference<>();
        // AWS DisableRule lands mid-delivery: the rule stays but flips to DISABLED.
        // EventBridgeService.disableRule always calls RuleScheduler.stopScheduler.
        StoppingInvoker invoker = new StoppingInvoker(() -> {
            rule.setState(RuleState.DISABLED);
            schedulerRef.get().stopScheduler(RULE_ARN);
        });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        schedulerRef.set(scheduler);
        scheduler.startScheduler(RULE_ARN, EVERY_MINUTE_CRON, () -> toScheduleData(rule));

        fire.getValue().handle(1L);

        assertEquals(1, invoker.invocationCount());
        verify(vertx, times(1)).setTimer(anyLong(), any());
        assertFalse(scheduler.isRunning(RULE_ARN), "disabled rule must not have its cron timer re-armed");
    }

    @Test
    void stopBetweenReArmCheckAndReplaceCancelsTheNewTimer() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        AtomicReference<RuleScheduler> schedulerRef = new AtomicReference<>();
        // The re-arm's own setTimer call is the last step before the context swap, so a stop
        // issued from inside it lands after the "still my timer" check and before the replace.
        when(vertx.setTimer(anyLong(), fire.capture())).thenReturn(1L).thenAnswer(invocation -> {
            schedulerRef.get().stopScheduler(RULE_ARN);
            return 2L;
        });

        Rule rule = enabledRule();
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        schedulerRef.set(scheduler);
        scheduler.startScheduler(RULE_ARN, EVERY_MINUTE_CRON, () -> toScheduleData(rule));

        fire.getValue().handle(1L);

        verify(vertx).cancelTimer(2L);
        assertFalse(scheduler.isRunning(RULE_ARN), "a stop racing the re-arm must not leave the new timer recorded");
    }

    @Test
    void ruleGoneWithoutDeleteRuleStopsItsTimerOnTheNextTick() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setPeriodic(anyLong(), fire.capture())).thenReturn(1L);

        // A storage reset or restore removes the rule without going through DeleteRule, so the
        // scheduler only learns about it when its timer next fires.
        AtomicReference<Rule> currentRule = new AtomicReference<>(enabledRule());
        RuleScheduler scheduler = newScheduler(vertx, new StoppingInvoker(() -> { }));
        scheduler.startScheduler(RULE_ARN, "rate(1 minute)", () -> toScheduleData(currentRule.get()));
        currentRule.set(null);

        fire.getValue().handle(1L);

        verify(vertx).cancelTimer(1L);
        assertFalse(scheduler.isRunning(RULE_ARN), "a rule that no longer exists must not keep its timer");
    }

    @Test
    void ruleAlreadyGoneWhenItsRateSchedulerStartsLeavesNoTimer() {
        Vertx vertx = mock(Vertx.class);
        when(vertx.setPeriodic(anyLong(), any())).thenReturn(1L);
        RuleScheduler scheduler = newScheduler(vertx, new StoppingInvoker(() -> { }));

        // DeleteRule landed between the rule being stored and its scheduler starting.
        scheduler.startScheduler(RULE_ARN, "rate(1 minute)", () -> toScheduleData(null));

        assertFalse(scheduler.isRunning(RULE_ARN), "a rule that no longer exists must not get a timer");
    }

    @Test
    void oldTickFindingItsRuleGoneLeavesTheRecreatedRulesTimerRunning() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setPeriodic(anyLong(), fire.capture())).thenReturn(1L, 2L);
        RuleScheduler scheduler = newScheduler(vertx, new StoppingInvoker(() -> { }));

        AtomicReference<Rule> oldRule = new AtomicReference<>(enabledRule());
        // The old timer looks its rule up and finds it deleted; before it acts on that, PutRule
        // recreates a rule with the same ARN, which stops the old scheduler and starts a new one.
        scheduler.startScheduler(RULE_ARN, "rate(1 minute)", () -> {
            Rule current = oldRule.get();
            if (current == null) {
                scheduler.stopScheduler(RULE_ARN);
                scheduler.startScheduler(RULE_ARN, "rate(1 minute)", () -> toScheduleData(enabledRule()));
            }
            return toScheduleData(current);
        });
        oldRule.set(null);

        fire.getAllValues().get(0).handle(1L);

        assertTrue(scheduler.isRunning(RULE_ARN), "the recreated rule must keep its timer");
    }

    @Test
    void rateHasNoDeliveryBeforeTimer() {
        Vertx vertx = mock(Vertx.class);
        when(vertx.setPeriodic(anyLong(), any())).thenReturn(1L);
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        scheduler.startScheduler(RULE_ARN, "rate(10 minutes)", () -> toScheduleData(enabledRule()));
        assertEquals(0, invoker.invocationCount());
    }

    @Test
    void restartingRateHasNoDeliveryBeforeTimer() {
        Vertx vertx = mock(Vertx.class);
        when(vertx.setPeriodic(anyLong(), any())).thenReturn(1L, 2L);
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        scheduler.startScheduler(RULE_ARN, "rate(10 minutes)", () -> toScheduleData(enabledRule()));
        scheduler.stopScheduler(RULE_ARN);
        scheduler.startScheduler(RULE_ARN, "rate(10 minutes)", () -> toScheduleData(enabledRule()));
        assertEquals(0, invoker.invocationCount());
    }

    @Test
    void cronWaitsForTimerAndThenDelivers() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setTimer(anyLong(), fire.capture())).thenReturn(1L, 2L);
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        scheduler.startScheduler(RULE_ARN, EVERY_MINUTE_CRON, () -> toScheduleData(enabledRule()));
        assertEquals(0, invoker.invocationCount());
        fire.getValue().handle(1L);
        assertEquals(1, invoker.invocationCount());
    }

    @Test
    void overlappingRateRegistrationsCreateOneTimer() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        AtomicInteger registrations = new AtomicInteger();
        when(vertx.setPeriodic(anyLong(), fire.capture())).thenAnswer(call -> {
            long id = registrations.incrementAndGet();
            if (id == 1) {
                scheduler.startScheduler(RULE_ARN, "rate(2 minutes)", () -> toScheduleData(enabledRule()));
            }
            return id;
        });
        scheduler.startScheduler(RULE_ARN, "rate(2 minutes)", () -> toScheduleData(enabledRule()));

        verify(vertx, times(1)).setPeriodic(anyLong(), any());
        fire.getValue().handle(1L);
        assertEquals(1, invoker.invocationCount());
        scheduler.stopScheduler(RULE_ARN);
        verify(vertx).cancelTimer(1L);
    }

    @Test
    void restartWhileAnOlderTimerIsBeingCreatedRetiresThatTimer() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        when(vertx.setPeriodic(anyLong(), fire.capture())).thenAnswer(call -> {
            if ((long) call.getArgument(0) == 120000L) {
                scheduler.stopScheduler(RULE_ARN);
                return 1L;
            }
            return 2L;
        });
        scheduler.startScheduler(RULE_ARN, "rate(2 minutes)", () -> toScheduleData(enabledRule()));

        scheduler.startScheduler(RULE_ARN, "rate(5 minutes)", () -> toScheduleData(enabledRule()));

        verify(vertx).cancelTimer(1L);
        fire.getAllValues().get(0).handle(1L);
        fire.getAllValues().get(1).handle(2L);
        assertEquals(1, invoker.invocationCount());
        scheduler.stopScheduler(RULE_ARN);
        verify(vertx).cancelTimer(2L);
    }

    @Test
    void alreadyQueuedRateCallbackCannotDeliverAfterRuleRestart() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setPeriodic(anyLong(), fire.capture())).thenReturn(1L, 2L);
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        scheduler.startScheduler(RULE_ARN, "rate(2 minutes)", () -> toScheduleData(enabledRule()));
        scheduler.stopScheduler(RULE_ARN);
        scheduler.startScheduler(RULE_ARN, "rate(2 minutes)", () -> toScheduleData(enabledRule()));

        fire.getAllValues().get(0).handle(1L);
        fire.getAllValues().get(1).handle(2L);
        assertEquals(1, invoker.invocationCount());
    }

    @Test
    void rateTimerCallbackDeliversExactlyOnce() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setPeriodic(anyLong(), fire.capture())).thenReturn(1L);
        StoppingInvoker invoker = new StoppingInvoker(() -> { });
        RuleScheduler scheduler = newScheduler(vertx, invoker);
        scheduler.startScheduler(RULE_ARN, "rate(10 minutes)", () -> toScheduleData(enabledRule()));
        int before = invoker.invocationCount();
        fire.getValue().handle(1L);
        assertEquals(before + 1, invoker.invocationCount());
    }

    @Test
    void scheduledEventTimeHasWholeSecondPrecision() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-06-15T12:00:59.123456789Z"), ZoneOffset.UTC);
        for (String expression : List.of(EVERY_MINUTE_CRON, "rate(1 minute)")) {
            Vertx vertx = mock(Vertx.class);
            ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
            when(vertx.setTimer(anyLong(), fire.capture())).thenReturn(1L, 2L);
            when(vertx.setPeriodic(anyLong(), fire.capture())).thenReturn(1L);
            StoppingInvoker invoker = new StoppingInvoker(() -> { });
            RuleScheduler scheduler = newScheduler(vertx, invoker, clock);
            scheduler.startScheduler(RULE_ARN, expression, () -> toScheduleData(enabledRule()));

            fire.getValue().handle(1L);

            assertEquals("2026-06-15T12:00:59Z",
                    JacksonConfig.jsonMapper().readTree(invoker.eventJson()).path("time").asString(), expression);
        }
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Handler<Long>> timerHandlerCaptor() {
        return ArgumentCaptor.forClass(Handler.class);
    }

    private static RuleScheduler.ScheduleData toScheduleData(Rule rule) {
        if (rule == null) {
            return null;
        }
        return new RuleScheduler.ScheduleData(rule, List.of(target()));
    }

    private static Rule enabledRule() {
        Rule rule = new Rule();
        rule.setName("timer-stop-rule");
        rule.setArn(RULE_ARN);
        rule.setAccountId(ACCOUNT);
        rule.setEventBusName("default");
        rule.setScheduleExpression(EVERY_MINUTE_CRON);
        rule.setState(RuleState.ENABLED);
        return rule;
    }

    private static Target target() {
        return new Target("target-1", "arn:aws:lambda:us-east-1:000000000000:function:test-fn", null, null);
    }

    private static RuleScheduler newScheduler(Vertx vertx, EventBridgeInvoker invoker) {
        return newScheduler(vertx, invoker, Clock.fixed(JUST_BEFORE_MINUTE_BOUNDARY, ZoneOffset.UTC));
    }

    private static RuleScheduler newScheduler(Vertx vertx, EventBridgeInvoker invoker, Clock clock) {
        TargetDispatcher dispatcher = new TargetDispatcher(invoker, null, "http://localhost:4566", Clock.systemUTC(), null);
        return new RuleScheduler(vertx, testConfig(), JacksonConfig.jsonMapper(), dispatcher, clock);
    }

    /**
     * Runs a stop action from inside target delivery, putting a DeleteRule/DisableRule
     * exactly while the tick is still delivering.
     */
    private static final class StoppingInvoker extends EventBridgeInvoker {

        private final Runnable onDelivery;
        private final AtomicInteger invocationCount = new AtomicInteger();
        private final AtomicReference<String> eventJson = new AtomicReference<>();

        StoppingInvoker(Runnable onDelivery) {
            super(null, null, null, JacksonConfig.jsonMapper(), testConfig());
            this.onDelivery = onDelivery;
        }

        @Override
        public void invokeTarget(Target target, String eventJson, String region, String ruleArn) {
            invocationCount.incrementAndGet();
            this.eventJson.set(eventJson);
            onDelivery.run();
        }

        int invocationCount() {
            return invocationCount.get();
        }

        String eventJson() {
            return eventJson.get();
        }
    }

    private static EmulatorConfig testConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        return config;
    }
}
