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
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Delivers the events a subscriber's filters matched to its target, in batches of at most {@code MaxBatchSize}. An
 * Amazon SQS queue gets one message per event of a batch, whose body {@code Transformer.Type} decides, {@code RAW}
 * the event's data unchanged and {@code WITH_METADATA} its data, metadata and system metadata, with the queue
 * parameters {@code SqsParameters} gives. An AWS Lambda function gets a JSON array of events in those forms, which
 * {@code LambdaParameters} shapes. With a {@code MaxBatchSize} of 1 the function gets the event alone. A failed
 * batch is retried and then dead-lettered as the subscriber's {@code RetryPolicy} and {@code OnFailureConfiguration}
 * say. A retry sends the whole batch again.
 */
@ApplicationScoped
public class EventBridgeV2Delivery {

    private static final Logger LOG = Logger.getLogger(EventBridgeV2Delivery.class);

    private static final int DEFAULT_MAX_BATCH_SIZE = 10;
    private static final int DEFAULT_MAX_RETRY_ATTEMPTS = 5;
    private static final long DEFAULT_MAX_EVENT_AGE_SECONDS = 300;
    private static final int MAX_BACKOFF_EXPONENT = 10;
    private static final String COMPUTE_EXECUTION_ERROR = "COMPUTE_EXECUTION_ERROR";
    private static final String COMPUTE_EXECUTION_ERROR_MESSAGE = "The delivery failed. Use this record's error code "
            + "and request id when investigating, and contact AWS Support if the failure persists.";

    sealed interface Batch permits LambdaBatch, QueueBatch {

        SubscriberV2 subscriber();

        List<PublishedEvent> published();
    }

    record LambdaBatch(SubscriberV2 subscriber, String qualifier, String durableExecutionName,
                       ArrayNode events, boolean singleEvent, List<PublishedEvent> published) implements Batch {

        JsonNode payload() {
            return singleEvent ? events.get(0) : events;
        }
    }

    /** The failure of an attempt already made, when the batch is handed to a worker to retry it. */
    record QueueBatch(SubscriberV2 subscriber, List<PublishedEvent> published, Failure failure) implements Batch {

        QueueBatch withFailure(Failure failed) {
            return new QueueBatch(subscriber, published, failed);
        }
    }

    record Failure(String errorCode, String errorMessage, String targetRequestId) {
    }

    private static final class InvalidParameterException extends RuntimeException {

        InvalidParameterException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record QueueAttribute(String name, String dataType, String stringValue, String binaryValue) {
    }

