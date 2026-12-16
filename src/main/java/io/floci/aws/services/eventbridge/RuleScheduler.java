package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@ApplicationScoped
public class RuleScheduler implements Resettable {

    private static final Logger LOG = Logger.getLogger(RuleScheduler.class);

    private final Vertx vertx;
    private final ObjectMapper objectMapper;
    private final String defaultAccountId;
    private final String defaultRegion;
    private final TargetDispatcher dispatcher;
    private final Clock clock;
    private final ConcurrentHashMap<String, ScheduleContext> scheduleContexts = new ConcurrentHashMap<>();

    @Inject
    public RuleScheduler(Vertx vertx,
                          EmulatorConfig config,
                          ObjectMapper objectMapper,
                          TargetDispatcher dispatcher) {
        this(vertx, config, objectMapper, dispatcher, Clock.systemUTC());
    }

    /**
     * Test seam: lets cron next-fire computation and event time be exercised deterministically
     * instead of depending on wall-clock time. Production code always goes through the
     * public/{@code @Inject} constructor, which pins the system clock.
     */
    RuleScheduler(Vertx vertx,
                  EmulatorConfig config,
                  ObjectMapper objectMapper,
                  TargetDispatcher dispatcher,
                  Clock clock) {
        this.vertx = vertx;
        this.objectMapper = objectMapper;
        this.defaultAccountId = config.defaultAccountId();
        this.defaultRegion = config.defaultRegion();
        this.dispatcher = dispatcher;
        this.clock = clock;
    }

    @PreDestroy
    void shutdown() {
        scheduleContexts.values().forEach(ctx -> vertx.cancelTimer(ctx.timerId));
        scheduleContexts.clear();
        LOG.info("RuleScheduler shut down, all timers cancelled");
    }

    public void clear() {
        scheduleContexts.values().forEach(ctx -> vertx.cancelTimer(ctx.timerId));
        scheduleContexts.clear();
    }

    public void startScheduler(String ruleArn, String scheduleExpr, 
                               Supplier<ScheduleData> dataSupplier) {
        if (scheduleContexts.containsKey(ruleArn)) {
            return;
        }

        if (scheduleExpr == null || scheduleExpr.isBlank()) {
            LOG.warnv("Cannot start scheduler for rule {0}: no schedule expression", ruleArn);
            return;
        }

        try {
            if (ScheduleExpressionParser.isRateExpression(scheduleExpr)) {
                startRateScheduler(ruleArn, scheduleExpr, dataSupplier);
            } else if (ScheduleExpressionParser.isCronExpression(scheduleExpr)) {
                scheduleCronFire(ruleArn, scheduleExpr, dataSupplier, null);
            } else {
                LOG.warnv("Unknown schedule expression format for rule {0}: {1}", ruleArn, scheduleExpr);
            }
        } catch (Exception e) {
            LOG.warnv("Failed to parse schedule expression for rule {0}: {1}", ruleArn, e.getMessage());
        }
    }

    private void startRateScheduler(String ruleArn, String scheduleExpr,
                                    Supplier<ScheduleData> dataSupplier) {
        long intervalMs = ScheduleExpressionParser.parseRateToMillis(scheduleExpr);

        long timerId = vertx.setPeriodic(intervalMs, id -> tick(ruleArn, id, dataSupplier));
        if (!claimTimer(ruleArn, new ScheduleContext(timerId, scheduleExpr))) {
            return;
        }
        currentScheduleData(ruleArn, timerId, dataSupplier);
        LOG.debugv("Started rate scheduler for rule {0} with interval {1}ms", ruleArn, intervalMs);
    }

