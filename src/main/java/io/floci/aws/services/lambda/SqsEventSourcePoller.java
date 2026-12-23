package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.pipes.PipesFilterMatcher;
import io.floci.aws.services.sqs.SqsEventRecordBuilder;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.core.lifecycle.Resettable;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Polls SQS queues on behalf of Lambda Event Source Mappings.
 * Uses Vert.x periodic timers so polling is non-blocking.
 * Injects LambdaExecutorService + LambdaTargetResolver directly (not LambdaService)
 * to avoid a circular CDI dependency.
 */
@ApplicationScoped
public class SqsEventSourcePoller implements Resettable {

    private static final Logger LOG = Logger.getLogger(SqsEventSourcePoller.class);

    /** AWS SQS default visibility timeout, used as the retry backoff when a queue has none configured. */
    private static final int DEFAULT_RETRY_VISIBILITY_SECONDS = 30;

    private final Vertx vertx;
    private final SqsService sqsService;
    private final LambdaExecutorService executorService;
    private final LambdaTargetResolver targetResolver;
    private final EsmStore esmStore;
    private final long pollIntervalMs;
    private final int initTimeoutSeconds;
    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final PipesFilterMatcher filterMatcher;
    private final ConcurrentHashMap<String, Long> timerIds = new ConcurrentHashMap<>();
    // Tracks ESMs that are receiving a batch, so one thread at a time reads the queue for a mapping
    private final ConcurrentHashMap<String, Boolean> activePolls = new ConcurrentHashMap<>();
    // Batches each ESM is delivering now, capped by its MaximumConcurrency. Only ever raised inside the
    // activePolls-guarded section, so the cap cannot be passed.
    private final ConcurrentHashMap<String, Integer> activeInvocations = new ConcurrentHashMap<>();
    // Underfilled batches held open by MaximumBatchingWindowInSeconds, keyed by ESM uuid. Only ever
    // mutated inside the activePolls-guarded section, so one thread touches a given entry at a time.
    private final ConcurrentHashMap<String, PendingBatch> pendingBatches = new ConcurrentHashMap<>();
    // Wall clock for the batching-window deadline; overridable so tests can advance it without sleeping.
    private volatile LongSupplier clockMs = System::currentTimeMillis;
    private final ExecutorService pollExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "esm-poller");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public SqsEventSourcePoller(Vertx vertx, SqsService sqsService,
                                LambdaExecutorService executorService,
                                LambdaTargetResolver targetResolver,
                                EsmStore esmStore, EmulatorConfig config,
                                ObjectMapper objectMapper,
                                PipesFilterMatcher filterMatcher) {
        this.vertx = vertx;
        this.sqsService = sqsService;
        this.executorService = executorService;
        this.targetResolver = targetResolver;
        this.esmStore = esmStore;
        this.pollIntervalMs = config.services().lambda().pollIntervalMs();
        this.initTimeoutSeconds = Math.max(0, config.services().lambda().initTimeoutSeconds());
        this.baseUrl = config.effectiveBaseUrl();
        this.objectMapper = objectMapper;
        this.filterMatcher = filterMatcher;
    }

    public void startPersistedPollers() {
        List<EventSourceMapping> esms = esmStore.listAll();
        for (EventSourceMapping esm : esms) {
            if (esm.isEnabled() && AwsArnUtils.isArnFor(esm.getEventSourceArn(), "sqs")) {
                startPolling(esm);
            }
        }
        LOG.infov("SqsEventSourcePoller initialized, {0} ESM(s) active", timerIds.size());
    }

    @PreDestroy
    void shutdown() {
        pollExecutor.shutdownNow();
        timerIds.values().forEach(vertx::cancelTimer);
        timerIds.clear();
        LOG.info("SqsEventSourcePoller shut down, all timers cancelled");
    }

    public void clear() {
        timerIds.values().forEach(vertx::cancelTimer);
        timerIds.clear();
        activePolls.clear();
        activeInvocations.clear();
        pendingBatches.clear();
    }

    /** Test seam: replace the wall clock used for the batching-window deadline. */
    void setClockForTest(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    /** Messages received across earlier polls that a batching window is still holding open. */
    private static final class PendingBatch {
        final List<Message> messages = new ArrayList<>();
        final Map<String, ReceivedMessage> receivedById = new HashMap<>();
        long windowStartedAtMs;
    }

    /** The receipt handle and visibility one receive gave a message. */
    private record ReceivedMessage(String receiptHandle, Instant visibleAt) {
    }

    public void startPolling(EventSourceMapping esm) {
        if (timerIds.containsKey(esm.getUuid())) {
            return; // already polling
        }
        String uuid = esm.getUuid();
        String accountId = esm.getAccountId();
        long timerId = vertx.setPeriodic(pollIntervalMs, id -> {
            // Re-fetch from storage on each tick so updates (batchSize, enabled) are visible.
            // Use account-scoped lookup since this runs outside request scope.
            esmStore.getForAccount(accountId, uuid).ifPresent(latest -> {
                if (latest.isEnabled()) {
                    pollAndInvoke(latest);
                }
            });
        });
        timerIds.put(uuid, timerId);
        LOG.debugv("Started polling ESM {0} → {1} every {2}ms",
                esm.getUuid(), esm.getQueueUrl(), pollIntervalMs);
    }

    public void stopPolling(String uuid) {
        Long timerId = timerIds.remove(uuid);
        pendingBatches.remove(uuid);
        if (timerId != null) {
            vertx.cancelTimer(timerId);
            LOG.debugv("Stopped polling ESM {0}", uuid);
        }
    }

    /**
     * Starts one tick's work for a mapping. The returned future completes once every batch the tick
     * started has been delivered. Package-private (not private) only so unit tests can drive a single
     * poll directly and wait for it to finish through the returned future.
     */
    Future<?> pollAndInvoke(EventSourceMapping esm) {
        return pollAndInvoke(esm, maximumConcurrency(esm));
    }

    /**
     * Receives one batch and invokes the function with it, and meanwhile starts on the next batch, up to
     * {@code batches} of them. A tick's batches are bounded so that invocations which end at once, as
     * throttled ones do, cannot run through the whole queue.
     */
    private CompletableFuture<Void> pollAndInvoke(EventSourceMapping esm, int batches) {
        String uuid = esm.getUuid();
        if (activePolls.putIfAbsent(uuid, Boolean.TRUE) != null) {
            return CompletableFuture.completedFuture(null);
        }
        // Receive nothing while every slot is taken: the messages stay visible to other consumers, and
        // their visibility timeout does not run while they wait for a slot.
        if (activeInvocations.getOrDefault(uuid, 0) >= maximumConcurrency(esm)) {
            activePolls.remove(uuid);
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> tick = new CompletableFuture<>();
        try {
            pollExecutor.execute(() -> {
                CompletableFuture<Void> later = CompletableFuture.completedFuture(null);
                try {
                    ReceivedBatch batch = null;
                    try {
                        batch = receiveBatch(esm);
                        if (batch != null) {
                            activeInvocations.merge(uuid, 1, Integer::sum);
                        }
                    } catch (Exception e) {
                        logPollError(esm, e);
                    } finally {
                        activePolls.remove(uuid);
                    }
                    if (batch == null) {
                        return;
                    }
                    try {
                        if (batches > 1 && timerIds.containsKey(uuid)) {
                            later = pollAndInvoke(esm, batches - 1);
                        }
                        deliverBatch(esm, batch);
                    } catch (Exception e) {
                        logPollError(esm, e);
                    } finally {
                        activeInvocations.computeIfPresent(uuid, (key, running) -> running > 1 ? running - 1 : null);
                    }
                } finally {
                    // The tick ends with the last of the batches it chained, not with its own.
                    later.whenComplete((done, failure) -> tick.complete(null));
                }
            });
        } catch (RuntimeException e) {
            activePolls.remove(uuid);
            throw e;
        }
        return tick;
    }

    /** A mapping with no MaximumConcurrency invokes one batch at a time: see docs/services/lambda.md. */
    private static int maximumConcurrency(EventSourceMapping esm) {
        Integer configured = esm.getMaximumConcurrency();
        return configured == null ? 1 : Math.max(1, configured);
    }

    private static void logPollError(EventSourceMapping esm, Exception e) {
        LOG.warnv("ESM {0}: poll/invoke error: {1} ({2})",
                esm.getUuid(), e.getMessage(), e.getClass().getSimpleName());
    }

    /** A batch ready to deliver, with the receipt each of its messages was received under. */
    private record ReceivedBatch(LambdaFunction function, List<Message> messages,
                                 Map<String, ReceivedMessage> receivedById) {
    }

    /** Receives the mapping's next batch, or returns null while there is none to deliver yet. */
    private ReceivedBatch receiveBatch(EventSourceMapping esm) {
        // Look up the function first so we can set an appropriate visibility
        // timeout: fn.timeout + 30s keeps messages hidden while Lambda runs.
        // Use account-scoped lookup since this runs outside request scope.
        LambdaFunction fn = targetResolver.resolveMappingTarget(esm).orElse(null);
        if (fn == null) {
            LOG.warnv("ESM {0}: function {1} not found in region {2}, skipping",
                    esm.getUuid(), esm.getFunctionName(), esm.getRegion());
            return null;
        }

        // MaximumBatchingWindowInSeconds holds an underfilled batch open: keep messages
        // received across earlier polls invisible and only invoke once the batch fills or
        // the window since the first buffered message expires.
        int window = esm.getMaximumBatchingWindowInSeconds() == null
                ? 0 : esm.getMaximumBatchingWindowInSeconds();
        // A message can be buffered for the whole window, wait out a cold start's Init
        // budget and then be processed for the full function timeout, so visibility has to
        // cover all three plus AWS's 30s margin, not the largest of them. Otherwise a long
        // invoke can outlive the visibility and another consumer receives the message,
        // causing a duplicate delivery and a stale handle.
        int visibilityTimeout = fn.getTimeout() + Math.max(window, 0) + initTimeoutSeconds + 30;

        PendingBatch pending = pendingBatches.get(esm.getUuid());
        int alreadyBuffered = pending != null ? pending.messages.size() : 0;
        int wanted = Math.max(1, esm.getBatchSize() - alreadyBuffered);

        List<Message> received = sqsService.receiveMessage(
                esm.getQueueUrl(), Math.min(10, wanted), visibilityTimeout, 0, esm.getRegion());

        List<Message> messages;
        Map<String, ReceivedMessage> receivedById;
        if (window <= 0) {
            // No window, or one that was just turned off: deliver now, draining anything a
            // previous positive window had buffered so those messages are not stranded
            // until their visibility expires (and cannot be replayed if the window returns).
            List<Message> batch = pending != null ? pending.messages : new ArrayList<>();
            receivedById = pending != null ? pending.receivedById : new HashMap<>();
            pendingBatches.remove(esm.getUuid());
            batch.addAll(received);
            recordReceipts(received, receivedById);
            if (batch.isEmpty()) {
                return null;
            }
            messages = batch;
        } else {
            if (pending == null) {
                pending = new PendingBatch();
                pendingBatches.put(esm.getUuid(), pending);
            }
            if (pending.messages.isEmpty() && !received.isEmpty()) {
                pending.windowStartedAtMs = clockMs.getAsLong();
            }
            pending.messages.addAll(received);
            recordReceipts(received, pending.receivedById);
            if (pending.messages.isEmpty()) {
                return null;
            }
            boolean batchFull = pending.messages.size() >= esm.getBatchSize();
            boolean windowElapsed =
                    clockMs.getAsLong() - pending.windowStartedAtMs >= window * 1000L;
            if (!batchFull && !windowElapsed) {
                return null;
            }
            messages = new ArrayList<>(pending.messages);
            receivedById = new HashMap<>(pending.receivedById);
            pendingBatches.remove(esm.getUuid());
        }
        return new ReceivedBatch(fn, messages, receivedById);
    }

    private void deliverBatch(EventSourceMapping esm, ReceivedBatch batch) {
        LambdaFunction fn = batch.function();
        List<Message> messages = batch.messages();
        Map<String, ReceivedMessage> receivedById = batch.receivedById();
        LOG.infov("ESM {0}: received {1} message(s)", esm.getUuid(), messages.size());

        // Apply FilterCriteria. AWS consumes (permanently deletes) filtered-out SQS messages, so
        // non-matching messages are deleted immediately: leaving them would redeliver every
        // visibility window forever and never reach the DLQ. A batch that matches nothing
        // short-circuits without invoking.
        List<Message> matched = messages;
        JsonNode filterParams = EsmFilterCriteriaUtils.matcherSourceParameters(objectMapper, esm.getFilterCriteria());
        if (filterParams != null) {
            List<JsonNode> recordNodes = new ArrayList<>(messages.size());
            for (Message m : messages) {
                recordNodes.add(buildSqsRecordNode(m, esm));
            }
            matched = EsmFilterCriteriaUtils.selectMatched(
                    messages, recordNodes, filterMatcher.applyFilterCriteria(recordNodes, filterParams));
            Set<Message> keep = Collections.newSetFromMap(new IdentityHashMap<>());
            keep.addAll(matched);
            for (Message m : messages) {
                if (!keep.contains(m)) {
                    try {
                        sqsService.deleteMessage(esm.getQueueUrl(), receivedHandle(m, receivedById), esm.getRegion());
                    } catch (Exception e) {
                        LOG.warnv("ESM {0}: failed to delete filtered-out message {1}: {2}",
                                esm.getUuid(), m.getMessageId(), e.getMessage());
                    }
                }
            }
            if (matched.isEmpty()) {
                return;
            }
        }

        String eventJson = buildSqsEvent(matched, esm);
        LOG.infov("ESM {0}: invoking function {1}", esm.getUuid(), fn.getFunctionName());
        InvokeResult result;
        try {
            String qualifier = LambdaTargetResolver.mappingQualifier(esm);
            result = qualifier == null
                    ? executorService.invoke(fn, eventJson.getBytes(), InvocationType.RequestResponse)
                    : executorService.invoke(fn, eventJson.getBytes(), InvocationType.RequestResponse, 0, qualifier);
        } catch (AwsException e) {
            if ("TooManyRequestsException".equals(e.getErrorCode())) {
                LOG.infov("ESM {0}: function {1} throttled, messages will return to queue after visibility timeout",
                        esm.getUuid(), fn.getFunctionName());
                return;
            }
            throw e;
        }

        if (result.getFunctionError() == null) {
            // Only the delivered (matched) messages are subject to delete/return here; filtered-out
            // messages were already deleted above, so a batchItemFailure id that names one is inert.
            Set<String> failedIds = extractBatchItemFailures(esm, result, messages);
            List<Message> toDelete = failedIds.isEmpty()
                    ? matched
                    : matched.stream().filter(m -> !failedIds.contains(m.getMessageId())).toList();
            LOG.infov("ESM {0}: Lambda succeeded, deleting {1} of {2} delivered message(s) ({3} reported as failed)",
                    esm.getUuid(), toDelete.size(), matched.size(), failedIds.size());
            for (Message msg : toDelete) {
                try {
                    sqsService.deleteMessage(esm.getQueueUrl(),
                            receivedHandle(msg, receivedById), esm.getRegion());
                } catch (Exception e) {
                    LOG.warnv("Failed to delete message {0}: {1}",
                            msg.getMessageId(), e.getMessage());
                }
            }
            // Reported partial-batch failures are not deleted; return them to the
            // queue immediately so they can be retried/redriven rather than sitting
            // in-flight for the full execution-cover visibility window.
            if (!failedIds.isEmpty()) {
                List<Message> toReturn = matched.stream()
                        .filter(m -> failedIds.contains(m.getMessageId())).toList();
                returnMessagesToQueue(esm, toReturn, receivedById);
            }
        } else {
            LOG.warnv("ESM {0}: Lambda returned error [{1}], returning {2} delivered message(s) to queue for retry/redrive",
                    esm.getUuid(), result.getFunctionError(), matched.size());
            returnMessagesToQueue(esm, matched, receivedById);
        }
    }

    /**
     * Returns failed messages to the source queue by resetting their visibility timeout
     * to the queue's own {@code VisibilityTimeout}. The poller hides messages for
     * {@code fn.timeout + 30s} to cover execution time, but on failure that long window
     * would keep the message in-flight (and therefore not redelivered nor redriven) far
     * longer than the queue's own visibility/redrive policy intends. Shrinking the window
     * back to the queue's visibility timeout lets the next poll re-receive them — matching
     * AWS's redelivery cadence rather than spinning a tight retry loop (which resetting to
     * 0 would cause for a persistently failing function) — so ApproximateReceiveCount
     * climbs and the queue's RedrivePolicy moves them to the DLQ once
     * {@code maxReceiveCount} is exceeded.
     *
     * <p>A message whose visibility changed during the invocation keeps it, as on AWS, where the
     * mapping leaves a failed message's visibility alone: the function may have called
     * ChangeMessageVisibility, or another consumer may have received the message since. The reset
     * uses the handle and visibility this mapping's receive recorded, never the live message's,
     * which a later receive replaces.
     */
    private void returnMessagesToQueue(EventSourceMapping esm, List<Message> messages,
                                       Map<String, ReceivedMessage> receivedById) {
        int retryVisibility = retryVisibilityTimeout(esm);
        for (Message msg : messages) {
            ReceivedMessage receipt = receivedById.get(msg.getMessageId());
            if (receipt == null) {
                LOG.warnv("ESM {0}: no receive recorded for message {1}, leaving its visibility as it is",
                        esm.getUuid(), msg.getMessageId());
                continue;
            }
            try {
                boolean returned = sqsService.changeMessageVisibilityIfUnchanged(esm.getQueueUrl(),
                        receipt.receiptHandle(), receipt.visibleAt(), retryVisibility, esm.getRegion());
                if (!returned) {
                    LOG.debugv("ESM {0}: message {1} keeps the visibility set during the invocation",
                            esm.getUuid(), msg.getMessageId());
                }
            } catch (Exception e) {
                LOG.warnv("ESM {0}: failed to return message {1} to queue: {2}",
                        esm.getUuid(), msg.getMessageId(), e.getMessage());
            }
        }
    }

    /**
     * The receipt handle this mapping received the message under. The live message's handle is the
     * newest delivery's, which a later receive replaces while an earlier invocation still runs, so a
     * delete with it would remove a delivery this batch does not own.
     */
    private static String receivedHandle(Message msg, Map<String, ReceivedMessage> receivedById) {
        ReceivedMessage receipt = receivedById.get(msg.getMessageId());
        return receipt == null ? msg.getReceiptHandle() : receipt.receiptHandle();
    }

    /**
     * Received messages are the queue's live instances, which a ChangeMessageVisibility call or a
     * later receive updates during the invocation, so the handle and visibility each receive gave
     * them are recorded separately.
     */
    private static void recordReceipts(List<Message> received, Map<String, ReceivedMessage> receivedById) {
        for (Message msg : received) {
            receivedById.put(msg.getMessageId(), new ReceivedMessage(msg.getReceiptHandle(), msg.getVisibleAt()));
        }
    }

    /**
     * The visibility timeout to apply when returning a failed message to the queue: the
     * queue's configured {@code VisibilityTimeout}, or the AWS default of 30s when unset
     * or unreadable. This governs how soon the message is retried/redriven.
     */
    private int retryVisibilityTimeout(EventSourceMapping esm) {
        try {
            String vt = sqsService.getQueueAttributes(
                    esm.getQueueUrl(), List.of("VisibilityTimeout"), esm.getRegion())
                    .get("VisibilityTimeout");
            if (vt != null) {
                return Math.max(0, Integer.parseInt(vt));
            }
        } catch (Exception e) {
            LOG.debugv("ESM {0}: could not read VisibilityTimeout, using default {1}s backoff: {2}",
                    esm.getUuid(), DEFAULT_RETRY_VISIBILITY_SECONDS, e.getMessage());
        }
        return DEFAULT_RETRY_VISIBILITY_SECONDS;
    }

    /**
     * Message IDs the function reported as failed via {@code ReportBatchItemFailures}, following
     * the AWS success/failure conditions: an empty or null list, or an empty or null response, is
     * a complete success, while invalid JSON, a non-array list, an entry without
     * {@code itemIdentifier}, or an empty, null or unknown identifier fails the whole batch, so
     * every received message is reported as failed and the delivered ones are returned to the
     * queue. Identifiers are validated against the received batch, so a filtered-out message's
     * id stays inert rather than failing the batch.
     */
    private Set<String> extractBatchItemFailures(EventSourceMapping esm, InvokeResult result,
                                                 List<Message> received) {
        if (!esm.isReportBatchItemFailures() || result.getPayload() == null || result.getPayload().length == 0) {
            return Set.of();
        }
        Set<String> receivedIds = received.stream().map(Message::getMessageId).collect(Collectors.toSet());
        try {
            JsonNode failures = objectMapper.readTree(result.getPayload()).get("batchItemFailures");
            if (failures == null || failures.isNull()) {
                return Set.of();
            }
            if (!failures.isArray()) {
                return failWholeBatch(esm, receivedIds, "batchItemFailures is not an array");
            }
            Set<String> failedIds = new HashSet<>();
            for (JsonNode item : failures) {
                JsonNode id = item.get("itemIdentifier");
                if (id == null || id.isNull() || JsonNodes.asText(id).isEmpty()) {
                    return failWholeBatch(esm, receivedIds, "entry has a missing, null or empty itemIdentifier");
                }
                if (!receivedIds.contains(JsonNodes.asText(id))) {
                    return failWholeBatch(esm, receivedIds,
                            "itemIdentifier " + JsonNodes.asText(id) + " is not in the received batch");
                }
                failedIds.add(JsonNodes.asText(id));
            }
            return failedIds;
        } catch (Exception e) {
            return failWholeBatch(esm, receivedIds, "response is not valid JSON: " + e.getMessage());
        }
    }

    private Set<String> failWholeBatch(EventSourceMapping esm, Set<String> receivedIds, String reason) {
        LOG.warnv("ESM {0}: malformed batchItemFailures response ({1}), failing the whole batch",
                esm.getUuid(), reason);
        return receivedIds;
    }

    String buildSqsEvent(List<Message> messages, EventSourceMapping esm) {
        try {
            ArrayNode records = objectMapper.createArrayNode();
            for (Message msg : messages) {
                records.add(buildSqsRecordNode(msg, esm));
            }
            ObjectNode root = objectMapper.createObjectNode();
            root.set("Records", records);
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"Records\":[]}";
        }
    }

    /**
     * Builds the single SQS record node: top-level {@code body} plus attributes and metadata. This is both
     * the delivery record shape and the structure an SQS filter pattern matches against (patterns nest under
     * {@code body}; the matcher auto-reparses a JSON body).
     */
    private ObjectNode buildSqsRecordNode(Message msg, EventSourceMapping esm) {
        return SqsEventRecordBuilder.build(objectMapper, msg, esm.getEventSourceArn(), esm.getRegion(), clockMs);
    }

    /**
     * Derives a queue URL from an SQS ARN.
     * arn:aws:sqs:REGION:ACCOUNT:QUEUE_NAME → {baseUrl}/ACCOUNT/QUEUE_NAME
     */
    public String queueArnToUrl(String arn) {
        return AwsArnUtils.arnToQueueUrl(arn, baseUrl);
    }
}
