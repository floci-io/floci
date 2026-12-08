package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Delivers the events a subscriber's filters matched to its target, in batches of at most {@code MaxBatchSize}. An
 * Amazon SQS queue gets one message per event of a batch, with the queue parameters {@code SqsParameters} gives. An
 * AWS Lambda function gets a JSON array of events, which {@code LambdaParameters} shapes. With a {@code MaxBatchSize}
 * of 1 the function gets the event alone. {@code Transformer.Type} decides the form of an event, {@code RAW} its data
 * unchanged, {@code WITH_METADATA} its data, metadata and system metadata, and {@code JSONATA} what the expression
 * gives. A transformation that fails takes only its event out of the batch, and a parameter that fails fails the whole
 * batch. A failed batch is retried and then dead-lettered as the subscriber's {@code RetryPolicy} and
 * {@code OnFailureConfiguration} say. A retry evaluates the transformer and the parameters again.
 */
@ApplicationScoped
public class EventBridgeV2Delivery {

    private static final Logger LOG = Logger.getLogger(EventBridgeV2Delivery.class);

    private static final int DEFAULT_MAX_BATCH_SIZE = 10;
    private static final int DEFAULT_MAX_RETRY_ATTEMPTS = 5;
    private static final long DEFAULT_MAX_EVENT_AGE_SECONDS = 300;
    private static final int MAX_BACKOFF_EXPONENT = 10;
    private static final String COMPUTE_EXECUTION_ERROR = "COMPUTE_EXECUTION_ERROR";
    // Lambda reads the first JSON value of a payload and ignores what follows it.
    private static final ObjectReader PAYLOAD_READER = JsonMapper.builder().build().reader()
            .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String COMPUTE_EXECUTION_ERROR_MESSAGE = "The delivery failed. Use this record's error code "
            + "and request id when investigating, and contact AWS Support if the failure persists.";

    sealed interface Batch permits LambdaBatch, QueueBatch {

        SubscriberV2 subscriber();

        List<PublishedEvent> published();

        /** The failure of an attempt already made, or of a transformation, which the batch holds from the start. */
        Failure failure();

        Instant firstAttempt();

        Batch withFailure(Failure failed, Instant attempted);

        /** Whether the events still have to be evaluated and split. */
        boolean waiting();
    }

    /**
     * The elements are the text each event adds to the payload. They are null for a waiting batch, and empty for a
     * batch whose transformation failed.
     */
    record LambdaBatch(SubscriberV2 subscriber, List<PublishedEvent> published, List<String> elements,
                       boolean singleEvent, Failure failure, Instant firstAttempt) implements Batch {

        String payload() {
            return singleEvent ? elements.get(0) : "[" + String.join(",", elements) + "]";
        }

        @Override
        public LambdaBatch withFailure(Failure failed, Instant attempted) {
            return new LambdaBatch(subscriber, published, elements, singleEvent, failed, attempted);
        }

        @Override
        public boolean waiting() {
            return elements == null;
        }
    }

    record QueueBatch(SubscriberV2 subscriber, List<PublishedEvent> published, List<Entry> entries,
                      Failure failure, Instant firstAttempt) implements Batch {

        @Override
        public QueueBatch withFailure(Failure failed, Instant attempted) {
            return new QueueBatch(subscriber, published, entries, failed, attempted);
        }

        @Override
        public boolean waiting() {
            return entries == null;
        }
    }

    record Failure(String errorCode, String errorMessage, String targetRequestId) {
    }

    /** A transformation or a parameter that cannot be evaluated, which fails the batch the event is in. */
    static final class DeliveryFailureException extends RuntimeException {

        private final transient Failure failure;

        DeliveryFailureException(Failure failure) {
            super(failure.errorMessage());
            this.failure = failure;
        }

        Failure failure() {
            return failure;
        }
    }

    record QueueAttribute(String name, String dataType, String stringValue, String binaryValue) {
    }

    record QueueParameters(List<QueueAttribute> attributes, Integer delaySeconds, String groupId,
                           String deduplicationId) {
    }

    /** A failed transformation leaves the body null and a failed parameter leaves the parameters null. */
    record Entry(PublishedEvent event, String body, QueueParameters parameters, Failure failure) {

