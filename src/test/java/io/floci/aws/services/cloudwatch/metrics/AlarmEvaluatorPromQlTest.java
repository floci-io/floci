package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The evaluator's runs of PromQL alarms: where they run, and when they may trigger the alarm's scaling actions. */
class AlarmEvaluatorPromQlTest {

    private static final String REGION = "us-east-1";
    private static final String POLICY_ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:x:resource/ecs/y:policyName/z";
    private static final String QUERY = "{\"queue.depth\"} > 5";

    private final CloudWatchMetricsService metricsService = spy(new CloudWatchMetricsService(
            new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000")));
    @SuppressWarnings("unchecked")
    private final Instance<AlarmActionHandler> handlers = mock(Instance.class);
    private final AlarmActionHandler handler = mock(AlarmActionHandler.class);
    /** What each query returns at the time it runs. */
    private final Map<String, LongFunction<PromQlValue>> answers = new ConcurrentHashMap<>();
    private final PromQlQueries queries = new PromQlQueries(null, null) {
        @Override
        Result instant(String query, long millis, Integer limit) {
            return new Result(answers.get(query).apply(millis), millis, List.of(), List.of(),
                    PromQlScan.reserve(PromQlScan.Limits.GUIDE, 0));
        }
    };
    /** The time the evaluator's PromQL turns are timed by, which a query's answer moves on. */
    private final AtomicLong clock = new AtomicLong();
    private final AlarmEvaluator evaluator = new AlarmEvaluator(metricsService, handlers, queries, clock::get);

    @BeforeEach
    void setUp() {
        when(handlers.iterator()).thenAnswer(invocation -> List.of(handler).iterator());
        when(handler.supports(POLICY_ARN)).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        evaluator.stop();
    }

    @Test
    void aRunThatFailsAfterItsSeriesWentToAlarmTriggersNoScaling() {
        long now = System.currentTimeMillis();
        put("promql", QUERY);
        answers.put(QUERY, millis -> vector(sample("queue.depth", 9)));
        evaluator.evaluatePromQl(stored("promql"), now);

        // The same series under two names: once the names go, their labels are the same, and the run fails.
        answers.put(QUERY, millis -> vector(sample("queue.depth", 9), sample("queue.size", 9)));
        evaluator.evaluatePromQl(stored("promql"), now + 10_000);

        verify(handler).handle(eq(POLICY_ARN), any(), eq(9.0), eq(REGION));
        assertEquals("EVALUATION_ERROR", stored("promql").getEvaluationState());
        assertEquals("ALARM", stored("promql").getStateValue());
    }

    @Test
    void anAlarmStoredAgainWhileItsQueryRanTakesNoneOfItsResult() {
        put("promql", QUERY);
        answers.put(QUERY, millis -> {
            put("promql", QUERY);
            return vector(sample("queue.depth", 9));
        });

        evaluator.evaluatePromQl(stored("promql"), System.currentTimeMillis());

        assertEquals("OK", stored("promql").getStateValue());
        assertEquals(0, stored("promql").getLastEvaluatedAt());
        verify(handler, never()).handle(anyString(), any(), anyDouble(), anyString());
    }

    @Test
    void anAlarmStoredAgainOnceItsRunWasAppliedTriggersNoScalingWithTheOldResult() {
        put("promql", QUERY);
        answers.put(QUERY, millis -> vector(sample("queue.depth", 9)));
        doAnswer(invocation -> {
            put("promql", "{\"queue.depth\"} > 100");
            return invocation.callRealMethod();
        }).when(metricsService).enabledMetricAlarm(anyString(), anyString());

        evaluator.evaluatePromQl(stored("promql"), System.currentTimeMillis());

        assertEquals("ALARM", stored("promql").getStateValue());
        verify(handler, never()).handle(anyString(), any(), anyDouble(), anyString());
    }

    @Test
    void anAccountWhoseQueriesAreSlowHoldsOneThreadAndDelaysNoOtherAlarm() throws Exception {
        MetricAlarm slow = put("slow", "{\"slow\"} > 5");
        MetricAlarm quick = put("quick", "{\"quick\"} > 5");
        doReturn(List.of(new AccountAwareStorageBackend.AccountEntry<>("111111111111", REGION + "::slow", slow),
                new AccountAwareStorageBackend.AccountEntry<>("222222222222", REGION + "::quick", quick)))
                .when(metricsService).metricAlarmsInEveryAccount();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch quickRan = new CountDownLatch(1);
        AtomicInteger slowRuns = new AtomicInteger();
        answers.put("{\"slow\"} > 5", millis -> {
            slowRuns.incrementAndGet();
            slowStarted.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS), "the slow query was not released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return vector();
        });
        answers.put("{\"quick\"} > 5", millis -> {
            quickRan.countDown();
            return vector();
        });

        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), evaluator::evaluateAll,
                    "the tick waited for a PromQL query");
            assertTrue(quickRan.await(10, TimeUnit.SECONDS), "another account's alarm waited for the slow one");
            // The account is taken when its turn is handed to the pool, but its query starts when a thread picks the
            // turn up, so the next tick is run once the slow query is under way.
            assertTrue(slowStarted.await(10, TimeUnit.SECONDS), "the slow account's turn never started");
            evaluator.evaluateAll();

