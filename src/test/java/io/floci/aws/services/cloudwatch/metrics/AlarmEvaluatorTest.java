package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlarmEvaluatorTest {

    private static final String REGION = "us-east-1";
    private static final String POLICY_ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:x:resource/ecs/y:policyName/z";

    private final CloudWatchMetricsService metricsService = spy(new CloudWatchMetricsService(
            new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000")));
    @SuppressWarnings("unchecked")
    private final Instance<AlarmActionHandler> handlers = mock(Instance.class);
    private final AlarmActionHandler handler = mock(AlarmActionHandler.class);
    private final AlarmEvaluator evaluator = new AlarmEvaluator(metricsService, handlers, null);

    private MetricAlarm alarm() {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("TargetTracking-svc-AlarmHigh-abc");
        alarm.setRegion(REGION);
        alarm.setNamespace("AWS/ECS");
        alarm.setMetricName("CPUUtilization");
        alarm.setStatistic("Average");
        alarm.setPeriod(60);
        alarm.setEvaluationPeriods(3);
        alarm.setThreshold(50.0);
        alarm.setComparisonOperator("GreaterThanThreshold");
        alarm.setActionsEnabled(true);
        alarm.setAlarmActions(List.of(POLICY_ARN));
        metricsService.putMetricAlarm(alarm, REGION);
        return alarm;
    }

    private static List<CloudWatchMetricsService.Datapoint> datapoints(double... values) {
        List<CloudWatchMetricsService.Datapoint> points = new ArrayList<>();
        Instant now = Instant.now();
        for (int i = 0; i < values.length; i++) {
            points.add(new CloudWatchMetricsService.Datapoint(
                    now.minusSeconds(60L * (values.length - i)),
                    1, values[i], values[i], values[i], values[i], "Percent"));
        }
        return points;
    }

    private void stubMetrics(List<CloudWatchMetricsService.Datapoint> points) {
        doReturn(points).when(metricsService).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());
    }

    @Test
    void includesFinalSecondOfCompletedPeriodButExcludesCurrentPeriod() {
        MetricAlarm alarm = alarm();
        alarm.setEvaluationPeriods(1);
        when(handlers.iterator()).thenAnswer(invocation -> List.<AlarmActionHandler>of().iterator());
        doAnswer(invocation -> {
            Instant end = invocation.getArgument(4);
            int period = invocation.getArgument(5);
            long boundary = ((end.getEpochSecond() + period - 1) / period) * period;
            MetricDatum completed = new MetricDatum();
            completed.setMetricName(alarm.getMetricName());
            completed.setTimestamp(boundary - 1);
            completed.setValue(90.0);
            MetricDatum current = new MetricDatum();
            current.setMetricName(alarm.getMetricName());
            current.setTimestamp(boundary);
            current.setValue(0.0);
            metricsService.putMetricData(alarm.getNamespace(), List.of(completed, current), REGION);
            Object result = invocation.callRealMethod();
            assertEquals(List.of(new CloudWatchMetricsService.Datapoint(
                    Instant.ofEpochSecond(boundary - period), 1, 90.0, 90.0, 90.0, 90.0, "None")), result);
            return result;
        }).when(metricsService).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void transitionsToAlarmAndDispatchesWhenThresholdBreachedForAllPeriods() {
        stubMetrics(datapoints(80, 85, 90));
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);

        MetricAlarm alarm = alarm();
        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
        verify(handler).handle(eq(POLICY_ARN), eq(alarm), eq(90.0), eq(REGION));
    }

    @Test
    void redispatchesOnEveryTickWhileStillInAlarm() {
        stubMetrics(datapoints(80, 85, 90));
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);

        MetricAlarm alarm = alarm();
        alarm.setStateValue("ALARM");
        evaluator.evaluate(alarm);

        verify(handler).handle(eq(POLICY_ARN), eq(alarm), eq(90.0), eq(REGION));
    }

    /**
     * AWS reaches {@code INSUFFICIENT_DATA} only when every period in the evaluation range is
     * empty; a range holding fewer real datapoints than {@code EvaluationPeriods} is still
     * evaluated on the real data it does have.
     */
    @Test
    void insufficientDataOnlyWhenTheWholeEvaluationRangeIsEmpty() {
        stubMetrics(List.of());

        MetricAlarm alarm = alarm();
        alarm.setStateValue("OK");
        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("INSUFFICIENT_DATA"), anyString(), any(), eq(REGION));
    }

    @Test
    void transitionsBackToOkWhenNoLongerBreaching() {
        stubMetrics(datapoints(10, 15, 20));

        MetricAlarm alarm = alarm();
        alarm.setStateValue("ALARM");
        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("OK"), anyString(), any(), eq(REGION));
        verify(handler, never()).handle(anyString(), any(), anyDouble(), anyString());
    }

    @Test
    void skipsAlarmsMissingEvaluableConfig() {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("hand-created-no-metric-config");
        alarm.setRegion(REGION);

        evaluator.evaluate(alarm);

        verify(metricsService, never()).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());
    }

    private MetricAlarm percentileAlarm(String extendedStatistic, double threshold) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("latency-" + extendedStatistic);
        alarm.setRegion(REGION);
        alarm.setNamespace("AWS/ApplicationELB");
        alarm.setMetricName("TargetResponseTime");
        alarm.setExtendedStatistic(extendedStatistic);
        alarm.setPeriod(60);
        alarm.setEvaluationPeriods(1);
        alarm.setThreshold(threshold);
        alarm.setComparisonOperator("GreaterThanThreshold");
        metricsService.putMetricAlarm(alarm, REGION);
        return alarm;
    }

    /** Publishes the values as raw samples in the last complete minute. */
    private void publishLatencies(double... values) {
        long timestamp = (Instant.now().getEpochSecond() / 60) * 60 - 30;
        List<MetricDatum> datums = new ArrayList<>();
        for (double value : values) {
            datums.add(MetricDatum.of("TargetResponseTime", null, value, List.of(), timestamp));
        }
        metricsService.putMetricData("AWS/ApplicationELB", datums, REGION);
    }

    private static double[] oneToTen() {
        return new double[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
    }

    @Test
    void percentileAlarmGoesToAlarmWhenThePercentileBreaches() {
        publishLatencies(oneToTen());
        MetricAlarm alarm = percentileAlarm("p90", 8.5);

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void percentileAlarmComparesThePercentileNotTheMaximum() {
        publishLatencies(oneToTen());
        MetricAlarm alarm = percentileAlarm("p50", 5.5);

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("OK"), anyString(), any(), eq(REGION));
    }

    @Test
    void percentileAlarmAcceptsFractionalPercentiles() {
        publishLatencies(oneToTen());
        MetricAlarm alarm = percentileAlarm("p99.9", 9.5);

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void percentileIsUnavailableWhenAnyValueIsNegative() {
        publishLatencies(-1, 5, 10);
        MetricAlarm alarm = percentileAlarm("p90", 1.0);

        evaluator.evaluate(alarm);

        verify(metricsService, never()).setAlarmState(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void percentileIsUnavailableForAStatisticSetThatHidesItsSamples() {
        MetricDatum summary = new MetricDatum();
        summary.setMetricName("TargetResponseTime");
        summary.setTimestamp((Instant.now().getEpochSecond() / 60) * 60 - 30);
        summary.setSampleCount(10);
        summary.setSum(55);
        summary.setMinimum(1);
        summary.setMaximum(10);
        metricsService.putMetricData("AWS/ApplicationELB", List.of(summary), REGION);
        MetricAlarm alarm = percentileAlarm("p90", 1.0);

        evaluator.evaluate(alarm);

        verify(metricsService, never()).setAlarmState(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void lowSampleCountKeepsTheStateWhenTheAlarmIgnoresIt() {
        publishLatencies(oneToTen());
        MetricAlarm alarm = percentileAlarm("p90", 8.5);
        alarm.setEvaluateLowSampleCountPercentile("ignore");

        evaluator.evaluate(alarm);

        verify(metricsService, never()).setAlarmState(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void enoughSamplesAreEvaluatedWhenTheAlarmIgnoresLowSampleCounts() {
        double[] values = new double[100];
        for (int i = 0; i < values.length; i++) {
            values[i] = i + 1;
        }
        publishLatencies(values);
        MetricAlarm alarm = percentileAlarm("p90", 89.5);
        alarm.setEvaluateLowSampleCountPercentile("ignore");

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void percentileRankIsExactOnRankBoundaries() {
        double[] values = new double[100];
        for (int i = 0; i < values.length; i++) {
            values[i] = i + 1;
        }
        publishLatencies(values);
        MetricAlarm alarm = percentileAlarm("p55", 55.0);

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("OK"), anyString(), any(), eq(REGION));
    }

    @Test
    void ignoredLowSampleCountStillRedispatchesAnAlarmInAlarm() {
        publishLatencies(oneToTen());
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);
        MetricAlarm alarm = percentileAlarm("p90", 8.5);
        alarm.setEvaluateLowSampleCountPercentile("ignore");
        alarm.setActionsEnabled(true);
        alarm.setAlarmActions(List.of(POLICY_ARN));
        alarm.setStateValue("ALARM");
        metricsService.putMetricAlarm(alarm, REGION);

        evaluator.evaluate(alarm);

        verify(metricsService, never()).setAlarmState(anyString(), anyString(), anyString(), any(), anyString());
        verify(handler).handle(eq(POLICY_ARN), any(), eq(9.0), eq(REGION));
    }

    @Test
    void zeroWeightValuesDoNotHideTheObservedOnes() {
        MetricDatum unseen = MetricDatum.of("TargetResponseTime", null, 7, List.of(),
                (Instant.now().getEpochSecond() / 60) * 60 - 30);
        unseen.setSampleCount(0);
        unseen.setSum(0);
        unseen.setMinimum(7);
        unseen.setMaximum(7);
        metricsService.putMetricData("AWS/ApplicationELB", List.of(unseen), REGION);
        publishLatencies(11);
        MetricAlarm alarm = percentileAlarm("p50", 10.0);

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void fractionalWeightsReachTheLowestValueForALowPercentile() {
        long timestamp = (Instant.now().getEpochSecond() / 60) * 60 - 30;
        List<MetricDatum> halves = new ArrayList<>();
        for (double value : new double[] {10, 100}) {
            MetricDatum half = MetricDatum.of("TargetResponseTime", null, value, List.of(), timestamp);
            half.setSampleCount(0.5);
            half.setSum(value / 2);
            half.setMinimum(value);
            half.setMaximum(value);
            halves.add(half);
        }
        metricsService.putMetricData("AWS/ApplicationELB", halves, REGION);
        MetricAlarm alarm = percentileAlarm("p50", 50.0);

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("OK"), anyString(), any(), eq(REGION));
    }

    @Test
    void theLowSampleRuleDoesNotCoverP0() {
        publishLatencies(oneToTen());
        MetricAlarm alarm = percentileAlarm("p0", 0.5);
        alarm.setEvaluateLowSampleCountPercentile("ignore");

        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void skipsAlarmsOnExtendedStatisticsOtherThanPercentiles() {
        MetricAlarm alarm = percentileAlarm("tm99", 1.0);

        assertDoesNotThrow(() -> evaluator.evaluate(alarm));

        verify(metricsService, never()).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());
        verify(metricsService, never()).setAlarmState(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void evaluateAllSurvivesAllAlarmsThrowing() {
        when(metricsService.metricAlarmsInEveryAccount()).thenThrow(new RuntimeException("storage hiccup"));

        assertDoesNotThrow(evaluator::evaluateAll);
    }

    @Test
    void actionsDisabledSuppressesDispatchEvenOnBreach() {
        stubMetrics(datapoints(80, 85, 90));

        MetricAlarm alarm = alarm();
        alarm.setActionsEnabled(false);
        evaluator.evaluate(alarm);

        verify(handler, never()).handle(anyString(), any(), anyDouble(), anyString());
    }

    @Test
    void disableDuringMetricEvaluationPreventsDispatchFromTheCapturedAlarm() throws Exception {
        MetricAlarm alarm = alarm();
        CountDownLatch evaluationStarted = new CountDownLatch(1);
        CountDownLatch continueEvaluation = new CountDownLatch(1);
        when(handlers.iterator()).thenAnswer(invocation -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);
        doAnswer(invocation -> {
            evaluationStarted.countDown();
            assertTrue(continueEvaluation.await(10, TimeUnit.SECONDS), "Evaluation was not released");
            Instant end = invocation.getArgument(4);
            List<CloudWatchMetricsService.Datapoint> points = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                points.add(new CloudWatchMetricsService.Datapoint(
                        end.minusSeconds(60L * (i + 1)), 1, 80, 80, 80, 80, "Percent"));
            }
            return points;
        }).when(metricsService).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());

        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            try {
                Future<?> evaluation = worker.submit(evaluator::evaluateAll);
                assertTrue(evaluationStarted.await(10, TimeUnit.SECONDS), "Evaluation did not read the alarm");
                metricsService.setAlarmActionsEnabled(List.of(alarm.getAlarmName()), false, REGION);
                continueEvaluation.countDown();
                evaluation.get(10, TimeUnit.SECONDS);

                assertEquals("ALARM", metricsService.allAlarms().getFirst().getStateValue());
                verify(handler, never()).handle(anyString(), any(), anyDouble(), anyString());
                metricsService.setAlarmActionsEnabled(List.of(alarm.getAlarmName()), true, REGION);
                evaluator.evaluateAll();
                verify(handler).handle(eq(POLICY_ARN), any(), eq(80.0), eq(REGION));
            } finally {
                continueEvaluation.countDown();
            }
        } finally {
            evaluator.stop();
        }
    }

    @Test
    void dispatchesTheMostRecentBreachingValueEvenWhenTheLatestDatapointDoesNot() {
        stubMetrics(datapoints(90, 85, 20));
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);

        MetricAlarm alarm = alarm();
        alarm.setDatapointsToAlarm(2);
        evaluator.evaluate(alarm);

        verify(handler).handle(eq(POLICY_ARN), eq(alarm), eq(85.0), eq(REGION));
    }

    @Test
    void treatMissingDataBreachingCountsGapsAsBreaching() {
        stubMetrics(datapoints(80));
        when(handlers.iterator()).thenAnswer(inv -> List.<AlarmActionHandler>of().iterator());

        MetricAlarm alarm = alarm();
        alarm.setStateValue("OK");
        alarm.setTreatMissingData("breaching");
        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
    }

    @Test
    void missingDataAlarmWithNoRealBreachingDatapointDispatchesNaN() {
        stubMetrics(datapoints(20));
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);

        MetricAlarm alarm = alarm();
        alarm.setStateValue("OK");
        alarm.setTreatMissingData("breaching");
        alarm.setDatapointsToAlarm(2);
        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("ALARM"), anyString(), any(), eq(REGION));
        verify(handler).handle(eq(POLICY_ARN), eq(alarm), eq(Double.NaN), eq(REGION));
    }

    @Test
    void treatMissingDataNotBreachingDoesNotCountGapsTowardAlarm() {
        stubMetrics(datapoints(80));

        MetricAlarm alarm = alarm();
        alarm.setStateValue("ALARM");
        alarm.setTreatMissingData("notBreaching");
        evaluator.evaluate(alarm);

        verify(metricsService).setAlarmState(
                eq(alarm.getAlarmName()), eq("OK"), anyString(), any(), eq(REGION));
    }

    @Test
    void queriesAPeriodAlignedWindowRegardlessOfWhenTheTickFires() {
        stubMetrics(datapoints(80, 85, 90));
        when(handlers.iterator()).thenAnswer(inv -> List.<AlarmActionHandler>of().iterator());

        evaluator.evaluate(alarm());

        ArgumentCaptor<Instant> startCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(metricsService).getMetricStatistics(
                any(), any(), any(), startCaptor.capture(), any(), anyInt(), any(), any(), anyString());
        assertEquals(0, startCaptor.getValue().getEpochSecond() % 60);
    }

    @Test
    void treatMissingDataIgnoreLeavesStateUntouched() {
        stubMetrics(datapoints(80));

        MetricAlarm alarm = alarm();
        alarm.setStateValue("OK");
        alarm.setTreatMissingData("ignore");
        evaluator.evaluate(alarm);

        verify(metricsService, never()).setAlarmState(
                anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void treatMissingDataIgnoreStillRetriesDispatchWhileAlreadyInAlarm() {
        stubMetrics(datapoints(80));
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);

        MetricAlarm alarm = alarm();
        alarm.setStateValue("ALARM");
        alarm.setTreatMissingData("ignore");
        evaluator.evaluate(alarm);

        verify(metricsService, never()).setAlarmState(
                anyString(), anyString(), anyString(), any(), anyString());
        verify(handler).handle(eq(POLICY_ARN), eq(alarm), eq(80.0), eq(REGION));
    }

    /**
     * A SetAlarmState call can land, and hold, between this evaluation's read of the alarm and its
     * own write: the stored state stays whatever that call set, not this tick's computed newState.
     * Dispatch must follow the stored state, not the local variable the held write never reached.
     */
    @Test
    void aHoldThatLandsDuringEvaluationSuppressesDispatchToo() {
        MetricAlarm alarm = alarm();
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);
        doAnswer(invocation -> {
            // simulates a client's SetAlarmState landing after evaluate()'s initial stateHeld
            // check but before its own write further down.
            metricsService.forceAlarmState(alarm.getAlarmName(), "OK", "raced", null, REGION);
            return datapoints(80, 85, 90);
        }).when(metricsService).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());

        evaluator.evaluate(alarm);

        assertEquals("OK", metricsService.describeAlarms(List.of(alarm.getAlarmName()), null, REGION)
                .getFirst().getStateValue());
        verify(handler, never()).handle(anyString(), any(), anyDouble(), anyString());
    }

    /**
     * A forced ALARM is not evaluated while it holds, and its actions fire once, from SetAlarmState
     * itself (as on AWS); evaluator ticks during the hold must not dispatch them again. The metrics
     * say nothing about a forced state, so NaN is handed over and the handler applies its own policy.
     */
    @Test
    void aHeldForcedAlarmDispatchesItsActionsOnceNotOnEveryTick() {
        MetricAlarm alarm = alarm();
        when(handlers.iterator()).thenAnswer(inv -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);
        metricsService.forceAlarmState(alarm.getAlarmName(), "ALARM", "forced", null, REGION);

        evaluator.evaluate(alarm);
        evaluator.evaluateAll();
        evaluator.evaluateAll();
        evaluator.evaluateAll();

        verify(handler, times(1)).handle(eq(POLICY_ARN), any(), eq(Double.NaN), eq(REGION));
        verify(metricsService, never()).getMetricStatistics(
                any(), any(), any(), any(), any(), anyInt(), any(), any(), anyString());
    }
}