        int size() {
            int size = body == null ? 0 : SqsService.computeMessageSize(body, null);
            if (parameters != null) {
                for (QueueAttribute attribute : parameters.attributes()) {
                    size += SqsService.messageAttributeSize(attribute.name(), attribute.dataType(),
                            attribute.stringValue(), attribute.binaryValue());
                }
            }
            return size;
        }
    }

    @FunctionalInterface
    interface Sleeper {
        boolean sleep(Duration duration, OrderedQueue<?> scope) throws InterruptedException;
    }

    private final SqsService sqsService;
    private final LambdaService lambdaService;
    private final String baseUrl;
    private final Clock clock;
    private final Sleeper sleeper;
    private final EventExpressions expressions;

    @Inject
    public EventBridgeV2Delivery(SqsService sqsService, LambdaService lambdaService, EmulatorConfig config,
                                 Clock clock, JsonataEvaluator jsonata) {
        this(sqsService, lambdaService, config, clock, jsonata, (duration, scope) -> scope.awaitClosed(duration));
    }

    EventBridgeV2Delivery(SqsService sqsService, LambdaService lambdaService, EmulatorConfig config, Clock clock,
                          JsonataEvaluator jsonata, Sleeper sleeper) {
        this.sqsService = sqsService;
        this.lambdaService = lambdaService;
        this.baseUrl = config.baseUrl();
        this.clock = clock;
        this.sleeper = sleeper;
        this.expressions = new EventExpressions(jsonata);
    }

    /**
     * Makes the batches to send for the events one publish matched to the subscriber, in sequence order. Nothing is
     * sent here. The caller makes the first attempt of a queue's batches on the publishing thread, and queues a
     * function's batches to invoke in order, so a slow function holds up neither the publisher nor the bus.
     * A FIFO subscriber gets one waiting batch, because its events are evaluated when their turn comes. So does a
     * function with a {@code JSONATA} transformer, because its expressions do not run on the publishing thread.
     */
    List<Batch> deliver(SubscriberV2 subscriber, List<PublishedEvent> events) {
        if (isOrdered(subscriber) || isFunction(subscriber) && "JSONATA".equals(transformerType(subscriber))) {
            return List.of(waiting(subscriber, events));
        }
        return split(subscriber, events);
    }

    /**
     * Evaluates the events into batches. An event whose transformation failed is a batch of its own that holds the
     * failure. An UNORDERED subscriber's other events stay together and the failed batches come last. A FIFO
     * subscriber gets its first batch only, and the events after it as a waiting batch. AWS does not count the message
     * attributes in the size here.
     */
    List<Batch> split(SubscriberV2 subscriber, List<PublishedEvent> events) {
        int maxBatchSize = maxBatchSize(subscriber);
        long maxBytes = isFunction(subscriber) ? Long.MAX_VALUE : SqsService.AWS_MAXIMUM_MESSAGE_SIZE;
        boolean ordered = isOrdered(subscriber);
        List<List<Entry>> groups = new ArrayList<>();
        List<List<Entry>> failed = new ArrayList<>();
        List<Entry> current = null;
        long bytes = 0;
        int next = 0;
        while (next < events.size()) {
            boolean full = current == null || current.size() >= maxBatchSize;
            if (ordered && next > 0 && full) {
                break;
            }
            Entry entry = transform(subscriber, events.get(next));
            full = full || bytes + entry.size() > maxBytes;
            if (ordered && next > 0 && (full || entry.body() == null)) {
                break;
            }
            next++;
            if (entry.body() == null) {
                failed.add(List.of(entry));
                continue;
            }
            if (full) {
                current = new ArrayList<>();
                groups.add(current);
                bytes = 0;
            }
            current.add(entry);
            bytes += entry.size();
        }
        groups.addAll(failed);
        List<Batch> batches = new ArrayList<>();
        groups.forEach(entries -> batches.add(batch(subscriber, entries)));
        if (next < events.size()) {
            batches.add(waiting(subscriber, events.subList(next, events.size())));
        }
        batches.replaceAll(this::withParameters);
        return batches;
    }