    private record QueueEntry(String body, Integer delaySeconds, String groupId, String deduplicationId,
                              List<QueueAttribute> attributes) {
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

    @Inject
    public EventBridgeV2Delivery(SqsService sqsService, LambdaService lambdaService, EmulatorConfig config,
                                 Clock clock) {
        this(sqsService, lambdaService, config, clock, (duration, scope) -> scope.awaitClosed(duration));
    }

    EventBridgeV2Delivery(SqsService sqsService, LambdaService lambdaService, EmulatorConfig config, Clock clock,
                          Sleeper sleeper) {
        this.sqsService = sqsService;
        this.lambdaService = lambdaService;
        this.baseUrl = config.baseUrl();
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * Splits the events one publish matched to the subscriber, in sequence order, into the batches to send. Nothing
     * is sent here. The caller makes the first attempt of a queue's batches on the publishing thread, and queues a
     * function's batches to invoke in order, so a slow function holds up neither the publisher nor the bus.
     */
    List<Batch> deliver(SubscriberV2 subscriber, List<PublishedEvent> events) {
        if (AwsArnUtils.isArnFor(JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn")), "lambda")) {
            return lambdaBatches(subscriber, events);
        }
        int maxBatchSize = maxBatchSize(subscriber);
        List<Batch> batches = new ArrayList<>();
        List<PublishedEvent> published = new ArrayList<>();
        long batchSize = 0;
        for (PublishedEvent event : events) {
            int eventSize = events.size() == 1 ? 0 : messageSize(subscriber, event);
            boolean full = published.size() >= maxBatchSize
                    || batchSize + eventSize > SqsService.AWS_MAXIMUM_MESSAGE_SIZE;
            if (full && !published.isEmpty()) {
                batches.add(new QueueBatch(subscriber, published, null));
                published = new ArrayList<>();
                batchSize = 0;
            }
            published.add(event);
            batchSize += eventSize;
        }
        if (!published.isEmpty()) {
            batches.add(new QueueBatch(subscriber, published, null));
        }
        return batches;
    }

    private static int messageSize(SubscriberV2 subscriber, PublishedEvent event) {
        JsonNode attributes = subscriber.getInvokeConfiguration().path("SqsParameters").path("MessageAttributes");
        return messageSize(body(subscriber, event), queueAttributes(attributes, event));
    }

    private static int maxBatchSize(SubscriberV2 subscriber) {
        return subscriber.getBatchConfiguration() == null ? DEFAULT_MAX_BATCH_SIZE
                : JsonNodes.asInt(subscriber.getBatchConfiguration().path("MaxBatchSize"), DEFAULT_MAX_BATCH_SIZE);
    }

    private List<Batch> lambdaBatches(SubscriberV2 subscriber, List<PublishedEvent> events) {
        JsonNode parameters = subscriber.getInvokeConfiguration().path("LambdaParameters");
        int maxBatchSize = maxBatchSize(subscriber);
        boolean withMetadata = withMetadata(subscriber);
        List<Batch> batches = new ArrayList<>();
        LambdaBatch current = null;
        for (PublishedEvent event : events) {
            String qualifier;
            String durableExecutionName;
            try {
                qualifier = parameter(parameters, "LambdaParameters", "Qualifier", event);
                durableExecutionName = parameter(parameters, "LambdaParameters", "DurableExecutionName", event);
            } catch (IllegalArgumentException e) {
                LOG.warnv("EventBridge V2 subscriber {0} failed to deliver an event to {1}: {2}", subscriber.getArn(),
                        JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn")), e.getMessage());
                continue;
            }
            if (current == null || current.events().size() >= maxBatchSize
                    || !Objects.equals(current.qualifier(), qualifier)
                    || !Objects.equals(current.durableExecutionName(), durableExecutionName)) {
                current = new LambdaBatch(subscriber, qualifier, durableExecutionName,
                        JsonNodeFactory.instance.arrayNode(), maxBatchSize == 1, new ArrayList<>());
                batches.add(current);
            }
            current.events().add(withMetadata ? event.withMetadata() : event.rawElement());
            current.published().add(event);
        }
        return batches;
    }

    /**
     * Delivers the batch from a background worker. A failure is retried and then dead-lettered. A FIFO subscriber's
     * retries wait on the calling thread, so its later batches wait too. An UNORDERED subscriber's retries run on
     * their own thread. A queue batch that already failed its first attempt goes straight to its retries. A retry
     * ends without sending or dead-lettering once {@code scope}, the subscriber's queue, is closed.
     */
    void invoke(Batch batch, OrderedQueue<?> scope) {
        Failure failure = batch instanceof QueueBatch queued && queued.failure() != null ? queued.failure()
                : attempt(batch);
        if (failure == null) {
            return;
        }
        if ("FIFO".equals(batch.subscriber().getType())) {
            retry(batch, scope, failure);
        } else {
            retryInBackground(batch, scope, failure);
        }
    }

    /** Retries the batch on its own thread after the attempt that failed with {@code failure}. */
    void retryInBackground(Batch batch, OrderedQueue<?> scope, Failure failure) {
        Thread.ofVirtual().name("eventbridgev2-retry").start(() -> retry(batch, scope, failure));
    }

    /** Makes one attempt to deliver the batch on the calling thread and returns its failure, or null. */
    Failure attempt(Batch batch) {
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
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
            byte[] payload = batch.payload().toString().getBytes(StandardCharsets.UTF_8);
            InvokeResult result = RequestScopes.callAs(arn.accountId(), arn.region(), () -> lambdaService.invoke(
                    arn.region(), functionArn, batch.qualifier(), payload, type, null, batch.durableExecutionName()));
            if (type == InvocationType.RequestResponse && result != null && result.getFunctionError() != null) {
                LOG.warnv("EventBridge V2 subscriber {0} invoked {1} and the function failed: {2}",
                        subscriber.getArn(), functionArn, result.getFunctionError());
                return new Failure(COMPUTE_EXECUTION_ERROR, COMPUTE_EXECUTION_ERROR_MESSAGE, null);
            }
            LOG.debugv("EventBridge V2 subscriber {0} invoked {1} with {2} events", subscriber.getArn(),
                    functionArn, batch.events().size());
            return null;
        } catch (RuntimeException e) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to invoke {1}: {2}", subscriber.getArn(), functionArn,
                    e.getMessage());
            if (e instanceof AwsException aws && "ResourceNotFoundException".equals(aws.getErrorCode())) {
                String requestId = UUID.randomUUID().toString();
                return new Failure("RESOURCE_NOT_FOUND", "Function not found: " + qualifiedArn(batch, functionArn)
                        + " (Service: Lambda, Status Code: 404, Request ID: " + requestId
                        + ") (SDK Attempt Count: 1)", requestId);
            }
            return new Failure(COMPUTE_EXECUTION_ERROR, COMPUTE_EXECUTION_ERROR_MESSAGE, null);
        }
    }

    private static String qualifiedArn(LambdaBatch batch, String functionArn) {
        String resource = AwsArnUtils.parse(functionArn).resource();
        if (resource.indexOf(':', resource.indexOf(':') + 1) >= 0) {
            return functionArn;
        }
        return functionArn + ":" + (batch.qualifier() == null ? "$LATEST" : batch.qualifier());
    }

    private void retry(Batch batch, OrderedQueue<?> scope, Failure lastFailure) {
        SubscriberV2 subscriber = batch.subscriber();
        Failure failure = lastFailure;
        int retries = 0;
        while (true) {
            Duration delay = retryDelay(retries + 1);
            String condition = exhaustedCondition(batch, retries, delay);
            if (condition != null) {
                deadLetter(batch, scope, failure, condition, retries);
                return;
            }
            boolean cancelled;
            try {
                cancelled = sleeper.sleep(delay, scope);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warnv("EventBridge V2 subscriber {0} stopped retrying after {1} retries: interrupted",
                        subscriber.getArn(), retries);
                return;
            }
            if (cancelled || scope.isClosed()) {
                LOG.debugv("EventBridge V2 subscriber {0} dropped a pending retry: the subscriber is gone",
                        subscriber.getArn());
                return;
            }
            String lateCondition = exhaustedCondition(batch, retries, Duration.ZERO);
            if (lateCondition != null) {
                deadLetter(batch, scope, failure, lateCondition, retries);
                return;
            }
            retries++;
            failure = attempt(batch);
            if (failure == null) {
                return;
            }
        }
    }

    // AWS waits about 0.5 s before the first retry and four times longer before each later one.
    static Duration retryDelay(int retry) {
        return Duration.ofMillis(500L << (2 * Math.min(retry - 1, MAX_BACKOFF_EXPONENT)));
    }

    private String exhaustedCondition(Batch batch, int retries, Duration nextDelay) {
        JsonNode policy = batch.subscriber().getRetryPolicy();
        int maxRetryAttempts = policy == null ? DEFAULT_MAX_RETRY_ATTEMPTS
                : JsonNodes.asInt(policy.path("MaxRetryAttempts"), DEFAULT_MAX_RETRY_ATTEMPTS);
        if (retries >= maxRetryAttempts) {
            return "MaximumRetryAttempts";
        }
        long maxEventAgeSeconds = policy == null ? DEFAULT_MAX_EVENT_AGE_SECONDS
                : JsonNodes.asLong(policy.path("MaxEventAgeInSeconds"), DEFAULT_MAX_EVENT_AGE_SECONDS);
        Instant now = clock.instant();
        Instant deadline = ingestionTime(batch, now).plusSeconds(maxEventAgeSeconds);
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
            List<QueueEntry> entries = queueEntries(batch);
            AwsArnUtils.Arn queue = AwsArnUtils.parse(queueArn);
            String queueUrl = AwsArnUtils.arnToQueueUrl(queueArn, baseUrl);
            failure = RequestScopes.callAs(queue.accountId(), queue.region(),
                    () -> sendEntries(entries, queue, queueUrl));
        } catch (InvalidParameterException e) {
            failure = new Failure("CUSTOMER_VALIDATION", e.getMessage(), null);
        } catch (RuntimeException e) {
            LOG.warnv(e, "EventBridge V2 subscriber {0} failed to send a batch to {1}", subscriber.getArn(), queueArn);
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

    private List<QueueEntry> queueEntries(QueueBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        JsonNode parameters = subscriber.getInvokeConfiguration().path("SqsParameters");
        List<QueueEntry> entries = new ArrayList<>();
        for (PublishedEvent event : batch.published()) {
            String delay = optionalParameter(parameters, "DelaySeconds", event);
            entries.add(new QueueEntry(body(subscriber, event), delay == null ? null : delaySeconds(delay),
                    optionalParameter(parameters, "MessageGroupId", event),
                    optionalParameter(parameters, "MessageDeduplicationId", event),
                    queueAttributes(parameters.path("MessageAttributes"), event)));
        }
        return entries;
    }

    private static int messageSize(String body, List<QueueAttribute> attributes) {
        int size = SqsService.computeMessageSize(body, null);
        for (QueueAttribute attribute : attributes) {
            size += SqsService.messageAttributeSize(attribute.name(), attribute.dataType(),
                    attribute.stringValue(), attribute.binaryValue());
        }
        return size;
    }

    private static int delaySeconds(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new InvalidParameterException("delaySeconds must be a valid integer, got: " + value, e);
        }
    }

    private Failure sendEntries(List<QueueEntry> entries, AwsArnUtils.Arn queue, String queueUrl) {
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
        for (QueueEntry entry : entries) {
            if (entry.body().isEmpty()) {
                refused.add("EmptyValue");
                continue;
            }
            try {
                Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
                for (QueueAttribute attribute : entry.attributes()) {
                    attributes.put(attribute.name(), SqsService.messageAttributeValue(attribute.name(),
                            attribute.dataType(), attribute.stringValue(), attribute.binaryValue()));
                }
                sqsService.sendMessage(queueUrl, entry.body(), entry.delaySeconds(), entry.groupId(),
                        entry.deduplicationId(), attributes.isEmpty() ? null : attributes, queue.region());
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

    private void checkRequest(List<QueueEntry> entries, AwsArnUtils.Arn queue, String queueUrl) {
        int totalSize = 0;
        List<Integer> delays = new ArrayList<>();
        for (QueueEntry entry : entries) {
            totalSize += messageSize(entry.body(), entry.attributes());
            delays.add(entry.delaySeconds());
        }
        sqsService.validateBatchPayloadSize(queueUrl, queue.region(), totalSize);
        sqsService.validateBatchDelaySeconds(queueUrl, queue.region(), delays);
        if (queue.resource().endsWith(".fifo") && entries.stream()
                .anyMatch(entry -> entry.groupId() == null || entry.groupId().isEmpty())) {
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
        JsonNode transformer = subscriber.getTransformer();
        return transformer != null && "WITH_METADATA".equals(JsonNodes.asText(transformer.path("Type"), "RAW"));
    }

    private static String parameter(JsonNode parameters, String block, String name, PublishedEvent event) {
        JsonNode value = parameters.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        return resolve(JsonNodes.asText(value), block + "." + name, event);
    }

    private static String optionalParameter(JsonNode parameters, String name, PublishedEvent event) {
        JsonNode value = parameters.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        return EventExpressions.resolve(JsonNodes.asText(value), event).orElse(null);
    }

    private static List<QueueAttribute> queueAttributes(JsonNode attributes, PublishedEvent event) {
        Map<String, QueueAttribute> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> attribute : attributes.properties()) {
            String name = EventExpressions.resolve(attribute.getKey(), event).orElse(null);
            if (name == null) {
                continue;
            }
            JsonNode value = attribute.getValue();
            String dataType = JsonNodes.asText(value.path("DataType"), "String");
            if (value.hasNonNull("BinaryValue")) {
                resolved.put(name, new QueueAttribute(name, dataType, null, JsonNodes.asText(value.get("BinaryValue"))));
            } else {
                String stringValue = EventExpressions.resolve(JsonNodes.asText(value.path("StringValue"), ""), event)
                        .orElse("");
                resolved.put(name, new QueueAttribute(name, dataType, stringValue, null));
            }
        }
        return new ArrayList<>(resolved.values());
    }

    private static String resolve(String value, String parameter, PublishedEvent event) {
        Optional<String> resolved = EventExpressions.resolve(value, event);
        return resolved.orElseThrow(() -> new IllegalArgumentException(
                parameter + " expression " + value + " produced no value"));
    }
}
