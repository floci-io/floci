package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Evaluates every CloudWatch alarm that carries metric-math configuration
 * (namespace/metricName/period/evaluationPeriods/comparisonOperator), transitions its
 * {@code StateValue} the way real CloudWatch would, and while it is in {@code ALARM}
 * dispatches {@code AlarmActions} through {@link AlarmActionHandler} on every tick — not
 * just the first transition into that state, so an action deferred by a handler (e.g. a
 * scaling policy still in cooldown) is retried on a later tick rather than dropped for as
 * long as the breach continues.
 *
 * <p>A PromQL alarm is evaluated instead by running its query every {@code EvaluationInterval}
 * ({@link #evaluatePromQl}), on threads apart from the tick, one per account at most
 * ({@link #runPromQl}).</p>
 *
 * <p>Generic on purpose: this class has no notion of Application Auto Scaling or ECS. An
 * alarm created by hand (e.g. for a {@code StepScaling} policy, which AWS does not
 * auto-create alarms for) is evaluated identically to one Floci synthesized itself.</p>
 *
 * <p>The value handed to {@link AlarmActionHandler#handle} is always the most recent
 * <em>breaching</em> datapoint, not simply the most recent one chronologically — the two can
 * differ once {@code TreatMissingData} lets missing periods themselves cause an {@code ALARM}
 * transition, and dispatching a non-breaching real reading in that case would push a handler's
 * math in the wrong direction. When {@code TreatMissingData=breaching} reaches {@code ALARM}
 * with no populated datapoint breaching at all, {@code NaN} is dispatched instead: this class
 * has no notion of what a sound substitute value would be for any given handler's math, so
 * that decision is left to the handler, which does know its own policy's semantics.</p>
 */
@ApplicationScoped
public class AlarmEvaluator {

    private static final Logger LOG = Logger.getLogger(AlarmEvaluator.class);

    /** How often the evaluator runs. */
    private static final long TICK_MILLIS = 10_000;
    /** How many accounts' PromQL alarms run at once. */
    private static final int PROMQL_THREADS = 4;
    /**
     * How long an account's turn on a PromQL thread starts queries for: the alarms it has not reached wait for its next
     * turn, behind the accounts queued meanwhile.
     */
    static final Duration PROMQL_TURN = Duration.ofMillis(TICK_MILLIS);
    /** The comparison operators an Auto Scaling action reads from a query's comparison, by PromQL operator. */
    private static final Map<String, String> COMPARISONS = Map.of(">", "GreaterThanThreshold",
            ">=", "GreaterThanOrEqualToThreshold", "<", "LessThanThreshold", "<=", "LessThanOrEqualToThreshold");
    /** Each comparison as it reads with its operands swapped. */
    private static final Map<String, String> SWAPPED = Map.of(">", "<", ">=", "<=", "<", ">", "<=", ">=");

    private final CloudWatchMetricsService metricsService;
    private final Instance<AlarmActionHandler> handlers;
    private final PromQlQueries queries;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "alarm-evaluator"));
    /** Runs PromQL alarms' queries apart from the tick, so a slow query delays no other kind of alarm. */
    private final ExecutorService promQlRuns = Executors.newFixedThreadPool(PROMQL_THREADS,
            r -> new Thread(r, "alarm-evaluator-promql"));
    /** The accounts whose PromQL alarms are running, at most one run of them each, so each holds one thread. */
    private final Set<String> promQlAccounts = ConcurrentHashMap.newKeySet();
    private final LongSupplier nanoTime;

    @Inject
    AlarmEvaluator(CloudWatchMetricsService metricsService, @Any Instance<AlarmActionHandler> handlers,
                   PromQlQueries queries) {
        this(metricsService, handlers, queries, System::nanoTime);
    }

    /** As above, timing an account's PromQL turn with {@code nanoTime}. */
    AlarmEvaluator(CloudWatchMetricsService metricsService, Instance<AlarmActionHandler> handlers,
                   PromQlQueries queries, LongSupplier nanoTime) {
        this.metricsService = metricsService;
        this.handlers = handlers;
        this.queries = queries;
        this.nanoTime = nanoTime;
        // SetAlarmState invokes the new state's actions on a change, as AWS does; the hold only skips evaluation
        metricsService.onForcedState(forced -> {
            if ("ALARM".equals(forced.stateValue())) {
                dispatchForcedAlarm(forced.alarmName(), forced.region());
            }
        });
    }

    @PostConstruct
    void start() {
        scheduler.scheduleAtFixedRate(this::evaluateAll, 5, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
        promQlRuns.shutdownNow();
    }

    void onStart(@Observes StartupEvent event) {
        LOG.debug("Alarm evaluator initialized");
    }

    /**
     * The whole body, not just the per-alarm loop, is guarded: {@link
     * ScheduledExecutorService#scheduleAtFixedRate} silently stops all future executions
     * forever if the submitted task throws, so a transient failure fetching the alarm list
     * itself (not just evaluating one alarm) must not be allowed to kill every future tick.
     * Each alarm is evaluated as the account that owns it, in its region, so its metric, its
     * state change and its actions are that account's. PromQL alarms that are due are handed to
     * {@link #runPromQl}, each account's together.
     */
    void evaluateAll() {
        try {
            long now = Instant.now().toEpochMilli();
            Map<String, List<MetricAlarm>> duePromQl = new LinkedHashMap<>();
            for (AccountAwareStorageBackend.AccountEntry<MetricAlarm> entry : metricsService.metricAlarmsInEveryAccount()) {
                MetricAlarm alarm = entry.value();
                if (alarm.promQlCriteria() != null) {
                    if (isDue(alarm, now)) {
                        duePromQl.computeIfAbsent(entry.accountId(), account -> new ArrayList<>()).add(alarm);
                    }
                    continue;
                }
                try {
                    RequestScopes.runAs(entry.accountId(), alarm.getRegion(), () -> evaluate(alarm));
                } catch (Exception e) {
                    LOG.warnv("Alarm evaluation failed for {0}: {1}", alarm.getAlarmName(), e.getMessage());
                }
            }
            duePromQl.forEach(this::runPromQl);
        } catch (Exception e) {
            LOG.warnv(e, "Alarm evaluation tick failed: {0}", e.getMessage());
        }
    }

    /**
     * Gives an account's due PromQL alarms a turn on a thread of their own, unless its turn from an earlier tick has
     * not ended, when they wait for the next tick. The alarms run longest ago go first, so a turn that ends before
     * reaching them all leaves the others first for the next one.
     */
    private void runPromQl(String accountId, List<MetricAlarm> alarms) {
        if (!promQlAccounts.add(accountId)) {
            return;
        }
        List<MetricAlarm> ordered = alarms.stream()
                .sorted(Comparator.comparingLong(MetricAlarm::getLastEvaluatedAt))
                .toList();
        try {
            promQlRuns.execute(() -> {
                try {
                    promQlTurn(accountId, ordered);
                } finally {
                    promQlAccounts.remove(accountId);
                }
            });
        } catch (RejectedExecutionException e) {
            promQlAccounts.remove(accountId);
            LOG.debugv("PromQL alarms of {0} not run: {1}", accountId, e.getMessage());
        }
    }

    /**
     * Runs {@code alarms} one after the other, as {@code accountId}, starting no query once the turn has lasted
     * {@link #PROMQL_TURN}. A query may run for as long as the engine lets it, so an account whose queries are slow
     * holds one thread for at most a turn and that query, and the accounts queued behind it wait about as long.
     */
    void promQlTurn(String accountId, List<MetricAlarm> alarms) {
        long started = nanoTime.getAsLong();
        for (MetricAlarm alarm : alarms) {
            if (nanoTime.getAsLong() - started >= PROMQL_TURN.toNanos()) {
                return;
            }
            try {
                RequestScopes.runAs(accountId, alarm.getRegion(),
                        () -> evaluatePromQl(alarm, Instant.now().toEpochMilli()));
            } catch (Exception e) {
                LOG.warnv("Alarm evaluation failed for {0}: {1}", alarm.getAlarmName(), e.getMessage());
            }
        }
    }

    /**
     * Queries the <em>evaluation range</em> — more periods than {@code evaluationPeriods} — and
     * resolves the state with CloudWatch's documented precedence ("How alarm state is evaluated
     * when data is missing"): real datapoints reaching further back are preferred, and {@code
     * TreatMissingData} only fills what real data cannot cover.
     *
     * <p>Once the range holds at least {@code evaluationPeriods} real datapoints, the most recent
     * of those decide the state and {@code TreatMissingData} is not consulted at all — AWS: "the
     * value you set for how to treat missing data is not needed and is ignored". Reaching further
     * back is precisely what makes that branch reachable, so widening the query narrows how often
     * the fallback applies without changing what any of its modes mean.</p>
     *
     * <p>Only <em>complete</em> periods are considered; the period still accumulating right now
     * is excluded, since data for it typically has not arrived yet and counting it would make it
     * look missing on nearly every tick even under perfectly healthy reporting.</p>
     */
    void evaluate(MetricAlarm alarm) {
        if (!isEvaluable(alarm)) {
            return;
        }
        String region = alarm.getRegion();
        int period = alarm.getPeriod();
        if (alarm.stateHeld(Instant.now().getEpochSecond())) {
            // SetAlarmState holds until the next evaluation; its actions fired once, from the listener
            return;
        }
        int evaluationPeriods = alarm.getEvaluationPeriods();
        int range = evaluationRange(evaluationPeriods);
        long nowBucket = (Instant.now().getEpochSecond() / period) * period;
        long lastCompleteBucket = nowBucket - period;
        long oldestBucket = lastCompleteBucket - (long) period * (range - 1);
        Instant start = Instant.ofEpochSecond(oldestBucket);
        Instant end = Instant.ofEpochSecond(lastCompleteBucket + period);

        Double[] buckets = new Double[range];
        boolean[] lowSamples = new boolean[range];
        BigDecimal percentile = percentileOf(alarm);
        if (percentile == null) {
            List<CloudWatchMetricsService.Datapoint> retrieved = metricsService.getMetricStatistics(
                    alarm.getNamespace(), alarm.getMetricName(), alarm.getDimensions(),
                    start, end, period, List.of(alarm.getStatistic()), alarm.getUnit(), region);
            for (CloudWatchMetricsService.Datapoint dp : retrieved) {
                int index = bucketIndex(dp.timestamp(), period, oldestBucket);
                if (index >= 0 && index < range) {
                    buckets[index] = CloudWatchMetricsService.resolveStatValue(dp, alarm.getStatistic());
                }
            }
        } else {
            BigDecimal minimumSamples = minimumSignificantSamples(percentile);
            for (CloudWatchMetricsService.PercentileDatapoint dp : metricsService.getMetricPercentiles(
                    alarm.getNamespace(), alarm.getMetricName(), alarm.getDimensions(),
                    start, end, period, percentile, alarm.getUnit(), region)) {
                int index = bucketIndex(dp.timestamp(), period, oldestBucket);
                if (index >= 0 && index < range) {
                    buckets[index] = dp.value();
                    lowSamples[index] = minimumSamples != null
                            && BigDecimal.valueOf(dp.sampleCount()).compareTo(minimumSamples) < 0;
                }
            }
        }

        List<Double> real = new ArrayList<>();
        List<Boolean> realLowSamples = new ArrayList<>();
        for (int i = 0; i < range; i++) {
            if (buckets[i] != null) {
                real.add(buckets[i]);
                realLowSamples.add(lowSamples[i]);
            }
        }
        boolean ignoredLowSamples = "ignore".equalsIgnoreCase(alarm.getEvaluateLowSampleCountPercentile())
                && realLowSamples.subList(Math.max(real.size() - evaluationPeriods, 0), real.size()).contains(true);

        String newState;
        String reason;
        double latestValue;
        if (real.size() >= evaluationPeriods) {
            List<Double> evaluated = real.subList(real.size() - evaluationPeriods, real.size());
            int breaching = countBreaches(evaluated, alarm);
            latestValue = latestBreachingValue(evaluated, alarm);
            newState = evaluateBreachCount(breaching, alarm, evaluationPeriods);
            reason = ("ALARM".equals(newState) ? "Threshold Crossed: " : "Threshold Not Crossed: ")
                    + breaching + " datapoint(s) breaching the threshold.";
        } else {
            int fill = evaluationPeriods - real.size();
            int breaching = countBreaches(real, alarm);
            latestValue = latestBreachingValue(real, alarm);
            String treatMissingData = alarm.getTreatMissingData();
            if ("ignore".equalsIgnoreCase(treatMissingData)) {
                newState = alarm.getStateValue();
                reason = alarm.getStateReason();
            } else if ("breaching".equalsIgnoreCase(treatMissingData)) {
                newState = evaluateBreachCount(breaching + fill, alarm, evaluationPeriods);
                reason = "Threshold Crossed (missing datapoints treated as breaching): "
                        + (breaching + fill) + " datapoint(s) breaching the threshold.";
            } else if ("notBreaching".equalsIgnoreCase(treatMissingData)) {
                newState = evaluateBreachCount(breaching, alarm, evaluationPeriods);
                reason = "Threshold evaluated with missing datapoints treated as not breaching: "
                        + breaching + " datapoint(s) breaching the threshold.";
            } else if (real.isEmpty()) {
                newState = "INSUFFICIENT_DATA";
                reason = "Insufficient Data: 0 of " + evaluationPeriods + " datapoints available";
            } else if (settledBreach(buckets, alarm, evaluationPeriods)) {
                newState = "ALARM";
                reason = "Threshold Crossed: the oldest breaching datapoint is old enough to alarm "
                        + "and every more recent datapoint is breaching or missing.";
            } else {
                newState = evaluateBreachCount(breaching, alarm, evaluationPeriods);
                reason = ("ALARM".equals(newState) ? "Threshold Crossed: " : "Threshold Not Crossed: ")
                        + breaching + " real datapoint(s) breaching the threshold.";
            }
        }
        if (ignoredLowSamples) {
            newState = alarm.getStateValue();
            reason = alarm.getStateReason();
        }

        if (!newState.equals(alarm.getStateValue())) {
            metricsService.setAlarmState(alarm.getAlarmName(), newState, reason, null, region);
        }

        // Read back rather than trust the local newState: a concurrent SetAlarmState can hold the
        // write above, and dispatch must follow what actually landed, not what this tick computed.
        dispatchWhileInAlarm(alarm.getAlarmName(), latestValue, region);
    }

    private void dispatchWhileInAlarm(String alarmName, double metricValue, String region) {
        Optional<MetricAlarm> current = metricsService.enabledMetricAlarm(alarmName, region);
        // A held state was forced during this evaluation: its actions ran once, from the forced-state listener.
        if (current.isPresent() && "ALARM".equals(current.get().getStateValue())
                && !current.get().stateHeld(Instant.now().getEpochSecond())) {
            dispatch(current.get(), metricValue, region);
        }
    }

    /**
     * Runs the actions of a transition into ALARM that a client forced. The state is the one the transition captured,
     * not the alarm's state now, so a later change cannot lose or repeat it; a PromQL alarm runs its scaling actions
     * through {@link #scalingView}, as an evaluated one does.
     */
    private void dispatchForcedAlarm(String alarmName, String region) {
        metricsService.enabledMetricAlarm(alarmName, region)
                .map(alarm -> alarm.promQlCriteria() == null ? alarm : scalingView(alarm))
                .ifPresent(alarm -> dispatch(alarm, Double.NaN, region));
    }

    /**
     * Runs a PromQL alarm's query at {@code now} once its {@code EvaluationInterval} has passed since it last ran, to
     * within half a tick, so an interval that is a whole number of ticks is kept. The guide's "PromQL alarms" page: the
     * query is an instant query, and each series it returns is a breaching contributor, identified by its attributes,
     * here its labels without the metric name, as Prometheus labels an alert. The guide's PromQL limits make the alarm
     * {@code PARTIAL_DATA} when the query returns more than {@value PromQlQueries#MAX_SERIES} series; the model makes
     * one that does not return a vector, or that fails, an evaluation error.
     *
     * <p>While the alarm is in {@code ALARM}, its Auto Scaling actions run with the value of its one series, the
     * threshold and the operator of the comparison its query ends in: the guide's "Create an alarm using a PromQL
     * query" says a PromQL alarm that triggers an Auto Scaling action "must return a single time series and include a
     * comparison". An alarm whose query does neither triggers none.
     */
    void evaluatePromQl(MetricAlarm alarm, long now) {
        if (!isDue(alarm, now) || alarm.stateHeld(now / 1000)) {
            return;
        }
        // Read before the query runs: the stored alarm may change while it does.
        String revision = alarm.getRevision();
        long previousEvaluatedAt = alarm.getLastEvaluatedAt();
        Map<String, SortedMap<String, String>> returned = new LinkedHashMap<>();
        Map<String, Double> values = new HashMap<>();
        CloudWatchMetricsService.PromQlRun run;
        try (PromQlQueries.Result result = queries.instant(alarm.promQlCriteria().query(), now,
                PromQlQueries.MAX_SERIES + 1)) {
            run = run(result.value(), returned, values);
        } catch (PromQlException e) {
            run = CloudWatchMetricsService.PromQlRun.failed(e.getMessage());
        }
        List<AlarmContributor> inAlarm = metricsService.applyPromQlRun(alarm.getAlarmName(), alarm.getRegion(),
                revision, previousEvaluatedAt, now, run);
        if (run.error() != null || inAlarm == null || inAlarm.size() != 1 || returned.size() != 1
                || !values.containsKey(inAlarm.getFirst().id())) {
            return;
        }
        // Scaling reads the definition the query ran with, so an alarm stored again since then triggers none.
        MetricAlarm scaling = metricsService.enabledMetricAlarm(alarm.getAlarmName(), alarm.getRegion())
                .filter(current -> Objects.equals(revision, current.getRevision()))
                .map(AlarmEvaluator::scalingView)
                .orElse(null);
        if (scaling != null) {
            dispatch(scaling, values.get(inAlarm.getFirst().id()), alarm.getRegion());
        }
    }

    /** Whether a PromQL alarm's {@code EvaluationInterval} has passed since it last ran, to within half a tick. */
    private static boolean isDue(MetricAlarm alarm, long now) {
        Integer interval = alarm.getEvaluationInterval();
        return interval != null && alarm.getRegion() != null
                && now - alarm.getLastEvaluatedAt() >= interval * 1000L - TICK_MILLIS / 2;
    }

    /** What a query's result gives the alarm: its series by contributor id, and each one's value, in order. */
    private static CloudWatchMetricsService.PromQlRun run(PromQlValue value, Map<String, SortedMap<String, String>> returned,
                                                          Map<String, Double> values) {
        if (!(value instanceof PromQlValue.Vector vector)) {
            return CloudWatchMetricsService.PromQlRun.failed("The query must return a result of vector type.");
        }
        List<PromQlValue.Sample> samples = vector.samples();
        for (PromQlValue.Sample sample : samples.subList(0, Math.min(samples.size(), PromQlQueries.MAX_SERIES))) {
            SortedMap<String, String> attributes = new TreeMap<>(sample.labels());
            attributes.remove(PromQlSeries.NAME);
            String id = PromQlAlarmContributors.contributorId(attributes);
            if (returned.putIfAbsent(id, attributes) != null) {
                // Prometheus refuses an alerting rule's result the same way once the metric names are gone.
                return CloudWatchMetricsService.PromQlRun.failed(
                        "vector contains metrics with the same labelset after applying alert labels");
            }
            values.put(id, sample.value());
        }
        return new CloudWatchMetricsService.PromQlRun(returned, samples.size() > PromQlQueries.MAX_SERIES, null);
    }

    /**
     * The alarm as its Auto Scaling actions read it: with the threshold and the operator of the comparison with a
     * number that its query ends in, or null for a query that ends in none.
     */
    private static MetricAlarm scalingView(MetricAlarm alarm) {
        PromQlExpr expr;
        try {
            expr = unwrapped(PromQlQueries.parse(alarm.promQlCriteria().query()));
        } catch (PromQlException e) {
            return null;
        }
        if (!(expr instanceof PromQlExpr.Binary binary) || binary.returnBool()) {
            return null;
        }
        Double right = number(binary.rhs());
        Double left = number(binary.lhs());
        if ((right == null) == (left == null)) {
            return null;
        }
        String operator = COMPARISONS.get(right != null ? binary.op() : SWAPPED.getOrDefault(binary.op(), ""));
        if (operator == null) {
            return null;
        }
        MetricAlarm view = new MetricAlarm();
        view.setAlarmName(alarm.getAlarmName());
        view.setAlarmArn(alarm.getAlarmArn());
        view.setRegion(alarm.getRegion());
        view.setAlarmActions(alarm.getAlarmActions());
        view.setThreshold(right != null ? right : left);
        view.setComparisonOperator(operator);
        return view;
    }

    private static PromQlExpr unwrapped(PromQlExpr expr) {
        return expr instanceof PromQlExpr.Paren paren ? unwrapped(paren.expr()) : expr;
    }

    /** The number an operand is, a literal in any parentheses and signs, or null for any other operand. */
    private static Double number(PromQlExpr expr) {
        return switch (unwrapped(expr)) {
            case PromQlExpr.NumberLiteral literal -> literal.value();
            case PromQlExpr.Unary unary -> {
                Double inner = number(unary.expr());
                yield inner == null ? null : unary.negate() ? -inner : inner;
            }
            default -> null;
        };
    }

    /**
     * How many periods to retrieve. AWS states only that it is "a higher number of data points
     * than the number specified as Evaluation Periods", varying with period length and metric
     * resolution, without publishing the formula; its one worked example pairs
     * {@code EvaluationPeriods = 3} with an evaluation range of 5, which is what this reproduces.
     */
    private static int evaluationRange(int evaluationPeriods) {
        return evaluationPeriods + 2;
    }

    /**
     * CloudWatch's premature-transition rule, which fires when {@code TreatMissingData} is left at
     * its {@code missing} default: an alarm goes to {@code ALARM} "when the oldest available
     * breaching datapoint during the Evaluation Periods number of data points is at least as old
     * as the value of Datapoints to Alarm" and every more recent datapoint is breaching or
     * missing. A lone breach at the very end of the window ({@code - - - - X}) deliberately does
     * not qualify — the next datapoint may be non-breaching — while one that has already aged past
     * {@code DatapointsToAlarm} ({@code - - X - -}) does, even with fewer real datapoints than M.
     *
     * <p>"All other" spans the whole evaluation range, not just the most recent {@code
     * EvaluationPeriods}: a single non-breaching reading anywhere in the range disqualifies the
     * shortcut. That is what separates {@code 0 - X - -} (documented {@code OK} at
     * {@code DatapointsToAlarm = 2}) from {@code - - X - -} (documented {@code ALARM}), since the
     * two are indistinguishable across their most recent three buckets alone.</p>
     */
    private static boolean settledBreach(Double[] buckets, MetricAlarm alarm, int evaluationPeriods) {
        int datapointsToAlarm = alarm.getDatapointsToAlarm() != null
                ? alarm.getDatapointsToAlarm() : evaluationPeriods;
        int oldestBreachingAge = 0;
        for (int age = 1; age <= buckets.length; age++) {
            Double value = buckets[buckets.length - age];
            if (value == null) {
                continue;
            }
            if (!breaches(value, alarm.getComparisonOperator(), alarm.getThreshold())) {
                return false;
            }
            oldestBreachingAge = age;
        }
        return oldestBreachingAge >= datapointsToAlarm;
    }

    private static int countBreaches(List<Double> values, MetricAlarm alarm) {
        int breaching = 0;
        for (Double value : values) {
            if (breaches(value, alarm.getComparisonOperator(), alarm.getThreshold())) {
                breaching++;
            }
        }
        return breaching;
    }

    private static double latestBreachingValue(List<Double> values, MetricAlarm alarm) {
        double latest = Double.NaN;
        for (Double value : values) {
            if (breaches(value, alarm.getComparisonOperator(), alarm.getThreshold())) {
                latest = value;
            }
        }
        return latest;
    }

    private static String evaluateBreachCount(int breaching, MetricAlarm alarm, int evaluationPeriods) {
        int datapointsToAlarm = alarm.getDatapointsToAlarm() != null
                ? alarm.getDatapointsToAlarm() : evaluationPeriods;
        return breaching >= datapointsToAlarm ? "ALARM" : "OK";
    }

    private void dispatch(MetricAlarm alarm, double metricValue, String region) {
        for (String actionArn : alarm.getAlarmActions()) {
            for (AlarmActionHandler handler : handlers) {
                if (handler.supports(actionArn)) {
                    try {
                        handler.handle(actionArn, alarm, metricValue, region);
                    } catch (Exception e) {
                        LOG.warnv("Alarm action {0} failed for {1}: {2}",
                                actionArn, alarm.getAlarmName(), e.getMessage());
                    }
                    break;
                }
            }
        }
    }

    private static int bucketIndex(Instant timestamp, int period, long oldestBucket) {
        long bucket = (timestamp.getEpochSecond() / period) * period;
        return (int) ((bucket - oldestBucket) / period);
    }

    /** The percentile an alarm's {@code pNN} ExtendedStatistic names, or null when it has none. */
    private static BigDecimal percentileOf(MetricAlarm alarm) {
        if (alarm.getStatistic() != null && !alarm.getStatistic().isBlank()) {
            return null;
        }
        return CloudWatchMetricsService.percentileOf(alarm.getExtendedStatistic());
    }

    /**
     * The fewest samples a period needs before a percentile is statistically significant, below
     * which an alarm set to ignore low sample counts keeps its state: 10/(1-p) from p50 up to but
     * excluding p100, 10/p above p0 and below p50, as CloudWatch documents. Null for p0 and p100,
     * which the rule does not cover.
     */
    private static BigDecimal minimumSignificantSamples(BigDecimal percentile) {
        BigDecimal hundred = BigDecimal.valueOf(100);
        if (percentile.signum() == 0 || percentile.compareTo(hundred) >= 0) {
            return null;
        }
        BigDecimal divisor = percentile.compareTo(BigDecimal.valueOf(50)) >= 0
                ? hundred.subtract(percentile) : percentile;
        return BigDecimal.valueOf(1000).divide(divisor, MathContext.DECIMAL64);
    }

    private static boolean isEvaluable(MetricAlarm alarm) {
        return alarm.getRegion() != null
                && alarm.getMetrics().isEmpty()
                && alarm.getNamespace() != null && !alarm.getNamespace().isBlank()
                && alarm.getMetricName() != null && !alarm.getMetricName().isBlank()
                && ((alarm.getStatistic() != null && !alarm.getStatistic().isBlank()) || percentileOf(alarm) != null)
                && alarm.getPeriod() != null && alarm.getPeriod() > 0
                && alarm.getEvaluationPeriods() > 0
                && alarm.getComparisonOperator() != null;
    }

    private static boolean breaches(double value, String comparisonOperator, double threshold) {
        return switch (comparisonOperator) {
            case "GreaterThanThreshold" -> value > threshold;
            case "GreaterThanOrEqualToThreshold" -> value >= threshold;
            case "LessThanThreshold" -> value < threshold;
            case "LessThanOrEqualToThreshold" -> value <= threshold;
            default -> false;
        };
    }
}
