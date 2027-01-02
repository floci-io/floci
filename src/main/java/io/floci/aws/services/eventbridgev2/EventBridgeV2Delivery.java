package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsSdkActions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SdkRequestReader;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.stepfunctions.JsonataEvaluator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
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
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Delivers the events a subscriber's filters matched to its target, in batches of at most {@code MaxBatchSize}. An
 * Amazon SQS queue or Amazon SNS topic gets one message per event of a batch, with the parameters
 * {@code SqsParameters} or {@code SnsParameters} gives. An AWS Lambda function gets a JSON array of events, which
 * {@code LambdaParameters} shapes. With a {@code MaxBatchSize} of 1 the function gets the event alone. Another
 * EventBridge V2 bus gets each event as a new event of its own, with the metadata {@code EventBusV2Parameters} gives.
 * {@code Transformer.Type} decides the form of an event, {@code RAW} its data unchanged, {@code WITH_METADATA} its
 * data, metadata and system metadata, and {@code JSONATA} what the expression gives. A transformation that fails takes
 * only its event out of the batch, and a parameter that fails fails the whole batch. A universal target
 * {@code aws-sdk:<service>:<action>} gets one call for a batch, whose request its {@code Input} gives. A failed batch
 * is retried and then dead-lettered as the subscriber's {@code RetryPolicy} and {@code OnFailureConfiguration} say. A
 * retry evaluates the transformer and the parameters again.
 */
@ApplicationScoped
public class EventBridgeV2Delivery {

    private static final Logger LOG = Logger.getLogger(EventBridgeV2Delivery.class);

    private static final int DEFAULT_MAX_RETRY_ATTEMPTS = 5;
    private static final long DEFAULT_MAX_EVENT_AGE_SECONDS = 300;
    private static final int MAX_BACKOFF_EXPONENT = 10;
    private static final String COMPUTE_EXECUTION_ERROR = "COMPUTE_EXECUTION_ERROR";
    // Lambda reads the first JSON value of a payload and ignores what follows it.
    private static final ObjectReader PAYLOAD_READER = JsonMapper.builder().build().reader()
            .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String GENERIC_MESSAGE = "The delivery failed. Use this record's error code "
            + "and request id when investigating, and contact AWS Support if the failure persists.";
    // AWS retries a dead-letter send that fails five times, with the waits of a delivery's retries.
    private static final int DEAD_LETTER_RETRIES = 5;
    private static final int MAX_UNIVERSAL_MESSAGE_LENGTH = 1024;
    // The endpoint prefix of the custom event buses, whose requests the tables read apart from the classic ones'.
    private static final String BUS_ENDPOINT = "eventsv2";

    sealed interface Batch permits LambdaBatch, MessageBatch, UniversalBatch {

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

    record MessageBatch(SubscriberV2 subscriber, List<PublishedEvent> published, List<Entry> entries,
                        Failure failure, Instant firstAttempt) implements Batch {

        @Override
        public MessageBatch withFailure(Failure failed, Instant attempted) {
            return new MessageBatch(subscriber, published, entries, failed, attempted);
        }

        @Override
        public boolean waiting() {
            return entries == null;
        }
    }

    /** The events of one call to a universal target. A waiting batch is one whose events are not split yet. */
    record UniversalBatch(SubscriberV2 subscriber, List<PublishedEvent> published, boolean waiting, Failure failure,
                          Instant firstAttempt) implements Batch {

        @Override
        public UniversalBatch withFailure(Failure failed, Instant attempted) {
            return new UniversalBatch(subscriber, published, waiting, failed, attempted);
        }
    }

    record Failure(String errorCode, String errorMessage, String targetRequestId) {

        /** A failure inside EventBridge, which AWS retries whatever the retry policy says and never records. */
        static final Failure INTERNAL = new Failure(null, null, null);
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

    record MessageAttribute(String name, String dataType, String stringValue, String binaryValue) {
    }

    record MessageParameters(List<MessageAttribute> attributes, Integer delaySeconds, String groupId,
                             String deduplicationId, String subject, String messageStructure,
                             Map<String, String> metadata) {
    }

    /** A failed transformation leaves the body null and a failed parameter leaves the parameters null. */
    record Entry(PublishedEvent event, String body, MessageParameters parameters, Failure failure) {