    private static Batch waiting(SubscriberV2 subscriber, List<PublishedEvent> events) {
        return isFunction(subscriber)
                ? new LambdaBatch(subscriber, events, null, maxBatchSize(subscriber) == 1, null, null)
                : new QueueBatch(subscriber, events, null, null, null);
    }

    /** The batch of the evaluated entries. When several failed, it holds the last failure. */
    private static Batch batch(SubscriberV2 subscriber, List<Entry> entries) {
        List<PublishedEvent> events = entries.stream().map(Entry::event).toList();
        Failure failure = null;
        for (Entry entry : entries) {
            if (entry.failure() != null) {
                failure = entry.failure();
            }
        }
        if (!isFunction(subscriber)) {
            return new QueueBatch(subscriber, events, entries, failure, null);
        }
        List<String> elements = failure == null ? entries.stream().map(Entry::body).toList() : List.of();
        return new LambdaBatch(subscriber, events, elements, maxBatchSize(subscriber) == 1, failure, null);
    }

    private static boolean isFunction(SubscriberV2 subscriber) {
        return AwsArnUtils.isArnFor(JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn")), "lambda");
    }

    private static boolean isOrdered(SubscriberV2 subscriber) {
        return "FIFO".equals(subscriber.getType());
    }

    private static int maxBatchSize(SubscriberV2 subscriber) {
        return subscriber.getBatchConfiguration() == null ? DEFAULT_MAX_BATCH_SIZE
                : JsonNodes.asInt(subscriber.getBatchConfiguration().path("MaxBatchSize"), DEFAULT_MAX_BATCH_SIZE);
    }

    /** The text an event adds to a function's payload. A string a {@code JSONATA} expression gives is not quoted. */
    private String element(SubscriberV2 subscriber, PublishedEvent event) {
        JsonNode transformer = subscriber.getTransformer();
        return switch (transformerType(subscriber)) {
            case "JSONATA" -> expressions.transform(jsonataExpression(transformer), event.withMetadata(),
                    clock.instant());
            case "WITH_METADATA" -> event.withMetadata().toString();
            default -> event.rawElement().toString();
        };
    }

    /**
     * Delivers the batch from a background worker. A failure is retried and then dead-lettered. A FIFO subscriber's
     * retries wait on the calling thread, so its later batches wait too. An UNORDERED subscriber's retries run on
     * their own thread. A batch that already holds a failure goes straight to its retries. A waiting batch is split
     * here, and the parts are delivered in order. A retry ends without sending or dead-lettering once {@code scope},
     * the subscriber's queue, is closed.
     */
    void invoke(Batch batch, OrderedQueue<?> scope) {
        invoke(List.of(batch), 0, scope);
    }

    private void invoke(List<Batch> batches, int retries, OrderedQueue<?> scope) {
        Deque<Batch> pending = new ArrayDeque<>(batches);
        while (!pending.isEmpty() && !scope.isClosed()) {
            Batch batch = pending.poll();
            if (batch.waiting()) {
                pending.addAll(split(batch.subscriber(), batch.published()));
                continue;
            }
            Instant firstAttempt = batch.firstAttempt() == null ? clock.instant() : batch.firstAttempt();
            Failure failure = attempt(batch);
            if (failure == null) {
                continue;
            }
            if (isOrdered(batch.subscriber())) {
                retry(batch, scope, failure, retries, firstAttempt);
            } else {
                retryInBackground(batch, scope, failure, retries);
            }
        }
    }

    /** Retries the batch on its own thread after the attempt that failed with {@code failure}. */
    void retryInBackground(Batch batch, OrderedQueue<?> scope, Failure failure) {
        retryInBackground(batch, scope, failure, 0);
    }

    private void retryInBackground(Batch batch, OrderedQueue<?> scope, Failure failure, int retries) {
        Instant ageStart = ingestionTime(batch, clock.instant());
        Thread.ofVirtual().name("eventbridgev2-retry").start(() -> retry(batch, scope, failure, retries, ageStart));
    }

    /** The failure the batch already holds, or else the result of one attempt to send it on the calling thread. */
    Failure attempt(Batch batch) {
        return batch.failure() != null ? batch.failure() : send(batch);
    }

    private Failure send(Batch batch) {
        return switch (batch) {
            case LambdaBatch lambda -> attemptLambda(lambda);
            case QueueBatch queued -> attemptQueue(queued);
        };
    }

    private Failure attemptLambda(LambdaBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        JsonNode configuration = subscriber.getInvokeConfiguration();
        String functionArn = JsonNodes.asText(configuration.path("TargetArn"));
        InvocationType type = "EVENT".equals(JsonNodes.asText(configuration.path("LambdaParameters").path("InvocationType")))
                ? InvocationType.Event : InvocationType.RequestResponse;
        String qualifier;
        String durableExecutionName;
        try {
            ArrayNode events = JsonNodeFactory.instance.arrayNode();
            batch.published().forEach(event -> events.add(event.withMetadata()));
            Instant now = clock.instant();
            JsonNode parameters = configuration.path("LambdaParameters");
            durableExecutionName = expressions.parameter(text(parameters, "DurableExecutionName"), events, now);
            // TenantId and InvocationTimeoutSeconds are not applied, but one that fails fails the batch.
            expressions.parameter(text(parameters, "TenantId"), events, now);
            qualifier = expressions.parameter(text(parameters, "Qualifier"), events, now);
            expressions.parameter(text(parameters, "InvocationTimeoutSeconds"), events, now);
        } catch (DeliveryFailureException e) {
            return e.failure();
        }
        byte[] payload = batch.payload().getBytes(StandardCharsets.UTF_8);
        if ("JSONATA".equals(transformerType(subscriber)) && payload.length > 0) {
            try {
                if (PAYLOAD_READER.readTree(payload).isMissingNode()) {
                    return new Failure("CUSTOMER_VALIDATION", "Could not parse request body into json: Could not "
                            + "parse payload into json: No payload content found", UUID.randomUUID().toString());
                }
            } catch (JacksonException e) {
                return new Failure("CUSTOMER_VALIDATION", "Could not parse request body into json: Could not parse "
                        + "payload into json: " + e.getOriginalMessage() + "\n at [Source: REDACTED "
                        + "(`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: "
                        + e.getLocation().getLineNr() + ", column: " + e.getLocation().getColumnNr() + "]",
                        UUID.randomUUID().toString());
            }
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
            InvokeResult result = RequestScopes.callAs(arn.accountId(), arn.region(), () -> lambdaService.invoke(
                    arn.region(), functionArn, qualifier, payload, type, null, durableExecutionName));
            if (type == InvocationType.RequestResponse && result != null && result.getFunctionError() != null) {
                LOG.warnv("EventBridge V2 subscriber {0} invoked {1} and the function failed: {2}",
                        subscriber.getArn(), functionArn, result.getFunctionError());
                return new Failure(COMPUTE_EXECUTION_ERROR, COMPUTE_EXECUTION_ERROR_MESSAGE, null);
            }
            LOG.debugv("EventBridge V2 subscriber {0} invoked {1} with {2} events", subscriber.getArn(),
                    functionArn, batch.published().size());
            return null;
        } catch (RuntimeException e) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to invoke {1}: {2}", subscriber.getArn(), functionArn,
                    e.getMessage());
            if (e instanceof AwsException aws && "ResourceNotFoundException".equals(aws.getErrorCode())) {
                String requestId = UUID.randomUUID().toString();
                return new Failure("RESOURCE_NOT_FOUND", "Function not found: "
                        + qualifiedArn(functionArn, qualifier) + " (Service: Lambda, Status Code: 404, Request ID: "
                        + requestId + ") (SDK Attempt Count: 1)", requestId);
            }
            return new Failure(COMPUTE_EXECUTION_ERROR, COMPUTE_EXECUTION_ERROR_MESSAGE, null);
        }
    }

    private static String text(JsonNode parameters, String name) {
        JsonNode value = parameters.get(name);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static String qualifiedArn(String functionArn, String qualifier) {
        String resource = AwsArnUtils.parse(functionArn).resource();
        if (resource.indexOf(':', resource.indexOf(':') + 1) >= 0) {
            return functionArn;
        }
        return functionArn + ":" + (qualifier == null ? "$LATEST" : qualifier);
    }

    /**
     * Retries the batch after the {@code made} retries so far. Each retry evaluates the transformer and the parameters
     * again after the wait.
     */
    private void retry(Batch batch, OrderedQueue<?> scope, Failure lastFailure, int made, Instant ageStart) {
        SubscriberV2 subscriber = batch.subscriber();
        List<PublishedEvent> events = batch.published();
        int[] retries = new int[events.size()];
        Arrays.fill(retries, made);
        int first = 0;
        Batch sent = batch;
        Failure failure = lastFailure;
        while (true) {
            if (failure != null) {
                Duration delay = retryDelay(retries[first] + 1);
                String condition = exhaustedCondition(subscriber, retries[first], delay, ageStart);
                if (condition == null) {
                    boolean cancelled;
                    try {
                        cancelled = sleeper.sleep(delay, scope);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        LOG.warnv("EventBridge V2 subscriber {0} stopped retrying after {1} retries: interrupted",
                                subscriber.getArn(), retries[first]);
                        return;
                    }
                    if (cancelled || scope.isClosed()) {
                        LOG.debugv("EventBridge V2 subscriber {0} dropped a pending retry: the subscriber is gone",
                                subscriber.getArn());
                        return;
                    }
                    condition = exhaustedCondition(subscriber, retries[first], Duration.ZERO, ageStart);
                }
                if (condition != null) {
                    deadLetter(sent, scope, failure, condition, retries[first]);
                    failure = null;
                }
            }
            if (failure == null) {
                first += sent.published().size();
                if (first == events.size()) {
                    return;
                }
            }
            int retry = retries[first] + 1;
            List<Batch> parts = split(subscriber, events.subList(first, events.size()));
            if (scope.isClosed()) {
                return;
            }
            if (!isOrdered(subscriber) && parts.size() > 1) {
                invoke(parts, retry, scope);
                return;
            }
            sent = parts.getFirst();
            Arrays.fill(retries, first, first + sent.published().size(), retry);
            failure = attempt(sent);
        }
    }

    /** Evaluates the parameters of a queue batch that is only transformed. Any other batch stays as it is. */
    private Batch withParameters(Batch batch) {
        if (!(batch instanceof QueueBatch queued) || queued.waiting()) {
            return batch;
        }
        return batch(queued.subscriber(), queued.entries().stream()
                .map(entry -> withParameters(queued.subscriber(), entry)).toList());
    }

    // AWS waits about 0.5 s before the first retry and four times longer before each later one.
    static Duration retryDelay(int retry) {
        return Duration.ofMillis(500L << (2 * Math.min(retry - 1, MAX_BACKOFF_EXPONENT)));
    }

    private String exhaustedCondition(SubscriberV2 subscriber, int retries, Duration nextDelay, Instant ageStart) {
        JsonNode policy = subscriber.getRetryPolicy();
        int maxRetryAttempts = policy == null ? DEFAULT_MAX_RETRY_ATTEMPTS
                : JsonNodes.asInt(policy.path("MaxRetryAttempts"), DEFAULT_MAX_RETRY_ATTEMPTS);
        if (retries >= maxRetryAttempts) {
            return "MaximumRetryAttempts";
        }
        long maxEventAgeSeconds = policy == null ? DEFAULT_MAX_EVENT_AGE_SECONDS
                : JsonNodes.asLong(policy.path("MaxEventAgeInSeconds"), DEFAULT_MAX_EVENT_AGE_SECONDS);
        Instant now = clock.instant();
        Instant deadline = ageStart.plusSeconds(maxEventAgeSeconds);
        return now.plus(nextDelay).isAfter(deadline) ? "MaximumEventAgeInSeconds" : null;
    }

    private static Instant ingestionTime(Batch batch, Instant fallback) {
        Instant earliest = null;
        for (PublishedEvent event : batch.published()) {
            Instant ingested = ingestionTime(event);
            if (ingested != null && (earliest == null || ingested.isBefore(earliest))) {
                earliest = ingested;
            }
        }
        return earliest == null ? fallback : earliest;
    }

    private static Instant ingestionTime(PublishedEvent event) {
        String ingested = JsonNodes.asText(event.systemMetadata().path("aws:IngestionTime"), null);
        return ingested == null ? null : Instant.parse(ingested);
    }

    private void deadLetter(Batch batch, OrderedQueue<?> scope, Failure failure, String condition,
                            int retries) {
        SubscriberV2 subscriber = batch.subscriber();
        if (scope.isClosed()) {
            LOG.debugv("EventBridge V2 subscriber {0} dropped a failed batch: the subscriber is gone",
                    subscriber.getArn());
            return;
        }
        LOG.warnv("EventBridge V2 subscriber {0} gave up on a batch: error {1}, condition {2}", subscriber.getArn(),
                failure.errorCode(), condition);
        String queueArn = subscriber.getOnFailureConfiguration() == null ? null
                : JsonNodes.asText(subscriber.getOnFailureConfiguration().path("Arn"), null);
        if (queueArn == null) {
            return;
        }
        if (!ServiceEventsConfigurations.isQueueArn(queueArn)) {
            LOG.warnv("EventBridge V2 subscriber {0} has a dead-letter queue {1} that is not a plain SQS queue ARN, "
                    + "so nothing was sent", subscriber.getArn(), queueArn);
            return;
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(subscriber.getArn());
        AwsArnUtils.Arn queue = AwsArnUtils.parse(queueArn);
        if (!owner.region().equals(queue.region()) || !owner.accountId().equals(queue.accountId())) {
            LOG.warnv("EventBridge V2 subscriber {0} has a dead-letter queue {1} in another Region or account, "
                    + "so nothing was sent", subscriber.getArn(), queueArn);
            return;
        }
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("BUS_ARN", new MessageAttributeValue(subscriber.getEventBusArn(), "String"));
        attributes.put("SUBSCRIBER_ARN", new MessageAttributeValue(subscriber.getArn(), "String"));
        attributes.put("TARGET_ARN", new MessageAttributeValue(targetArn, "String"));
        attributes.put("ERROR_CODE", new MessageAttributeValue(failure.errorCode(), "String"));
        attributes.put("ERROR_MESSAGE", new MessageAttributeValue(failure.errorMessage(), "String"));
        attributes.put("EXHAUSTED_RETRY_CONDITION", new MessageAttributeValue(condition, "String"));
        attributes.put("RETRY_ATTEMPTS", new MessageAttributeValue(String.valueOf(retries), "String"));
        try {
            String body = deadLetterBody(batch, failure, condition, retries, targetArn);
            boolean fifo = queue.resource().endsWith(".fifo");
            JsonNode first = batch.published().get(0).systemMetadata();
            String groupId = JsonNodes.asText(first.path("EventGroupId"), null);
            String deduplicationId = fifo ? JsonNodes.asText(first.path("aws:EventId"), null) : null;
            RequestScopes.callAs(queue.accountId(), queue.region(), () -> sqsService.sendMessage(
                    AwsArnUtils.arnToQueueUrl(queueArn, baseUrl), body, 0, groupId, deduplicationId, attributes,
                    queue.region()));
        } catch (RuntimeException e) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to dead-letter a batch to {1}: {2}", subscriber.getArn(),
                    queueArn, e.getMessage());
        }
    }

    private String deadLetterBody(Batch batch, Failure failure, String condition, int retries,
                                  String targetArn) {
        SubscriberV2 subscriber = batch.subscriber();
        ObjectNode letter = JsonNodeFactory.instance.objectNode();
        letter.put("id", UUID.randomUUID().toString());
        letter.put("version", "1.0");
        letter.put("busArn", subscriber.getEventBusArn());
        letter.put("subscriberArn", subscriber.getArn());
        letter.put("targetArn", targetArn);
        letter.put("errorCode", failure.errorCode());
        letter.put("errorMessage", failure.errorMessage());
        letter.put("exhaustedRetryCondition", condition);
        letter.put("retryAttempts", retries);
        ArrayNode failedMessages = letter.putArray("failedMessages");
        Instant fallback = clock.instant();
        for (PublishedEvent event : batch.published()) {
            ObjectNode message = failedMessages.addObject();
            copyText(event.systemMetadata(), "aws:EventId", message, "eventId");
            copyText(event.systemMetadata(), "EventGroupId", message, "eventGroupId");
            copyText(event.systemMetadata(), "DeduplicationId", message, "deduplicationId");
            Instant ingested = ingestionTime(event);
            message.put("timestamp", WebhookEvents.INGESTION_TIME.format(ingested == null ? fallback : ingested));
            if (failure.targetRequestId() != null) {
                message.put("targetRequestId", failure.targetRequestId());
            }
        }
        return letter.toString();
    }

    private static void copyText(JsonNode from, String name, ObjectNode to, String target) {
        if (from.hasNonNull(name)) {
            to.put(target, JsonNodes.asText(from.get(name)));
        }
    }

    private Failure attemptQueue(QueueBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        String queueArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        Failure failure;
        try {
            AwsArnUtils.Arn queue = AwsArnUtils.parse(queueArn);
            String queueUrl = AwsArnUtils.arnToQueueUrl(queueArn, baseUrl);
            failure = RequestScopes.callAs(queue.accountId(), queue.region(),
                    () -> sendEntries(batch.entries(), queue, queueUrl));
        } catch (RuntimeException e) {
            LOG.warnv(e, "EventBridge V2 subscriber {0} failed to send a batch to {1}", subscriber.getArn(),
                    queueArn);
            failure = new Failure(COMPUTE_EXECUTION_ERROR, COMPUTE_EXECUTION_ERROR_MESSAGE, null);
        }
        if (failure != null) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to deliver a batch to {1}: error {2}",
                    subscriber.getArn(), queueArn, failure.errorCode());
        } else {
            LOG.debugv("EventBridge V2 subscriber {0} delivered {1} events to {2}", subscriber.getArn(),
                    batch.published().size(), queueArn);
        }
        return failure;
    }

    private Entry transform(SubscriberV2 subscriber, PublishedEvent event) {
        try {
            return new Entry(event, isFunction(subscriber) ? element(subscriber, event)
                    : transformedBody(subscriber, event), null, null);
        } catch (DeliveryFailureException e) {
            return new Entry(event, null, null, e.failure());
        }
    }

    private Entry withParameters(SubscriberV2 subscriber, Entry entry) {
        if (entry.body() == null) {
            return entry;
        }
        try {
            return new Entry(entry.event(), entry.body(), queueParameters(subscriber.getInvokeConfiguration()
                    .path("SqsParameters"), entry.event()), null);
        } catch (DeliveryFailureException e) {
            return new Entry(entry.event(), entry.body(), null, e.failure());
        }
    }

    private String transformedBody(SubscriberV2 subscriber, PublishedEvent event) {
        if ("JSONATA".equals(transformerType(subscriber))) {
            return expressions.transform(jsonataExpression(subscriber.getTransformer()), event.withMetadata(),
                    clock.instant());
        }
        return body(subscriber, event);
    }

    private QueueParameters queueParameters(JsonNode parameters, PublishedEvent event) {
        Instant now = clock.instant();
        JsonNode events = event.withMetadata();
        List<QueueAttribute> attributes = queueAttributes(parameters.path("MessageAttributes"), events, now);
        String delay = expressions.parameter(text(parameters, "DelaySeconds"), events, now);
        String groupId = expressions.parameter(text(parameters, "MessageGroupId"), events, now);
        String deduplicationId = expressions.parameter(text(parameters, "MessageDeduplicationId"), events, now);
        return new QueueParameters(attributes, delay == null ? null : delaySeconds(delay), groupId, deduplicationId);
    }

    private static int delaySeconds(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION",
                    "delaySeconds must be a valid integer, got: " + value, null));
        }
    }

    private Failure sendEntries(List<Entry> entries, AwsArnUtils.Arn queue, String queueUrl) {
        try {
            checkRequest(entries, queue, queueUrl);
        } catch (AwsException e) {
            if ("AWS.SimpleQueueService.NonExistentQueue".equals(e.getErrorCode())) {
                String requestId = UUID.randomUUID().toString();
                return new Failure("RESOURCE_NOT_FOUND", "The specified queue does not exist. (Service: Sqs, "
                        + "Status Code: 400, Request ID: " + requestId + ") (SDK Attempt Count: 1)", requestId);
            }
            return new Failure("CUSTOMER_VALIDATION", e.getMessage(), UUID.randomUUID().toString());
        }
        Set<String> refused = new LinkedHashSet<>();
        for (Entry entry : entries) {
            if (entry.body().isEmpty()) {
                refused.add("EmptyValue");
                continue;
            }
            try {
                Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
                for (QueueAttribute attribute : entry.parameters().attributes()) {
                    attributes.put(attribute.name(), SqsService.messageAttributeValue(attribute.name(),
                            attribute.dataType(), attribute.stringValue(), attribute.binaryValue()));
                }
                QueueParameters parameters = entry.parameters();
                sqsService.sendMessage(queueUrl, entry.body(), parameters.delaySeconds(), parameters.groupId(),
                        parameters.deduplicationId(), attributes.isEmpty() ? null : attributes, queue.region());
            } catch (AwsException e) {
                refused.add(e.getErrorCode());
            } catch (RuntimeException e) {
                LOG.warnv(e, "EventBridge V2 failed to send an entry to {0}", queueUrl);
                refused.add("InternalFailure");
            }
        }
        if (refused.isEmpty()) {
            return null;
        }
        return new Failure("PARTIAL_BATCH_FAILURE", "The target rejected one or more batch entries. "
                + "Target error codes: " + String.join(", ", refused) + ".", null);
    }

    private void checkRequest(List<Entry> entries, AwsArnUtils.Arn queue, String queueUrl) {
        int totalSize = 0;
        List<Integer> delays = new ArrayList<>();
        for (Entry entry : entries) {
            totalSize += entry.size();
            delays.add(entry.parameters().delaySeconds());
        }
        sqsService.validateBatchPayloadSize(queueUrl, queue.region(), totalSize);
        sqsService.validateBatchDelaySeconds(queueUrl, queue.region(), delays);
        if (queue.resource().endsWith(".fifo") && entries.stream()
                .anyMatch(entry -> entry.parameters().groupId() == null || entry.parameters().groupId().isEmpty())) {
            throw new AwsException("MissingParameter", "The request must contain the parameter MessageGroupId.", 400);
        }
    }

    static String body(SubscriberV2 subscriber, PublishedEvent event) {
        if (withMetadata(subscriber)) {
            return event.withMetadata().toString();
        }
        if (event.rawData() != null) {
            return event.rawData();
        }
        JsonNode data = event.data();
        return data.isString() ? data.stringValue(null) : data.toString();
    }

    private static boolean withMetadata(SubscriberV2 subscriber) {
        return "WITH_METADATA".equals(transformerType(subscriber));
    }

    private static String transformerType(SubscriberV2 subscriber) {
        JsonNode transformer = subscriber.getTransformer();
        return transformer == null ? "RAW" : JsonNodes.asText(transformer.path("Type"), "RAW");
    }

    private static String jsonataExpression(JsonNode transformer) {
        return JsonNodes.asText(transformer.path("JsonataConfiguration").path("Expression"));
    }

    private List<QueueAttribute> queueAttributes(JsonNode attributes, JsonNode events, Instant now) {
        Map<String, QueueAttribute> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> attribute : attributes.properties()) {
            String name = expressions.parameter(attribute.getKey(), events, now);
            if (name == null) {
                throw customerValidation("SqsParameters.MessageAttributes name resolved to null");
            }
            JsonNode value = attribute.getValue();
            String dataType = JsonNodes.asText(value.path("DataType"), "String");
            QueueAttribute resolvedAttribute;
            if (value.hasNonNull("BinaryValue")) {
                resolvedAttribute = new QueueAttribute(name, dataType, null,
                        JsonNodes.asText(value.get("BinaryValue")));
            } else {
                String stringValue = expressions.parameter(JsonNodes.asText(value.path("StringValue"), ""), events,
                        now);
                resolvedAttribute = new QueueAttribute(name, dataType, stringValue == null ? "" : stringValue, null);
            }
            if (resolved.put(name, resolvedAttribute) != null) {
                throw customerValidation("SqsParameters.MessageAttributes contains multiple names that resolve to \""
                        + name + "\"");
            }
        }
        return new ArrayList<>(resolved.values());
    }

    private static DeliveryFailureException customerValidation(String message) {
        return new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION", message, null));
    }
}
