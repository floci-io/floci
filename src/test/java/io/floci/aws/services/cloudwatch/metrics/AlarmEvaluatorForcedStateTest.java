package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A state a client set through SetAlarmState holds until the alarm's next evaluation period. */
class AlarmEvaluatorForcedStateTest {

    private static final String REGION = "us-east-1";

    private final CloudWatchMetricsService service = new CloudWatchMetricsService(
            new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"));
    @SuppressWarnings("unchecked")
    private final Instance<AlarmActionHandler> handlers = mock(Instance.class);
    private final AlarmEvaluator evaluator = new AlarmEvaluator(service, handlers, null);

    private static MetricAlarm newAlarm(int period) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("held");
        alarm.setNamespace("ns");
        alarm.setMetricName("m");
        alarm.setStatistic("Average");
        alarm.setEvaluationPeriods(1);
        alarm.setThreshold(1.0);
        alarm.setComparisonOperator("GreaterThanThreshold");
        alarm.setPeriod(period);
        return alarm;
    }

    private void putAlarm(int period) {
        service.putMetricAlarm(newAlarm(period), REGION);
    }

    @Test
    void evaluatorLeavesAForcedStateAloneUntilItsPeriodHasPassed() {
        putAlarm(60);
        service.forceAlarmState("held", "ALARM", "forced", null, REGION);

        evaluator.evaluateAll(); // no data would make it INSUFFICIENT_DATA
        assertEquals("ALARM", service.describeAlarms(List.of("held"), null, REGION).getFirst().getStateValue());

        service.describeAlarms(List.of("held"), null, REGION).getFirst().setStateForcedTimestamp(1);
        evaluator.evaluateAll();
        assertEquals("INSUFFICIENT_DATA",
                service.describeAlarms(List.of("held"), null, REGION).getFirst().getStateValue());
    }

    private MetricAlarm stored() {
        return service.describeAlarms(List.of("held"), null, REGION).getFirst();
    }

    @Test
    void theHoldFollowsHowOftenAWSEvaluatesTheAlarm() {
        assertHeldFor(86400, null, 60);
        assertHeldFor(60, null, 60);
        assertHeldFor(30, null, 10);
        assertHeldFor(10, null, 10);
        assertHeldFor(60, 20, 20); // a PromQL alarm: its EvaluationInterval
    }

    private void assertHeldFor(int period, Integer evaluationInterval, int seconds) {
        MetricAlarm alarm = newAlarm(period);
        alarm.setEvaluationInterval(evaluationInterval);
        long forced = Instant.now().getEpochSecond();
        alarm.setStateForcedTimestamp(forced);
        assertTrue(alarm.stateHeld(forced + seconds - 1), "period " + period + " held before " + seconds + "s");
        assertFalse(alarm.stateHeld(forced + seconds), "period " + period + " released at " + seconds + "s");
    }

    @Test
    void anEvaluationThatReadTheAlarmBeforeAForceDoesNotOverwriteIt() {
        putAlarm(60);
        service.forceAlarmState("held", "ALARM", "forced", null, REGION);
        service.setAlarmState("held", "OK", "evaluated", null, REGION);
        assertEquals("ALARM", stored().getStateValue());
    }

    @Test
    void putMetricAlarmHandsTheAlarmBackToEvaluation() {
        putAlarm(60);
        service.forceAlarmState("held", "ALARM", "forced", null, REGION);
        assertTrue(stored().getStateForcedTimestamp() > 0);

        putAlarm(60);
        assertEquals(0, stored().getStateForcedTimestamp());
        evaluator.evaluateAll();
        assertEquals("INSUFFICIENT_DATA", stored().getStateValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void setAlarmStateInvokesTheNewStatesActionsOnceWhenTheStateChanges() {
        AlarmActionHandler handler = mock(AlarmActionHandler.class);
        when(handler.supports("arn:action")).thenReturn(true);
        when(handlers.iterator()).thenAnswer(i -> List.of(handler).iterator());
        putAlarm(60);
        MetricAlarm alarm = stored();
        alarm.setActionsEnabled(true);
        alarm.setAlarmActions(List.of("arn:action"));

        service.forceAlarmState("held", "ALARM", "forced", null, REGION);
        verify(handler, times(1)).handle(eq("arn:action"), any(), anyDouble(), eq(REGION));

        service.forceAlarmState("held", "ALARM", "again", null, REGION); // unchanged: no second dispatch
        verify(handler, times(1)).handle(eq("arn:action"), any(), anyDouble(), eq(REGION));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aForcedAlarmTransitionRunsItsActionsEvenIfTheStateChangedAgainBeforeTheListenerRan() {
        AlarmActionHandler handler = mock(AlarmActionHandler.class);
        when(handler.supports("arn:action")).thenReturn(true);
        when(handlers.iterator()).thenAnswer(i -> List.of(handler).iterator());
        // own service: the callback must be registered before the evaluator's, which registers on construction
        CloudWatchMetricsService raced = new CloudWatchMetricsService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"));
        MetricAlarm alarm = newAlarm(60);
        alarm.setActionsEnabled(true);
        alarm.setAlarmActions(List.of("arn:action"));
        raced.putMetricAlarm(alarm, REGION);
        MetricAlarm live = raced.describeAlarms(List.of("held"), null, REGION).getFirst();
        // a second request lands between the change and the evaluator's callback
        raced.onForcedState(forced -> live.setStateValue("OK"));
        new AlarmEvaluator(raced, handlers, null);

        raced.forceAlarmState("held", "ALARM", "forced", null, REGION);
        verify(handler, times(1)).handle(eq("arn:action"), any(), anyDouble(), eq(REGION));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anEvaluationInFlightDuringAForceDoesNotRunTheForcedAlarmsActionsAgain() {
        AlarmActionHandler handler = mock(AlarmActionHandler.class);
        when(handler.supports("arn:action")).thenReturn(true);
        when(handlers.iterator()).thenAnswer(i -> List.of(handler).iterator());
        putAlarm(60);
        MetricAlarm alarm = stored();
        alarm.setActionsEnabled(true);
        alarm.setAlarmActions(List.of("arn:action"));
        // the force lands while the evaluator is retrieving metrics, i.e. after its hold check
        MetricAlarm snapshot = newAlarm(60);
        snapshot.setRegion(REGION);
        snapshot.setStateValue("ALARM");
        service.forceAlarmState("held", "ALARM", "forced", null, REGION);
        verify(handler, times(1)).handle(eq("arn:action"), any(), anyDouble(), eq(REGION));

        evaluator.evaluate(snapshot); // stale view: computes INSUFFICIENT_DATA, write rejected by the hold

        verify(handler, times(1)).handle(eq("arn:action"), any(), anyDouble(), eq(REGION));
    }
}
