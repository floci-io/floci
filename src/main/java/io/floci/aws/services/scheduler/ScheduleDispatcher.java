package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SweepWorker;
import io.floci.aws.core.common.XmlCharacters;
import io.floci.aws.services.scheduler.SchedulerExpressionParser.Kind;
import io.floci.aws.services.scheduler.model.DeadLetterConfig;
import io.floci.aws.services.scheduler.model.RetryPolicy;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Fires EventBridge Scheduler targets when schedules are due.
 *
 * A single background thread scans all persisted
 * schedules and invokes the target of any schedule whose next fire time has
 * passed. When a schedule last fired is stored with the schedule
 * ({@link Schedule#getLastFiredAt}), so with persistence on a restart neither fires a one-time
 * schedule again nor fires an immediate catch-up for a rate or cron schedule.
 *
 * Scope of the initial implementation:
 * <ul>
 *   <li>Expression kinds: {@code at(...)}, {@code rate(...)}, {@code cron(...)}
 *       with optional {@code ScheduleExpressionTimezone}.</li>
 *   <li>Gating: {@code State=DISABLED}, {@code StartDate}/{@code EndDate}.</li>
 *   <li>Completion: {@code ActionAfterCompletion=DELETE} removes one-time
 *       {@code at(...)} schedules once their occurrence is delivered or exhausted.</li>
 *   <li>Targets: whatever {@link ScheduleInvoker} can deliver to (SQS, Lambda,
 *       SNS, EventBridge, ECS). Unsupported targets count as failed invocations.</li>
 *   <li>Failures: each occurrence (schedule ARN + scheduled time) is retried on
 *       later ticks until its {@code RetryPolicy} is exhausted, using the AWS
 *       defaults (86400 seconds, 185 retries) for missing fields. A request the
 *       target refuses with a permanent error is not retried. Exhausted
 *       occurrences are sent to the standard SQS queue named by
 *       {@code DeadLetterConfig} with the AWS dead-letter message attributes.
 *       Pending retries do not delay later occurrences and are dropped when the
 *       schedule is disabled, updated, or deleted.</li>
 * </ul>
 */
@ApplicationScoped
public class ScheduleDispatcher implements Resettable {

    private static final Logger LOG = Logger.getLogger(ScheduleDispatcher.class);

    static final int DEFAULT_MAXIMUM_EVENT_AGE_SECONDS = 86400;
    static final int DEFAULT_MAXIMUM_RETRY_ATTEMPTS = 185;
    private static final String DEFAULT_ERROR_CODE = "AWS.Scheduler.InternalServerError";
    private static final String EXHAUSTED_BY_ATTEMPTS = "MaximumRetryAttempts";
    private static final String EXHAUSTED_BY_AGE = "MaximumEventAgeInSeconds";

    private final SchedulerService schedulerService;
    private final ScheduleInvoker invoker;
    private final SqsService sqsService;
    private final String baseUrl;
    private final RegionResolver regionResolver;
    private final long tickIntervalSeconds;
    private final SweepWorker worker;
    private final ConcurrentHashMap<Occurrence, Delivery> pendingRetries = new ConcurrentHashMap<>();

    @Inject
    public ScheduleDispatcher(SchedulerService schedulerService,
                              ScheduleInvoker invoker,
                              SqsService sqsService,
                              EmulatorConfig config,
                              RegionResolver regionResolver) {
        this(schedulerService, invoker, sqsService, config, regionResolver, null, Clock.systemUTC());
    }

    ScheduleDispatcher(SchedulerService schedulerService,
                       ScheduleInvoker invoker,
                       SqsService sqsService,
                       EmulatorConfig config,
                       RegionResolver regionResolver,
                       ScheduledExecutorService executor,
                       Clock clock) {
        this.schedulerService = schedulerService;
        this.invoker = invoker;
        this.sqsService = sqsService;
        this.baseUrl = config.baseUrl();
        this.regionResolver = regionResolver;
        EmulatorConfig.SchedulerServiceConfig scheduler = config.services().scheduler();
        boolean enabled = scheduler.enabled() && scheduler.invocationEnabled();
        this.tickIntervalSeconds = scheduler.tickIntervalSeconds();
        if (executor == null) {
            this.worker = new SweepWorker("scheduler-dispatcher", enabled, tickIntervalSeconds, false, this::dispatchDueSchedules);
        } else {
            this.worker = new SweepWorker("scheduler-dispatcher", tickIntervalSeconds, false, this::dispatchDueSchedules,
                    enabled ? executor : null, clock);
        }
    }

    void onStart(@Observes StartupEvent ignored) {
        if (!worker.active()) {
            LOG.info("Scheduler dispatcher disabled by configuration");
            return;
        }
        worker.start();
        LOG.infov("Scheduler dispatcher started (delay between scans {0}s)", tickIntervalSeconds);
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        worker.stop();
    }

    @Override
    public void beforeReset() {
        worker.pause();
    }

    @Override
    public void clear() {
        pendingRetries.clear();
    }

    @Override
    public void afterReset() {
        worker.resume();
    }

    void tick(Instant now) {
        worker.tick(now);
    }

    private void dispatchDueSchedules(Instant now) {
        List<Schedule> schedules = schedulerService.listAllSchedules();
        // Retry only occurrences that failed on earlier ticks, and retry them after evaluation so a
        // schedule deleted on completion is not evaluated again from this tick's stale listing.
        Set<Occurrence> dueRetries = Set.copyOf(pendingRetries.keySet());
        for (Schedule schedule : schedules) {
            try {
                evaluate(schedule, now);
            } catch (Exception e) {
                LOG.warnv("Failed to evaluate schedule {0}: {1}", schedule.getArn(), e.getMessage());
            }
        }
        retryPending(dueRetries, schedules, now);
    }

    private void retryPending(Set<Occurrence> dueRetries, List<Schedule> schedules, Instant now) {
        if (dueRetries.isEmpty()) {
            return;
        }
        Map<String, Schedule> schedulesByArn = new HashMap<>();
        for (Schedule schedule : schedules) {
            schedulesByArn.put(schedule.getArn(), schedule);
        }
        for (Occurrence occurrence : dueRetries) {
            Delivery delivery = pendingRetries.get(occurrence);
            if (delivery == null) {
                continue;
            }
            Schedule schedule = schedulesByArn.get(occurrence.scheduleArn());
            if (isStale(schedule, delivery)) {
                pendingRetries.remove(occurrence);
                LOG.debugv("Dropped pending retry for {0}: schedule deleted, disabled, or updated",
                        occurrence.scheduleArn());
                continue;
            }
            if (delivery.nextAttemptAt() != null && now.isBefore(delivery.nextAttemptAt())) {
                continue;
            }
            try {
                if (hasExpired(schedule, occurrence, now)) {
                    exhaust(schedule, occurrence, delivery, EXHAUSTED_BY_AGE);
                } else {
                    attempt(schedule, occurrence, delivery.nextRetry(), now);
                }
            } catch (Exception e) {
                LOG.warnv("Failed to retry schedule {0}: {1}", occurrence.scheduleArn(), e.getMessage());
            }
        }
    }

    private void evaluate(Schedule schedule, Instant now) {
        if (!"ENABLED".equalsIgnoreCase(schedule.getState())) {
            return;
        }
        if (schedule.getStartDate() != null && now.isBefore(schedule.getStartDate())) {
            return;
        }
        if (schedule.getEndDate() != null && now.isAfter(schedule.getEndDate())) {
            return;
        }
        if (schedule.getScheduleExpression() == null || schedule.getTarget() == null) {
            return;
        }

        Kind kind;
        try {
            kind = SchedulerExpressionParser.classify(schedule.getScheduleExpression());
        } catch (IllegalArgumentException e) {
            LOG.warnv("Unsupported expression on schedule {0}: {1}",
                    schedule.getArn(), schedule.getScheduleExpression());
            return;
        }

        Instant nextFire = computeNextFire(schedule, kind, now);
        if (nextFire == null || now.isBefore(nextFire)) {
            return;
        }

        // Record the fire before delivering so a failing occurrence never holds back the next one.
        recordFire(schedule, now);
        String executionId = ScheduleInvoker.newExecutionId();
        attempt(schedule, new Occurrence(schedule.getArn(), nextFire),
                Delivery.first(kind, schedule, executionId), now);
    }

    private Instant computeNextFire(Schedule schedule, Kind kind, Instant now) {
        String expr = schedule.getScheduleExpression();
        String tz = schedule.getScheduleExpressionTimezone();
        Instant lastFire = schedule.getLastFiredAt();

        return switch (kind) {
            case AT -> {
                // Fired once its time came, unless it has fired since: an update to a later time re-arms it.
                Instant at = SchedulerExpressionParser.parseAt(expr, tz);
                yield lastFire != null && !lastFire.isBefore(at) ? null : at;
            }
            case RATE -> {
                long intervalMs = SchedulerExpressionParser.parseRateMillis(expr);
                if (lastFire != null) {
                    yield lastFire.plusMillis(intervalMs);
                }
                yield schedule.getStartDate() != null ? schedule.getStartDate()
                        : schedule.getCreationDate() != null ? schedule.getCreationDate() : now;
            }
            case CRON -> {
                Instant base = lastFire != null ? lastFire
                        : schedule.getCreationDate() != null ? schedule.getCreationDate() : now.minusSeconds(1);
                yield SchedulerExpressionParser.nextCronFire(expr, base, tz);
            }
        };
    }

    private void attempt(Schedule schedule, Occurrence occurrence, Delivery delivery, Instant now) {
        String requestBody = invoker.materializeRequest(schedule, occurrence.scheduledAt(),
                delivery.executionId(), delivery.attemptNumber());
        delivery = delivery.withRequestBody(requestBody);
        try {
            invoker.invoke(schedule, occurrence.scheduledAt(), delivery.executionId(), delivery.attemptNumber());
        } catch (Exception e) {
            LOG.warnv("Schedule {0} invocation failed: {1}", schedule.getArn(), e.getMessage());
            Delivery failed = delivery.failedWith(e, now);
            if (failed.retryAttempts() >= maximumRetryAttempts(schedule)) {
                exhaust(schedule, occurrence, failed, EXHAUSTED_BY_ATTEMPTS);
            } else if (isPermanent(e)) {
                exhaust(schedule, occurrence, failed, null);
            } else if (hasExpired(schedule, occurrence, now)) {
                exhaust(schedule, occurrence, failed, EXHAUSTED_BY_AGE);
            } else {
                pendingRetries.put(occurrence, failed);
            }
            return;
        }
        LOG.infov("Fired schedule {0} in group {1}", schedule.getName(), schedule.getGroupName());
        resolve(schedule, occurrence, delivery);
    }

    private static boolean isPermanent(Exception e) {
        return e instanceof AwsException aws && aws.getHttpStatus() < 500 && !aws.isThrottling();
    }

    private void exhaust(Schedule schedule, Occurrence occurrence, Delivery delivery, String condition) {
        if (condition == null) {
            LOG.warnv("Schedule {0} occurrence {1} failed with permanent error {2} after {3} retries",
                    schedule.getArn(), occurrence.scheduledAt(), delivery.errorCode(), delivery.retryAttempts());
        } else {
            LOG.warnv("Schedule {0} occurrence {1} exhausted by {2} after {3} retries",
                    schedule.getArn(), occurrence.scheduledAt(), condition, delivery.retryAttempts());
        }
        sendToDeadLetter(schedule, occurrence, delivery, condition);
        resolve(schedule, occurrence, delivery);
    }

    private void resolve(Schedule schedule, Occurrence occurrence, Delivery delivery) {
        pendingRetries.remove(occurrence);
        if (delivery.kind() != Kind.AT || !isDeleteAfterCompletion(schedule)) {
            return;
        }
        try {
            schedulerService.deleteScheduleForAccount(
                    schedule.getAccountId(), schedule.getName(), schedule.getGroupName(), regionOf(schedule));
        } catch (Exception e) {
            LOG.warnv("Post-completion delete failed for {0}: {1}", schedule.getArn(), e.getMessage());
        }
    }

    private void sendToDeadLetter(Schedule schedule, Occurrence occurrence, Delivery delivery, String condition) {
        Target target = schedule.getTarget();
        DeadLetterConfig deadLetterConfig = target.getDeadLetterConfig();
        if (deadLetterConfig == null || deadLetterConfig.getArn() == null
                || deadLetterConfig.getArn().isBlank()) {
            return;
        }
        String queueArn = deadLetterConfig.getArn();
        if (!isStandardSqsQueueArn(queueArn)) {
            LOG.warnv("Skipping dead-letter delivery for schedule {0}: {1} is not a standard SQS queue ARN",
                    schedule.getArn(), queueArn);
            return;
        }

        String requestBody = delivery.requestBody() != null ? delivery.requestBody() : "{}";
        // AWS drops the payload once SQS refused the target's characters, even when the escaped body would pass.
        boolean invalidPayload = "InvalidMessageContents".equals(delivery.errorCode())
                || XmlCharacters.firstDisallowed(requestBody) >= 0;
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("CONTAINS_INVALID_PAYLOAD", stringAttribute(String.valueOf(invalidPayload)));
        attributes.put("ERROR_CODE", stringAttribute(delivery.errorCode()));
        attributes.put("ERROR_MESSAGE", stringAttribute(delivery.errorMessage()));
        attributes.put("EXECUTION_ID", stringAttribute(delivery.executionId()));
        if (condition != null) {
            attributes.put("EXHAUSTED_RETRY_CONDITION", stringAttribute(condition));
        }
        attributes.put("IS_PAYLOAD_TRUNCATED", stringAttribute(String.valueOf(invalidPayload)));
        attributes.put("RETRY_ATTEMPTS", stringAttribute(String.valueOf(delivery.retryAttempts())));
        attributes.put("SCHEDULED_TIME", stringAttribute(
                ScheduleInvoker.formatScheduledTime(occurrence.scheduledAt())));
        attributes.put("SCHEDULE_ARN", stringAttribute(schedule.getArn()));
        attributes.put("TARGET_ARN", stringAttribute(target.getArn()));

        String body = invalidPayload ? "{}" : requestBody;
        // A dead letter that cannot be sent is logged, never thrown: the occurrence is resolved all the same.
        try {
            String queueUrl = AwsArnUtils.arnToQueueUrl(queueArn, baseUrl);
            String queueRegion = AwsArnUtils.regionOrDefault(queueArn, regionOf(schedule));
            // Sent as the execution role, as AWS sends it: a role that may not send to the queue leaves nothing there.
            Optional<String> refused = invoker.deadLetterRefusal(schedule, queueUrl, body, queueRegion);
            if (refused.isPresent()) {
                LOG.warnv("Schedule {0} sent nothing to its dead-letter queue {1}: {2}", schedule.getArn(), queueArn,
                        refused.get());
                return;
            }
            sqsService.sendMessage(queueUrl, body, null, null, null, attributes, queueRegion);
        } catch (Exception e) {
            LOG.warnv("Dead-letter delivery failed for schedule {0}: {1}", schedule.getArn(), e.getMessage());
        }
    }

    private static boolean isStale(Schedule current, Delivery delivery) {
        return current == null
                || current.getTarget() == null
                || !"ENABLED".equalsIgnoreCase(current.getState())
                || !Objects.equals(current.getLastModificationDate(), delivery.lastModificationDate());
    }

    private static boolean hasExpired(Schedule schedule, Occurrence occurrence, Instant now) {
        return now.isAfter(occurrence.scheduledAt().plusSeconds(maximumEventAgeSeconds(schedule)));
    }

    private static int maximumEventAgeSeconds(Schedule schedule) {
        RetryPolicy retryPolicy = schedule.getTarget().getRetryPolicy();
        return retryPolicy != null && retryPolicy.getMaximumEventAgeInSeconds() != null
                ? retryPolicy.getMaximumEventAgeInSeconds()
                : DEFAULT_MAXIMUM_EVENT_AGE_SECONDS;
    }

    private static int maximumRetryAttempts(Schedule schedule) {
        RetryPolicy retryPolicy = schedule.getTarget().getRetryPolicy();
        return retryPolicy != null && retryPolicy.getMaximumRetryAttempts() != null
                ? retryPolicy.getMaximumRetryAttempts()
                : DEFAULT_MAXIMUM_RETRY_ATTEMPTS;
    }

    private static boolean isStandardSqsQueueArn(String arn) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return "sqs".equals(parsed.service())
                    && !parsed.resource().isBlank()
                    && !parsed.resource().endsWith(".fifo");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static MessageAttributeValue stringAttribute(String value) {
        return new MessageAttributeValue(value, "String");
    }

    private void recordFire(Schedule schedule, Instant now) {
        schedule.setLastFiredAt(now);
        schedulerService.recordFire(schedule, regionOf(schedule), now);
    }

    private static boolean isDeleteAfterCompletion(Schedule schedule) {
        return "DELETE".equalsIgnoreCase(schedule.getActionAfterCompletion());
    }

    private String regionOf(Schedule schedule) {
        return regionResolver.regionOf(schedule.getArn());
    }

    private record Occurrence(String scheduleArn, Instant scheduledAt) {
    }

    private record Delivery(Kind kind, Instant lastModificationDate, String executionId,
                            int retryAttempts, String errorCode, String errorMessage,
                            String requestBody, Instant nextAttemptAt) {

        static Delivery first(Kind kind, Schedule schedule, String executionId) {
            return new Delivery(kind, schedule.getLastModificationDate(), executionId, 0, null, null,
                    null, null);
        }

        Delivery withRequestBody(String body) {
            return new Delivery(kind, lastModificationDate, executionId, retryAttempts, errorCode, errorMessage,
                    body, nextAttemptAt);
        }

        /** The 1-based number of the attempt this delivery makes: the first attempt plus its retries. */
        int attemptNumber() {
            return retryAttempts + 1;
        }

        /** Each attempted invocation gets its own execution id, as AWS documents for the context attribute. */
        Delivery nextRetry() {
            return new Delivery(kind, lastModificationDate, ScheduleInvoker.newExecutionId(), retryAttempts + 1,
                    errorCode, errorMessage, requestBody, null);
        }

        Delivery failedWith(Exception e, Instant now) {
            String code = e instanceof AwsException aws && aws.getErrorCode() != null
                    ? aws.getErrorCode()
                    : DEFAULT_ERROR_CODE;
            String message = e.getMessage() != null && !e.getMessage().isBlank()
                    ? e.getMessage()
                    : e.getClass().getSimpleName();
            long delaySeconds = Math.min(86400L, 60L << Math.min(retryAttempts, 11));
            return new Delivery(kind, lastModificationDate, executionId, retryAttempts, code, message,
                    requestBody, now.plusSeconds(delaySeconds));
        }
    }
}