        int size() {
            int size = body == null ? 0 : SqsService.computeMessageSize(body, null);
            if (parameters != null) {
                for (MessageAttribute attribute : parameters.attributes()) {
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
    private final SdkActionCaller sdkActions;
    private final SnsService snsService;
    private final LambdaService lambdaService;
    private final String baseUrl;
    private final Clock clock;
    private final Sleeper sleeper;
    private final EventExpressions expressions;
    private final EventBridgeV2DeliveryRole role;
    private final Supplier<EventBridgeV2Service> service;
    private final Supplier<EventBridgeService> classicService;

    @Inject
    public EventBridgeV2Delivery(SqsService sqsService, SdkActionCaller sdkActions, SnsService snsService,
                                 LambdaService lambdaService, EmulatorConfig config, Clock clock,
                                 JsonataEvaluator jsonata, EventBridgeV2DeliveryRole role,
                                 Instance<EventBridgeV2Service> service,
                                 Instance<EventBridgeService> classicService) {
        this(sqsService, sdkActions, snsService, lambdaService, config, clock, jsonata, role,
                (duration, scope) -> scope.awaitClosed(duration), service::get, classicService::get);
    }

    EventBridgeV2Delivery(SqsService sqsService, SnsService snsService, LambdaService lambdaService,
                          EmulatorConfig config, Clock clock, JsonataEvaluator jsonata,
                          EventBridgeV2DeliveryRole role, Sleeper sleeper, Supplier<EventBridgeV2Service> service) {
        this(sqsService, null, snsService, lambdaService, config, clock, jsonata, role, sleeper, service, () -> {
            throw new IllegalStateException("No EventBridge service is wired into this delivery");
        });
    }

    EventBridgeV2Delivery(SqsService sqsService, SdkActionCaller sdkActions, SnsService snsService,
                          LambdaService lambdaService, EmulatorConfig config, Clock clock, JsonataEvaluator jsonata,
                          EventBridgeV2DeliveryRole role, Sleeper sleeper, Supplier<EventBridgeV2Service> service,
                          Supplier<EventBridgeService> classicService) {
        this.sqsService = sqsService;
        this.sdkActions = sdkActions;
        this.snsService = snsService;
        this.lambdaService = lambdaService;
        this.baseUrl = config.baseUrl();
        this.clock = clock;
        this.sleeper = sleeper;
        this.expressions = new EventExpressions(jsonata);
        this.role = role;
        this.service = service;
        this.classicService = classicService;
    }

    /**
     * Makes the batches to send for the events one publish matched to the subscriber, in sequence order. Nothing is
     * sent here. The caller makes the first attempt of a queue's batches on the publishing thread, and queues a topic's
     * or a function's batches to send in order, so a slow one holds up neither the publisher nor the bus.
     * A FIFO subscriber gets one waiting batch, because its events are evaluated when their turn comes. So do a topic
     * and a function with a {@code JSONATA} transformer, because their expressions do not run on the publishing thread.
     */
    List<Batch> deliver(SubscriberV2 subscriber, List<PublishedEvent> events) {
        TargetType type = TargetType.of(subscriber);
        if (isOrdered(subscriber) || type == TargetType.TOPIC || type == TargetType.BUS
                || type == TargetType.UNIVERSAL
                || type == TargetType.FUNCTION && "JSONATA".equals(transformerType(subscriber))) {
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
        if (TargetType.of(subscriber) == TargetType.UNIVERSAL) {
            return splitUniversal(subscriber, events);
        }
        int maxBatchSize = maxBatchSize(subscriber);
        long maxBytes = TargetType.of(subscriber).maxBatchBytes();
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
            long size = batchSize(subscriber, entry);
            full = full || bytes + size > maxBytes;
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
            bytes += size;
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

    /** A universal target's events are not evaluated, so its batches are the events cut at {@code MaxBatchSize}. */
    private List<Batch> splitUniversal(SubscriberV2 subscriber, List<PublishedEvent> events) {
        int maxBatchSize = maxBatchSize(subscriber);
        List<Batch> batches = new ArrayList<>();
        int next = 0;
        while (next < events.size() && (next == 0 || !isOrdered(subscriber))) {
            int end = Math.min(next + maxBatchSize, events.size());
            batches.add(new UniversalBatch(subscriber, List.copyOf(events.subList(next, end)), false, null, null));
            next = end;
        }
        if (next < events.size()) {
            batches.add(waiting(subscriber, events.subList(next, events.size())));
        }
        return batches;
    }

    static Batch waiting(SubscriberV2 subscriber, List<PublishedEvent> events) {
        return switch (TargetType.of(subscriber)) {
            case FUNCTION -> new LambdaBatch(subscriber, events, null, maxBatchSize(subscriber) == 1, null, null);
            case UNIVERSAL -> new UniversalBatch(subscriber, events, true, null, null);
            default -> new MessageBatch(subscriber, events, null, null, null);
        };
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
            return new MessageBatch(subscriber, events, entries, failure, null);
        }
        List<String> elements = failure == null ? entries.stream().map(Entry::body).toList() : List.of();
        return new LambdaBatch(subscriber, events, elements, maxBatchSize(subscriber) == 1, failure, null);
    }

    private static boolean isFunction(SubscriberV2 subscriber) {
        return TargetType.of(subscriber) == TargetType.FUNCTION;
    }

    private static boolean isOrdered(SubscriberV2 subscriber) {
        return "FIFO".equals(subscriber.getType());
    }

    private static int maxBatchSize(SubscriberV2 subscriber) {
        int defaultSize = TargetType.of(subscriber).defaultMaxBatchSize();
        return subscriber.getBatchConfiguration() == null ? defaultSize
                : JsonNodes.asInt(subscriber.getBatchConfiguration().path("MaxBatchSize"), defaultSize);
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
            case MessageBatch messages -> attemptMessages(messages);
            case UniversalBatch universal -> attemptUniversal(universal);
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
        ObjectNode invoke = JsonNodeFactory.instance.objectNode().put("FunctionName", functionArn);
        if (qualifier != null) {
            invoke.put("Qualifier", qualifier);
        }
        if (!role.mayCall(subscriber, TargetType.FUNCTION.operation(), invoke)) {
            return accessDenied(functionArn);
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
                return new Failure(COMPUTE_EXECUTION_ERROR, GENERIC_MESSAGE, null);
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
            return new Failure(COMPUTE_EXECUTION_ERROR, GENERIC_MESSAGE, null);
        }
    }

    private static String text(JsonNode parameters, String name) {
        JsonNode value = parameters.get(name);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static Failure accessDenied(String targetArn) {
        return new Failure("ACCESS_DENIED", "EventBridge could not access " + targetArn + ". Check that it exists and "
                + "that the subscriber's delivery role is allowed to access it.", UUID.randomUUID().toString());
    }

    /** The request naming the queue at {@code queueUrl} that a send to it is. */
    private static ObjectNode queueRequest(String queueUrl) {
        return JsonNodeFactory.instance.objectNode().put("QueueUrl", queueUrl);
    }

    private static Failure queueNotFound() {
        String requestId = UUID.randomUUID().toString();
        return new Failure("RESOURCE_NOT_FOUND", "The specified queue does not exist. (Service: Sqs, "
                + "Status Code: 400, Request ID: " + requestId + ") (SDK Attempt Count: 1)", requestId);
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
                String condition = exhaustedCondition(subscriber, failure, retries[first], delay, ageStart);
                if (condition == null) {
                    if (!waitToRetry(subscriber, delay, scope, "retry")) {
                        return;
                    }
                    condition = exhaustedCondition(subscriber, failure, retries[first], Duration.ZERO, ageStart);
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

    /** Evaluates the parameters of a message batch that is only transformed. Any other batch stays as it is. */
    private Batch withParameters(Batch batch) {
        if (!(batch instanceof MessageBatch messages) || messages.waiting()) {
            return batch;
        }
        return batch(messages.subscriber(), messages.entries().stream()
                .map(entry -> withParameters(messages.subscriber(), entry)).toList());
    }

    // AWS waits about 0.5 s before the first retry and four times longer before each later one.
    static Duration retryDelay(int retry) {
        return Duration.ofMillis(500L << (2 * Math.min(retry - 1, MAX_BACKOFF_EXPONENT)));
    }

    private String exhaustedCondition(SubscriberV2 subscriber, Failure failure, int retries, Duration nextDelay,
                                      Instant ageStart) {
        if (failure == Failure.INTERNAL) {
            return null;
        }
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
            Instant ingested = event.retained() ? null : ingestionTime(event);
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
        String queueUrl = AwsArnUtils.arnToQueueUrl(queueArn, baseUrl);
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("BUS_ARN", new MessageAttributeValue(subscriber.getEventBusArn(), "String"));
        attributes.put("SUBSCRIBER_ARN", new MessageAttributeValue(subscriber.getArn(), "String"));
        attributes.put("TARGET_ARN", new MessageAttributeValue(targetArn, "String"));
        attributes.put("ERROR_CODE", new MessageAttributeValue(failure.errorCode(), "String"));
        attributes.put("ERROR_MESSAGE", new MessageAttributeValue(failure.errorMessage(), "String"));
        attributes.put("EXHAUSTED_RETRY_CONDITION", new MessageAttributeValue(condition, "String"));
        attributes.put("RETRY_ATTEMPTS", new MessageAttributeValue(String.valueOf(retries), "String"));
        String body = deadLetterBody(batch, failure, condition, retries, targetArn);
        boolean fifo = queue.resource().endsWith(".fifo");
        JsonNode first = batch.published().get(0).systemMetadata();
        String groupId = JsonNodes.asText(first.path("EventGroupId"), null);
        String deduplicationId = fifo ? JsonNodes.asText(first.path("aws:EventId"), null) : null;
        Runnable send = () -> RequestScopes.callAs(queue.accountId(), queue.region(), () -> sqsService.sendMessage(
                queueUrl, body, null, groupId, deduplicationId, attributes, queue.region()));
        for (int retry = 1; !sendDeadLetter(subscriber, queueArn, queueUrl, send); retry++) {
            if (retry > DEAD_LETTER_RETRIES) {
                LOG.warnv("EventBridge V2 subscriber {0} gave up dead-lettering a batch to {1} after {2} retries",
                        subscriber.getArn(), queueArn, DEAD_LETTER_RETRIES);
                return;
            }
            if (!waitToRetry(subscriber, retryDelay(retry), scope, "dead-letter send")) {
                return;
            }
        }
    }

    private boolean waitToRetry(SubscriberV2 subscriber, Duration delay, OrderedQueue<?> scope, String pending) {
        boolean cancelled;
        try {
            cancelled = sleeper.sleep(delay, scope);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warnv("EventBridge V2 subscriber {0} dropped a pending {1}: interrupted", subscriber.getArn(), pending);
            return false;
        }
        if (cancelled || scope.isClosed()) {
            LOG.debugv("EventBridge V2 subscriber {0} dropped a pending {1}: the subscriber is gone",
                    subscriber.getArn(), pending);
            return false;
        }
        return true;
    }

    private boolean sendDeadLetter(SubscriberV2 subscriber, String queueArn, String queueUrl, Runnable send) {
        if (!role.mayPerform(subscriber, IamAuthorizedActions.subscriberDelivery().deadLetter(), queueArn)) {
            LOG.warnv("EventBridge V2 subscriber {0} has a delivery role that may not send to its dead-letter queue "
                    + "{1}", subscriber.getArn(), queueArn);
            return false;
        }
        try {
            send.run();
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to dead-letter a batch to {1}: {2}", subscriber.getArn(),
                    queueArn, e.getMessage());
            return false;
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

    private Failure attemptMessages(MessageBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        TargetType type = TargetType.of(subscriber);
        Failure failure;
        try {
            requireBase64BinaryValues(batch.entries());
            AwsArnUtils.Arn target = AwsArnUtils.parse(targetArn);
            failure = RequestScopes.callAs(target.accountId(), target.region(), () -> switch (type) {
                case QUEUE -> sendToQueue(subscriber, batch.entries(), target,
                        AwsArnUtils.arnToQueueUrl(targetArn, baseUrl));
                case TOPIC -> sendToTopic(subscriber, batch.entries(), targetArn, target.region());
                case BUS -> sendToBus(subscriber, batch.entries(), targetArn);
                case CLASSIC_BUS -> sendToClassicBus(subscriber, batch.entries(), targetArn, target.region());
                case FUNCTION, UNIVERSAL -> throw new IllegalStateException(type + " is not a message target");
            });
        } catch (DeliveryFailureException e) {
            failure = e.failure();
        } catch (RuntimeException e) {
            LOG.warnv(e, "EventBridge V2 subscriber {0} failed to send a batch to {1}", subscriber.getArn(),
                    targetArn);
            failure = new Failure(COMPUTE_EXECUTION_ERROR, GENERIC_MESSAGE, null);
        }
        if (failure != null) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to deliver a batch to {1}: error {2}",
                    subscriber.getArn(), targetArn, failure.errorCode());
        } else {
            LOG.debugv("EventBridge V2 subscriber {0} delivered {1} events to {2}", subscriber.getArn(),
                    batch.published().size(), targetArn);
        }
        return failure;
    }

    private Failure attemptUniversal(UniversalBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        try {
            Failure failure = sendUniversal(batch);
            if (failure != null) {
                LOG.warnv("EventBridge V2 subscriber {0} failed to deliver a batch to {1}: error {2}",
                        subscriber.getArn(), targetArn, failure.errorCode());
            } else {
                LOG.debugv("EventBridge V2 subscriber {0} delivered {1} events to {2}", subscriber.getArn(),
                        batch.published().size(), targetArn);
            }
            return failure;
        } catch (DeliveryFailureException e) {
            return e.failure();
        } catch (Exception e) {
            LOG.warnv(e, "EventBridge V2 subscriber {0} failed to send a batch to {1}", subscriber.getArn(),
                    targetArn);
            return new Failure("INTERNAL_SERVER_ERROR", GENERIC_MESSAGE, null);
        }
    }

    private Failure sendUniversal(UniversalBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        UniversalTargets.Action action = UniversalTargets.requireAction(AwsArnUtils.parse(targetArn));
        ObjectNode request = universalRequest(batch, action);
        if (!role.mayAssume(subscriber, action.toString())) {
            return accessDenied(targetArn);
        }
        String roleArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("RoleArn"));
        try {
            sdkActions.deliver(action.service(), action.name(), request,
                    AwsArnUtils.parse(subscriber.getArn()).region(),
                    new SdkActionCaller.Caller(roleArn, IamAuthorizedActions.deliveryRoleSession()
                            .name(UUID.randomUUID().toString().replace("-", ""))));
            return null;
        } catch (SdkActionCaller.ServiceException e) {
            return new Failure(errorCode(e), abbreviated(e.sdkMessage()), e.requestId());
        } catch (IllegalArgumentException e) {
            LOG.warnv("EventBridge V2 subscriber {0} cannot write the request of {1}, so the batch is retried without "
                    + "limit and never dead-lettered: {2}", subscriber.getArn(), targetArn, e.getMessage());
            throw new DeliveryFailureException(Failure.INTERNAL);
        }
    }

    // A denied call, a missing resource and a conflict have codes of their own in the user guide, but not on AWS.
    private static String errorCode(SdkActionCaller.ServiceException e) {
        if (e.isThrottling()) {
            return "THROTTLING";
        }
        return e.getHttpStatus() >= 500 ? "INVOCATION_DEPENDENCY_INTERNAL" : "CUSTOMER_VALIDATION";
    }

    /** The request of a batch: what its {@code Input} gives, evaluated once with the events of the batch. */
    private ObjectNode universalRequest(UniversalBatch batch, UniversalTargets.Action action) {
        JsonNode parameters = batch.subscriber().getInvokeConfiguration().path(UniversalTargets.BLOCK);
        String input = text(parameters, "Input");
        String failurePrefix = "Input evaluation failed for " + action + ": ";
        JsonNode document;
        if (EventExpressions.isExpression(input)) {
            ArrayNode events = JsonNodeFactory.instance.arrayNode();
            batch.published().forEach(event -> events.add(event.withMetadata()));
            document = expressions.evaluate(input, events, clock.instant(), failurePrefix);
        } else {
            document = UniversalTargets.readJson(input);
        }
        ObjectNode request;
        try {
            request = SdkRequestReader.read(SdkRequestReader.Reader.EVENTBRIDGE_V2, action.service(), action.name(),
                    document == null ? JsonNodeFactory.instance.objectNode() : document);
        } catch (SdkRequestReader.UnreadableException e) {
            throw inputFailure(failurePrefix + e.getMessage() + "\n at [Source: UNKNOWN; byte offset: #UNKNOWN] "
                    + "(through reference chain: " + e.referenceChain() + ")");
        }
        List<String> missing = AwsSdkActions.requiredMembers(action.service(), action.name()).stream()
                .filter(member -> !request.has(member)).toList();
        if (!missing.isEmpty()) {
            throw inputFailure(failurePrefix + "Request is missing required field(s) for " + action + ": "
                    + String.join(", ", missing));
        }
        return request;
    }

    private static DeliveryFailureException inputFailure(String message) {
        return new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION", abbreviated(message), null));
    }

    private static String abbreviated(String message) {
        return message.length() <= MAX_UNIVERSAL_MESSAGE_LENGTH ? message
                : message.substring(0, MAX_UNIVERSAL_MESSAGE_LENGTH - 3) + "...";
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
            return new Entry(entry.event(), entry.body(), messageParameters(subscriber, entry.event()), null);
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

    private MessageParameters messageParameters(SubscriberV2 subscriber, PublishedEvent event) {
        TargetType type = TargetType.of(subscriber);
        if (type == TargetType.CLASSIC_BUS) {
            return new MessageParameters(List.of(), null, null, null, null, null, null);
        }
        String block = type.parametersBlock();
        JsonNode parameters = subscriber.getInvokeConfiguration().path(block);
        Instant now = clock.instant();
        JsonNode events = event.withMetadata();
        if (type == TargetType.TOPIC) {
            String groupId = expressions.parameter(text(parameters, "MessageGroupId"), events, now);
            String deduplicationId = expressions.parameter(text(parameters, "MessageDeduplicationId"), events, now);
            String subject = expressions.parameter(text(parameters, "Subject"), events, now);
            String messageStructure = expressions.parameter(text(parameters, "MessageStructure"), events, now);
            List<MessageAttribute> attributes = messageAttributes(block, parameters.path("MessageAttributes"), events,
                    now);
            return new MessageParameters(attributes, null, groupId, deduplicationId, subject, messageStructure,
                    null);
        }
        if (type == TargetType.BUS) {
            return busParameters(event, parameters, events, now);
        }
        List<MessageAttribute> attributes = messageAttributes(block, parameters.path("MessageAttributes"), events, now);
        String delay = expressions.parameter(text(parameters, "DelaySeconds"), events, now);
        String groupId = expressions.parameter(text(parameters, "MessageGroupId"), events, now);
        String deduplicationId = expressions.parameter(text(parameters, "MessageDeduplicationId"), events, now);
        return new MessageParameters(attributes, delay == null ? null : delaySeconds(delay), groupId, deduplicationId,
                null, null, null);
    }

    private MessageParameters busParameters(PublishedEvent event, JsonNode parameters, JsonNode events,
                                            Instant now) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (parameters.path("Metadata").isObject()) {
            Map<String, String> resolved = new HashMap<>();
            for (Map.Entry<String, String> entry : EventBridgeV2Service.configuredBusMetadata(parameters).entrySet()) {
                String key = expressions.parameter(entry.getKey(), events, now);
                String value = expressions.parameter(entry.getValue(), events, now);
                if (key == null || value == null) {
                    throw customerValidation("Metadata entry resolved to null: key=\"" + entry.getKey()
                            + "\", value=\"" + entry.getValue() + "\"");
                }
                resolved.putIfAbsent(key, value);
            }
            metadata = new HashMap<>(resolved);
        } else {
            for (Map.Entry<String, JsonNode> entry : event.metadata().properties()) {
                metadata.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
            }
        }
        JsonNode system = parameters.path("SystemMetadata");
        String deduplicationId = expressions.parameter(text(system, "DeduplicationId"), events, now);
        String groupId = expressions.parameter(text(system, "EventGroupId"), events, now);
        return new MessageParameters(List.of(), null, groupId, deduplicationId, null, null, metadata);
    }

    private Failure sendToBus(SubscriberV2 subscriber, List<Entry> entries, String busArn) {
        List<Entry> forwarding = new ArrayList<>();
        for (Entry entry : entries) {
            if (!entry.event().forwardedFrom().contains(busArn)) {
                forwarding.add(entry);
            }
        }
        if (forwarding.isEmpty()) {
            return null;
        }
        AwsArnUtils.Arn bus = AwsArnUtils.parse(busArn);
        // An event the subscriber transforms keeps no source or detail type and is no service event, as the request
        // condition key table gives the subscribers that transform one.
        boolean raw = !IamConditionContextResolver.forwardedEventTransformed(bus.service(),
                EventBridgeV2Service.currentSettings(subscriber));
        List<ForwardedEvent> forwarded = new ArrayList<>();
        for (Entry entry : forwarding) {
            PublishedEvent event = entry.event();
            MessageParameters parameters = entry.parameters();
            byte[] data = forwardedData(subscriber, entry);
            List<String> path = new ArrayList<>(event.forwardedFrom());
            path.add(subscriber.getEventBusArn());
            forwarded.add(new ForwardedEvent(data, forwardedContentType(event),
                    parameters.metadata(), parameters.groupId(), parameters.deduplicationId(),
                    raw ? JsonNodes.asText(event.systemMetadata().path("aws:Source"), null) : null,
                    raw ? JsonNodes.asText(event.systemMetadata().path("aws:DetailType"), null) : null, path,
                    raw && event.awsService()));
        }
        boolean contentBased = subscriber.getInvokeConfiguration().path(TargetType.BUS.parametersBlock())
                .hasNonNull("DeduplicationConfiguration");
        try {
            EventBridgeV2RequestShapes.check("PutRawEvents", rawEventsRequest(busArn, forwarded, contentBased));
        } catch (AwsException e) {
            return busFailure("CUSTOMER_VALIDATION", e);
        }
        // Each event is authorized at ingestion, once, as the action it is forwarded as, with the requests it is read
        // as: a service event's PutEvents form and any event's PutRawEvents one.
        String region = bus.region();
        for (ForwardedEvent event : forwarded) {
            Map<String, SentRequest> forms = Map.of(
                    IamConditionContextResolver.forwardedEventAction(bus.service(), true),
                    busRequest(putEventsForm(busArn, event.source(), event.detailType())),
                    IamConditionContextResolver.forwardedEventAction(bus.service(), false),
                    busRequest(rawEventsRequest(busArn, List.of(event), contentBased)));
            if (!role.mayForward(subscriber, IamConditionContextResolver.forwardedEventAction(bus.service(),
                    event.awsService()), forms, region)) {
                return accessDenied(busArn);
            }
        }
        List<EventBridgeV2Service.PutEventsResult> results;
        try {
            results = service.get().forwardEvents(busArn, forwarded, contentBased);
        } catch (AwsException e) {
            return switch (e.getErrorCode()) {
                case "InvalidInputException" -> busFailure("CUSTOMER_VALIDATION", e);
                case "ResourceNotFoundException" -> busFailure("RESOURCE_NOT_FOUND", e);
                default -> throw e;
            };
        }
        Set<String> refused = new LinkedHashSet<>();
        for (EventBridgeV2Service.PutEventsResult result : results) {
            if (result.errorCode() != null) {
                refused.add(result.errorCode());
            }
        }
        return partialBatchFailure(refused);
    }

    private Failure sendToClassicBus(SubscriberV2 subscriber, List<Entry> entries, String busArn, String region) {
        List<Map<String, Object>> putEntries = new ArrayList<>();
        boolean refusesRawEvents = false;
        for (Entry entry : entries) {
            boolean envelope = isPutEventsEnvelope(entry.event());
            Map<String, Object> putEntry = envelope ? classicEntry(entry.event().data(), busArn)
                    : Map.of("EventBusName", busArn);
            ObjectNode request = JsonNodeFactory.instance.objectNode();
            request.putArray("Entries").add(JacksonConfig.jsonMapper().<JsonNode>valueToTree(putEntry));
            // A classic bus takes each event as a PutEvents envelope, with the keys of a forwarded event.
            String action = IamAuthorizedActions.subscriberDelivery().busEnvelope();
            ObjectNode raw = JsonNodeFactory.instance.objectNode().put("EventBusArn", busArn);
            raw.putArray("Entries").addObject().putObject("SystemMetadata")
                    .put("ContentType", forwardedContentType(entry.event()));
            Map<String, SentRequest> forms = Map.of(action, SentRequest.json(request),
                    IamConditionContextResolver.forwardedEventAction(AwsArnUtils.parse(busArn).service(), false),
                    busRequest(raw));
            if (!role.mayForward(subscriber, action, forms, region)) {
                return accessDenied(busArn);
            }
            if (envelope) {
                putEntries.add(putEntry);
            } else {
                refusesRawEvents = true;
            }
        }
        Set<String> refused = new LinkedHashSet<>();
        if (refusesRawEvents) {
            refused.add("InvalidArgument");
        }
        for (Map<String, Object> putEntry : putEntries) {
            try {
                EventBridgeService.PutEventsResult result = classicService.get()
                        .putEventsFromRequest(List.of(putEntry), region);
                for (Map<String, String> resultEntry : result.entries()) {
                    if (resultEntry.get("ErrorCode") != null) {
                        refused.add(resultEntry.get("ErrorCode"));
                    }
                }
            } catch (AwsException e) {
                refused.add(e.getErrorCode());
            }
        }
        return partialBatchFailure(refused);
    }

    private static Map<String, Object> classicEntry(JsonNode data, String busArn) {
        Map<String, Object> entry = new HashMap<>();
        entry.put("Source", JsonNodes.asText(data.path("source")));
        entry.put("DetailType", JsonNodes.asText(data.path("detail-type")));
        entry.put("Detail", data.path("detail").toString());
        entry.put("EventBusName", busArn);
        if (data.path("resources").isArray()) {
            entry.put("Resources", data.path("resources"));
        }
        return entry;
    }

    private static boolean isPutEventsEnvelope(PublishedEvent event) {
        return EventBridgeV2Service.PUT_EVENTS_CONTENT_TYPE.equals(
                JsonNodes.asText(event.systemMetadata().path("ContentType"))) && event.data().isObject();
    }

    /** {@code request}, sent to a bus of EventBridge's custom event buses, whose own resources it is read for. */
    private static SentRequest busRequest(JsonNode request) {
        return SentRequest.json(request).sentTo(BUS_ENDPOINT);
    }

    /**
     * The PutEvents request of one entry a forwarded event is read as: its source and detail type, null where an event
     * a subscriber transformed has none.
     */
    private static ObjectNode putEventsForm(String busArn, String source, String detailType) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("EventBusArn", busArn);
        request.putArray("Entries").addObject().put("Source", source).put("DetailType", detailType);
        return request;
    }

    private static long batchSize(SubscriberV2 subscriber, Entry entry) {
        if (entry.body() == null || TargetType.of(subscriber) != TargetType.BUS) {
            return entry.size();
        }
        return forwardedData(subscriber, entry).length;
    }

    /** A RAW subscriber forwards an opaque event's own bytes, not the Base64 text the other targets get. */
    private static byte[] forwardedData(SubscriberV2 subscriber, Entry entry) {
        return "RAW".equals(transformerType(subscriber)) && entry.event().opaque()
                ? Base64.getDecoder().decode(entry.body()) : entry.body().getBytes(StandardCharsets.UTF_8);
    }

    private static String forwardedContentType(PublishedEvent event) {
        String contentType = JsonNodes.asText(event.systemMetadata().path("ContentType"));
        return RawEvents.AVRO.equals(contentType) || RawEvents.PROTOBUF.equals(contentType)
                ? RawEvents.JSON : contentType;
    }

    private static Failure busFailure(String errorCode, AwsException e) {
        String requestId = UUID.randomUUID().toString();
        return new Failure(errorCode, e.getMessage() + " (Service: EventBridgeNexusInternal, Status Code: "
                + e.getHttpStatus() + ", Request ID: " + requestId + ") (SDK Attempt Count: 1)", requestId);
    }

    private static ObjectNode rawEventsRequest(String busArn, List<ForwardedEvent> forwarded,
                                               boolean contentBased) {
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.put("EventBusArn", busArn);
        ArrayNode entries = request.putArray("Entries");
        for (ForwardedEvent event : forwarded) {
            ObjectNode entry = entries.addObject();
            entry.put("Data", event.data());
            ObjectNode metadata = entry.putObject("Metadata");
            event.metadata().forEach(metadata::put);
            ObjectNode system = entry.putObject("SystemMetadata");
            system.put("ContentType", event.contentType());
            if (event.groupId() != null) {
                system.put("EventGroupId", event.groupId());
            }
            if (event.deduplicationId() != null) {
                system.put("DeduplicationId", event.deduplicationId());
            }
        }
        if (contentBased) {
            request.putObject("DeduplicationConfiguration").put("DeduplicationType", WebhookEvents.CONTENT_BASED);
        }
        return request;
    }

    private static void requireBase64BinaryValues(List<Entry> entries) {
        for (Entry entry : entries) {
            for (MessageAttribute attribute : entry.parameters().attributes()) {
                if (attribute.binaryValue() == null) {
                    continue;
                }
                try {
                    Base64.getDecoder().decode(attribute.binaryValue());
                } catch (IllegalArgumentException e) {
                    throw customerValidation("Message attribute '" + attribute.name()
                            + "' binaryValue is not valid base64");
                }
            }
        }
    }

    private static int delaySeconds(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION",
                    "delaySeconds must be a valid integer, got: " + value, null));
        }
    }

    private Failure sendToQueue(SubscriberV2 subscriber, List<Entry> entries, AwsArnUtils.Arn queue,
                                String queueUrl) {
        String queueArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        if (!role.mayCall(subscriber, TargetType.QUEUE.operation(), queueRequest(queueUrl))) {
            return sqsService.queueExists(queueUrl, queue.region()) ? accessDenied(queueArn) : queueNotFound();
        }
        try {
            checkRequest(entries, queue, queueUrl);
        } catch (AwsException e) {
            if ("AWS.SimpleQueueService.NonExistentQueue".equals(e.getErrorCode())) {
                return queueNotFound();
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
                for (MessageAttribute attribute : entry.parameters().attributes()) {
                    attributes.put(attribute.name(), SqsService.messageAttributeValue(attribute.name(),
                            attribute.dataType(), attribute.stringValue(), attribute.binaryValue()));
                }
                MessageParameters parameters = entry.parameters();
                sqsService.sendMessage(queueUrl, entry.body(), parameters.delaySeconds(), parameters.groupId(),
                        parameters.deduplicationId(), attributes.isEmpty() ? null : attributes, queue.region());
            } catch (AwsException e) {
                refused.add(e.getErrorCode());
            } catch (RuntimeException e) {
                LOG.warnv(e, "EventBridge V2 failed to send an entry to {0}", queueUrl);
                refused.add("InternalFailure");
            }
        }
        return partialBatchFailure(refused);
    }

    private static Failure partialBatchFailure(Set<String> refusedCodes) {
        if (refusedCodes.isEmpty()) {
            return null;
        }
        return new Failure("PARTIAL_BATCH_FAILURE", "The target rejected one or more batch entries. "
                + "Target error codes: " + String.join(", ", refusedCodes) + ".", null);
    }

    private Failure sendToTopic(SubscriberV2 subscriber, List<Entry> entries, String topicArn, String region) {
        String requestId = UUID.randomUUID().toString();
        List<Map<String, Object>> publishEntries = new ArrayList<>();
        for (int position = 0; position < entries.size(); position++) {
            Entry entry = entries.get(position);
            MessageParameters parameters = entry.parameters();
            Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
            for (MessageAttribute attribute : parameters.attributes()) {
                attributes.put(attribute.name(), attribute.binaryValue() == null
                        ? new MessageAttributeValue(attribute.stringValue(), attribute.dataType())
                        : new MessageAttributeValue(Base64.getDecoder().decode(attribute.binaryValue()),
                                attribute.dataType()));
            }
            Map<String, Object> publishEntry = new LinkedHashMap<>();
            publishEntry.put("Id", String.valueOf(position));
            publishEntry.put("Message", entry.body());
            publishEntry.put("Subject", parameters.subject());
            publishEntry.put("MessageStructure", parameters.messageStructure());
            publishEntry.put("MessageGroupId", parameters.groupId());
            publishEntry.put("MessageDeduplicationId", parameters.deduplicationId());
            publishEntry.put("MessageAttributes", attributes);
            publishEntries.add(publishEntry);
        }
        SnsService.BatchPublishResult result;
        try {
            if (!role.mayCall(subscriber, TargetType.TOPIC.operation(),
                    JsonNodeFactory.instance.objectNode().put("TopicArn", topicArn))) {
                snsService.checkBatchMembers(publishEntries);
                return accessDenied(topicArn);
            }
            result = snsService.publishBatch(topicArn, publishEntries, region);
        } catch (AwsException e) {
            if ("NotFound".equals(e.getErrorCode())) {
                return new Failure("RESOURCE_NOT_FOUND", "Topic does not exist (Service: Sns, Status Code: 404, "
                        + "Request ID: " + requestId + ") (SDK Attempt Count: 1)", requestId);
            }
            return new Failure("CUSTOMER_VALIDATION", e.getMessage(), requestId);
        }
        Set<String> refused = new LinkedHashSet<>();
        for (String[] failed : result.failed()) {
            refused.add(failed[1]);
        }
        return partialBatchFailure(refused);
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

    private List<MessageAttribute> messageAttributes(String block, JsonNode attributes, JsonNode events,
                                                     Instant now) {
        Map<String, MessageAttribute> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> attribute : attributes.properties()) {
            String name = expressions.parameter(attribute.getKey(), events, now);
            if (name == null) {
                throw customerValidation(block + ".MessageAttributes name resolved to null");
            }
            JsonNode value = attribute.getValue();
            String dataType = JsonNodes.asText(value.path("DataType"), null);
            MessageAttribute resolvedAttribute;
            if (value.hasNonNull("BinaryValue")) {
                resolvedAttribute = new MessageAttribute(name, dataType, null,
                        JsonNodes.asText(value.get("BinaryValue")));
            } else {
                String stringValue = expressions.parameter(JsonNodes.asText(value.path("StringValue"), ""), events,
                        now);
                resolvedAttribute = new MessageAttribute(name, dataType, stringValue == null ? "" : stringValue, null);
            }
            if (resolved.put(name, resolvedAttribute) != null) {
                throw customerValidation(block + ".MessageAttributes contains multiple names that resolve to \""
                        + name + "\"");
            }
        }
        return new ArrayList<>(resolved.values());
    }

    private static DeliveryFailureException customerValidation(String message) {
        return new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION", message, null));
    }
}