    /**
     * Arms the next cron fire. {@code previous} is the context of the fire that is re-arming,
     * or {@code null} when the rule is starting.
     */
    private void scheduleCronFire(String ruleArn, String scheduleExpr,
                                  Supplier<ScheduleData> dataSupplier, ScheduleContext previous) {
        long delayMs;
        try {
            delayMs = ScheduleExpressionParser.millisUntilNextFire(scheduleExpr, ZonedDateTime.now(clock));
        } catch (Exception e) {
            LOG.warnv("Failed to compute next fire time for rule {0}: {1}", ruleArn, e.getMessage());
            if (previous != null) {
                scheduleContexts.remove(ruleArn, previous);
            }
            return;
        }

        long timerId = vertx.setTimer(delayMs, id -> {
            tick(ruleArn, id, dataSupplier);
            ScheduleContext current = scheduleContexts.get(ruleArn);
            if (current != null && current.timerId() == id) {
                scheduleCronFire(ruleArn, scheduleExpr, dataSupplier, current);
            }
        });
        ScheduleContext next = new ScheduleContext(timerId, scheduleExpr);
        if (previous == null) {
            if (!claimTimer(ruleArn, next)) {
                return;
            }
        } else if (!scheduleContexts.replace(ruleArn, previous, next)) {
            // DeleteRule, DisableRule or a restart replaced this fire's context while it was
            // delivering. Swapping in one step means a stop is either seen here or cancels next.
            vertx.cancelTimer(timerId);
            return;
        }
        LOG.debugv("Scheduled cron fire for rule {0} in {1}ms", ruleArn, delayMs);
    }

    private boolean claimTimer(String ruleArn, ScheduleContext candidate) {
        if (scheduleContexts.putIfAbsent(ruleArn, candidate) == null) {
            return true;
        }
        vertx.cancelTimer(candidate.timerId());
        return false;
    }

    public void stopScheduler(String ruleArn) {
        ScheduleContext ctx = scheduleContexts.remove(ruleArn);
        if (ctx != null) {
            vertx.cancelTimer(ctx.timerId);
            LOG.debugv("Stopped scheduler for rule {0}", ruleArn);
        }
    }

    private ScheduleData currentScheduleData(String ruleArn, long timerId, Supplier<ScheduleData> dataSupplier) {
        ScheduleData data = dataSupplier.get();
        
        if (data == null || data.rule == null) {
            LOG.debugv("Rule {0} no longer exists, stopping its timer", ruleArn);
            vertx.cancelTimer(timerId);
            // A rule recreated under the same ARN may already have its own timer; leave that one.
            scheduleContexts.computeIfPresent(ruleArn, (arn, ctx) -> ctx.timerId() == timerId ? null : ctx);
            return null;
        }

        return data;
    }

    private void tick(String ruleArn, long timerId, Supplier<ScheduleData> dataSupplier) {
        ScheduleData data = currentScheduleData(ruleArn, timerId, dataSupplier);
        ScheduleContext current = scheduleContexts.get(ruleArn);
        if (data == null || current == null || current.timerId() != timerId) {
            return;
        }

        if (data.rule.getState() != RuleState.ENABLED) {
            LOG.debugv("Rule {0} is disabled, skipping tick", data.rule.getName());
            return;
        }

        if (data.targets.isEmpty()) {
            LOG.debugv("Rule {0} has no targets, skipping tick", data.rule.getName());
            return;
        }

        String region = data.rule.getRegion() != null ? data.rule.getRegion() : defaultRegion;
        String eventJson = buildScheduledEvent(data.rule, region);
        LOG.debugv("Rule {0} firing scheduled event", data.rule.getName());

        for (Target target : data.targets) {
            dispatcher.dispatch(data.rule.getArn(), target, eventJson, region, () -> currentTargets(dataSupplier));
        }
    }

    private static List<Target> currentTargets(Supplier<ScheduleData> dataSupplier) {
        ScheduleData current = dataSupplier.get();
        return current == null || current.rule() == null ? List.of() : current.targets();
    }

    private String buildScheduledEvent(Rule rule, String region) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("version", "0");
            node.put("id", UUID.randomUUID().toString());
            node.put("source", "aws.events");
            node.put("detail-type", "Scheduled Event");
            node.put("account", rule.getAccountId() != null ? rule.getAccountId() : defaultAccountId);
            node.put("time", Instant.now(clock).truncatedTo(ChronoUnit.SECONDS).toString());
            node.put("region", region);
            node.putArray("resources").add(rule.getArn());
            node.putObject("detail");
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            LOG.warnv("Failed to build scheduled event: {0}", e.getMessage());
            return "{\"version\":\"0\",\"source\":\"aws.events\",\"detail-type\":\"Scheduled Event\",\"detail\":{}}";
        }
    }

    public boolean isRunning(String ruleArn) {
        return scheduleContexts.containsKey(ruleArn);
    }

    public int getActiveSchedulerCount() {
        return scheduleContexts.size();
    }

    public record ScheduleData(Rule rule, List<Target> targets) {}

    private record ScheduleContext(long timerId, String scheduleExpr) {}
}