            assertEquals(1, slowRuns.get(), "an account's alarms ran again while they were still running");
        } finally {
            release.countDown();
        }
    }

    @Test
    void anAccountsTurnStartsNoQueryOnceItHasLastedATurn() {
        MetricAlarm slow = put("slow", "{\"slow\"} > 5");
        MetricAlarm next = put("next", "{\"next\"} > 5");
        AtomicInteger nextRuns = new AtomicInteger();
        answers.put("{\"slow\"} > 5", millis -> {
            clock.addAndGet(AlarmEvaluator.PROMQL_TURN.toNanos());
            return vector();
        });
        answers.put("{\"next\"} > 5", millis -> {
            nextRuns.incrementAndGet();
            return vector();
        });

        evaluator.promQlTurn("000000000000", List.of(slow, next));

        assertTrue(stored("slow").getLastEvaluatedAt() > 0, "the turn's first query ran");
        assertEquals(0, nextRuns.get(), "a query started after the turn had ended");
        assertEquals(0, stored("next").getLastEvaluatedAt());
    }

    @Test
    void anAccountsTurnRunsTheAlarmsRunLongestAgoFirst() throws Exception {
        long now = System.currentTimeMillis();
        MetricAlarm slow = put("slow", "{\"slow\"} > 5");
        slow.setLastEvaluatedAt(now - 20_000);
        MetricAlarm waiting = put("waiting", "{\"waiting\"} > 5");
        waiting.setLastEvaluatedAt(now - 60_000);
        // The slow alarm comes first as the alarms are listed.
        doReturn(List.of(new AccountAwareStorageBackend.AccountEntry<>("111111111111", REGION + "::slow", slow),
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", REGION + "::waiting", waiting)))
                .when(metricsService).metricAlarmsInEveryAccount();
        CountDownLatch waitingRan = new CountDownLatch(1);
        answers.put("{\"slow\"} > 5", millis -> {
            clock.addAndGet(AlarmEvaluator.PROMQL_TURN.toNanos());
            return vector();
        });
        answers.put("{\"waiting\"} > 5", millis -> {
            waitingRan.countDown();
            return vector();
        });

        evaluator.evaluateAll();

        assertTrue(waitingRan.await(10, TimeUnit.SECONDS), "the alarm run longest ago waited behind a slow one");
    }

    private MetricAlarm put(String name, String query) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(name);
        alarm.setActionsEnabled(true);
        alarm.setAlarmActions(List.of(POLICY_ARN));
        metricsService.putMetricAlarm(alarm, REGION, new CloudWatchMetricsService.AlarmEvaluation(BigInteger.TEN,
                new CloudWatchMetricsService.PromQlCriteria(query, null, null), Set.of()));
        return stored(name);
    }

    private MetricAlarm stored(String name) {
        return metricsService.describeAlarms(List.of(name), null, REGION).getFirst();
    }

    private static PromQlValue.Sample sample(String name, double value) {
        return new PromQlValue.Sample(new TreeMap<>(Map.of(PromQlSeries.NAME, name, "queue", "orders")), 0, value,
                null);
    }

    private static PromQlValue.Vector vector(PromQlValue.Sample... samples) {
        return new PromQlValue.Vector(List.of(samples));
    }
}
