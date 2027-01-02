package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3Service.ObjectRead;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sns.SnsService;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SageMaker's asynchronous inference: a request waits in its endpoint's queue, the container's answer goes to S3, and
 * the endpoint configuration's topics are told the outcome. The queue is in memory, so a restart loses what waits.
 */
@ApplicationScoped
public class SageMakerAsyncInference implements Resettable {

    static final Duration DEFAULT_TIME_IN_QUEUE = Duration.ofSeconds(21_600);
    static final Duration DEFAULT_INVOCATION_TIMEOUT = Duration.ofSeconds(900);
    /** How many invocations an endpoint takes at once when its configuration leaves that to SageMaker. */
    private static final int DEFAULT_CONCURRENCY = 4;
    private static final int MAX_INPUT_BYTES = 1 << 30;
    private static final int MAX_NOTIFIED_RESPONSE_BYTES = 128 * 1024;
    /** How often a waiting request looks again at its endpoint and at how long it has waited. */
    private static final Duration QUEUE_POLL = Duration.ofMillis(500);
    private static final DateTimeFormatter EVENT_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Logger LOG = Logger.getLogger(SageMakerAsyncInference.class);

    private final SageMakerService service;
    private final SageMakerRuntimeInvoker invoker;
    private final S3Service s3Service;
    private final SnsService snsService;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Map<QueueKey, EndpointQueue> queues = new ConcurrentHashMap<>();
    private ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    /** A request's own settings; every member but the durations may be null. */
    record Request(String contentType, String accept, String customAttributes, String inferenceId,
                   String inputLocation, String outputPathExtension, String filename, Duration timeInQueue,
                   Duration invocationTimeout, byte[] body) { }

    /** Where the outcome will be; a location the endpoint's configuration does not give is null. */
    record Accepted(String inferenceId, String outputLocation, String failureLocation) { }

    /** An endpoint, told by its creation time from another that took its name later. */
    private record QueueKey(String accountId, String region, String endpointName, long endpointCreated) { }

    private record Queued(QueueKey endpoint, Request request, Accepted accepted, JsonNode config, Instant received) {

        String accountId() {
            return endpoint.accountId();
        }

        String region() {
            return endpoint.region();
        }

        String endpointName() {
            return endpoint.endpointName();
        }
    }

    /** The requests an endpoint has not started yet, in the order they came, and how many it is running. */
    private static final class EndpointQueue {
        private final Deque<Queued> waiting = new ArrayDeque<>();
        private int running;

        private synchronized void add(Queued queued) {
            waiting.addLast(queued);
        }

        /**
         * Starts {@code queued} once it is first and fewer than {@code concurrency} run, waiting {@code patience}
         * at most.
         */
        private synchronized boolean start(Queued queued, int concurrency, Duration patience)
                throws InterruptedException {
            if (!startable(queued, concurrency)) {
                wait(Math.max(1, patience.toMillis()));
                if (!startable(queued, concurrency)) {
                    return false;
                }
            }
            waiting.removeFirst();
            running++;
            notifyAll();
            return true;
        }

        private boolean startable(Queued queued, int concurrency) {
            return waiting.peekFirst() == queued && running < concurrency;
        }

        /** Puts a started request back at the head, for the endpoint it was started for has changed. */
        private synchronized void putBack(Queued queued) {
            running--;
            waiting.addFirst(queued);
            notifyAll();
        }

        private synchronized void finished() {
            running--;
            notifyAll();
        }

        private synchronized void leave(Queued queued) {
            waiting.removeIf(held -> held == queued);
            notifyAll();
        }

        private synchronized boolean isIdle() {
            return running == 0 && waiting.isEmpty();
        }
    }

    /** An invocation that did not complete, with the container's answer when it gave one. */
    private static final class InvocationFailure extends Exception {
        private final transient Reply reply;

        private InvocationFailure(String message, Reply reply) {
            super(message);
            this.reply = reply;
        }
    }

    @Inject
    SageMakerAsyncInference(SageMakerService service, SageMakerRuntimeInvoker invoker, S3Service s3Service,
                            SnsService snsService, ObjectMapper mapper, Clock clock) {
        this.service = service;
        this.invoker = invoker;
        this.s3Service = s3Service;
        this.snsService = snsService;
        this.mapper = mapper;
        this.clock = clock;
    }

    /**
     * Queues the request and returns where its outcome will be.
     *
     * @throws AwsException {@code ValidationError} when the endpoint is missing, not {@code InService} or not made for
     *                      asynchronous inference, or the request has no input or two
     */
    Accepted invoke(String accountId, String region, String endpointName, Request request) {
        boolean inline = request.body() != null && request.body().length > 0;
        if (inline == (request.inputLocation() != null)) {
            throw validation("Provide exactly one of Body and InputLocation.");
        }
        if (request.inputLocation() != null) {
            requireS3Object(request.inputLocation());
        }
        EndpointResource endpoint = invoker.requireInService(accountId, region, endpointName);
        JsonNode config = invoker.requireAsynchronous(endpoint);
        String id = request.inferenceId() != null ? request.inferenceId() : UUID.randomUUID().toString();
        JsonNode output = config.path("OutputConfig");
        String extension = request.outputPathExtension() == null ? "" : request.outputPathExtension();
        Accepted accepted = new Accepted(id,
                location(output, "S3OutputPath", extension,
                        request.filename() != null ? request.filename() : id + ".out"),
                location(output, "S3FailurePath", "", id + "-error.out"));
        Queued queued = new Queued(new QueueKey(accountId, region, endpointName, endpoint.creationTime), request,
                accepted, config, clock.instant());
        submit(queued);
        return accepted;
    }

    /** Sends the notification that shows a new endpoint's topics can be reached, as each start of an endpoint does. */
    void sendTestNotifications(String region, String endpointName) {
        service.endpoint(region, endpointName).ifPresent(endpoint -> service.asyncInferenceConfig(endpoint)
                .ifPresent(config -> {
                    ObjectNode event = event("TestNotification");
                    JsonNode topics = notification(config);
                    publish(endpoint.accountId, region, SageMakerService.text(topics, "SuccessTopic"), event);
                    publish(endpoint.accountId, region, SageMakerService.text(topics, "ErrorTopic"), event);
                }));
    }

    private void process(Queued queued, EndpointQueue queue) {
        boolean started = false;
        try {
            started = awaitTurn(queued, queue);
            if (started) {
                finish(queued, answer(queued), null);
            } else {
                LOG.debugv("SageMaker endpoint {0} is gone; dropping inference {1}", queued.endpointName(),
                        queued.accepted().inferenceId());
            }
        } catch (InvocationFailure e) {
            finishFailed(queued, e);
        } catch (InterruptedException e) {
            stopped(queued);
        } catch (RuntimeException e) {
            LOG.warnv(e, "SageMaker inference {0} could not be run", queued.accepted().inferenceId());
            finishFailed(queued, new InvocationFailure("The request could not be run: " + e.getMessage(), null));
        } finally {
            if (started) {
                queue.finished();
            } else {
                queue.leave(queued);
            }
            queues.computeIfPresent(queued.endpoint(), (key, held) -> held.isIdle() ? null : held);
        }
    }

    /**
     * Waits for the endpoint to be able to take the request, through an update that restarts its container; false
     * when the endpoint has been deleted, whether or not another took its name since. The limit on what runs at once
     * is the one the endpoint has at that moment.
     */
    private boolean awaitTurn(Queued queued, EndpointQueue queue) throws InterruptedException, InvocationFailure {
        Instant deadline = queued.received().plus(queued.request().timeInQueue());
        while (true) {
            Optional<EndpointResource> endpoint = endpoint(queued);
            if (endpoint.isEmpty()) {
                return false;
            }
            Duration left = Duration.between(clock.instant(), deadline);
            if (left.isNegative()) {
                throw expired();
            }
            Duration patience = left.compareTo(QUEUE_POLL) < 0 ? left : QUEUE_POLL;
            long generation = endpoint.get().generation;
            if (isStarting(endpoint.get())) {
                Thread.sleep(Math.max(1, patience.toMillis()));
                continue;
            }
            if (!queue.start(queued, concurrency(endpoint.get()), patience)) {
                continue;
            }
            if (endpoint(queued).filter(held -> held.generation == generation && !isStarting(held)).isPresent()) {
                return true;
            }
            queue.putBack(queued);
        }
    }

    private static boolean isStarting(EndpointResource endpoint) {
        return "Creating".equals(endpoint.endpointStatus) || "Updating".equals(endpoint.endpointStatus);
    }

    private Optional<EndpointResource> endpoint(Queued queued) {
        return service.endpoint(queued.accountId(), queued.region(), queued.endpointName())
                .filter(held -> held.creationTime == queued.endpoint().endpointCreated());
    }

    private int concurrency(EndpointResource endpoint) {
        return service.asyncInferenceConfig(endpoint)
                .map(config -> config.path("ClientConfig").path("MaxConcurrentInvocationsPerInstance"))
                .map(limit -> limit.asInt(DEFAULT_CONCURRENCY))
                .orElse(DEFAULT_CONCURRENCY);
    }

    private void finishFailed(Queued queued, InvocationFailure failure) {
        try {
            finish(queued, null, failure);
        } catch (InterruptedException e) {
            stopped(queued);
        }
    }

    private static void stopped(Queued queued) {
        Thread.currentThread().interrupt();
        LOG.debugv("SageMaker inference {0} was stopped", queued.accepted().inferenceId());
    }

    private static InvocationFailure expired() {
        return new InvocationFailure("The request expired in the queue.", null);
    }

    private Reply answer(Queued queued) throws InvocationFailure, InterruptedException {
        Request request = queued.request();
        byte[] input = request.inputLocation() == null ? request.body() : download(queued);
        try {
            Reply reply = invoker.invokeWithin(queued.accountId(), queued.region(), queued.endpointName(),
                    new Invocation(request.contentType(), request.accept(), null, input), request.customAttributes(),
                    request.invocationTimeout());
            if (reply.statusCode() >= 400) {
                throw new InvocationFailure(new SageMakerModelErrorException(reply.statusCode(),
                        new String(reply.body(), StandardCharsets.UTF_8)).getMessage(), reply);
            }
            return reply;
        } catch (RuntimeException e) {
            LOG.debugv(e, "SageMaker inference {0} failed", queued.accepted().inferenceId());
            throw new InvocationFailure(e.getMessage() == null ? e.toString() : e.getMessage(), null);
        }
    }

    private byte[] download(Queued queued) throws InvocationFailure {
        S3Uri input = S3Uri.parse(queued.request().inputLocation());
        try (ObjectRead object = RequestScopes.callAsService(queued.accountId(), queued.region(),
                () -> s3Service.openObject(input.bucket(), input.key(), null))) {
            byte[] data = object.object().getSize() > MAX_INPUT_BYTES ? null
                    : object.body().readNBytes(MAX_INPUT_BYTES + 1);
            if (data == null || data.length > MAX_INPUT_BYTES) {
                throw new InvocationFailure("The input is larger than 1 GB.", null);
            }
            return data;
        } catch (IOException | RuntimeException e) {
            throw new InvocationFailure("Could not download " + queued.request().inputLocation() + ": "
                    + e.getMessage(), null);
        }
    }

    /** Stores the outcome and tells the topic of it; {@code failure} is null for a completed invocation. */
    private void finish(Queued queued, Reply reply, InvocationFailure failure) throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (failure == null) {
            try {
                store(queued, queued.accepted().outputLocation(), reply.body(), reply.contentType());
            } catch (RuntimeException e) {
                finish(queued, null, new InvocationFailure("Could not upload the response to "
                        + queued.accepted().outputLocation() + ": " + e.getMessage(), null));
                return;
            }
            notifyTopic(queued, reply, null);
            return;
        }
        Reply answered = failure.reply != null ? failure.reply
                : new Reply(0, "text/plain", failure.getMessage().getBytes(StandardCharsets.UTF_8));
        try {
            store(queued, queued.accepted().failureLocation(), answered.body(), answered.contentType());
        } catch (RuntimeException e) {
            LOG.warnv("Could not upload the failure of SageMaker inference {0}: {1}",
                    queued.accepted().inferenceId(), e.getMessage());
        }
        notifyTopic(queued, failure.reply, failure.getMessage());
    }

    private void store(Queued queued, String location, byte[] body, String contentType) {
        if (location == null) {
            return;
        }
        S3Uri target = S3Uri.parse(location);
        String key = SageMakerService.text(queued.config().path("OutputConfig"), "KmsKeyId");
        PutObjectOptions options = new PutObjectOptions();
        if (key != null && !key.isEmpty()) {
            options.withServerSideEncryption("aws:kms").withSseKmsKeyId(key);
        }
        RequestScopes.callAsService(queued.accountId(), queued.region(), () -> s3Service.putObject(target.bucket(),
                target.key(), body, contentType, Map.of(), options));
    }

    private void notifyTopic(Queued queued, Reply reply, String failureReason) {
        boolean completed = failureReason == null;
        JsonNode topics = notification(queued.config());
        Request request = queued.request();
        ObjectNode event = event("InferenceResult");
        event.put("awsRegion", queued.region());
        event.put("eventTime", EVENT_TIME.format(clock.instant()));
        event.put("receivedTime", EVENT_TIME.format(queued.received()));
        event.put("invocationStatus", completed ? "Completed" : "Failed");
        event.put("inferenceId", queued.accepted().inferenceId());
        ObjectNode asked = event.putObject("requestParameters");
        JsonNodes.putIfPresent(asked, "contentType", request.contentType());
        asked.put("endpointName", queued.endpointName());
        JsonNodes.putIfPresent(asked, "inputLocation", request.inputLocation());
        ObjectNode answered = event.putObject("responseParameters");
        JsonNodes.putIfPresent(answered, "contentType", reply == null ? null : reply.contentType());
        JsonNodes.putIfPresent(answered, "outputLocation",
                completed ? queued.accepted().outputLocation() : queued.accepted().failureLocation());
        JsonNodes.putIfPresent(event, "failureReason", failureReason);
        String included = completed ? "SUCCESS_NOTIFICATION_TOPIC" : "ERROR_NOTIFICATION_TOPIC";
        if (reply != null && reply.body().length <= MAX_NOTIFIED_RESPONSE_BYTES
                && topics.path("IncludeInferenceResponseIn").valueStream()
                .anyMatch(topic -> included.equals(topic.stringValue()))) {
            event.putObject("responseBody").put("content", Base64.getEncoder().encodeToString(reply.body()))
                    .put("encoding", "BASE64");
        }
        publish(queued.accountId(), queued.region(),
                SageMakerService.text(topics, completed ? "SuccessTopic" : "ErrorTopic"), event);
    }

    private void publish(String accountId, String region, String topicArn, ObjectNode event) {
        if (topicArn == null || topicArn.isEmpty()) {
            return;
        }
        try {
            RequestScopes.callAsService(accountId, region, () -> snsService.publish(topicArn, null, event.toString(),
                    null, AwsArnUtils.regionOrDefault(topicArn, region)));
        } catch (RuntimeException e) {
            LOG.warnv("Could not notify {0} of a SageMaker {1}: {2}", topicArn,
                    SageMakerService.text(event, "eventName"), e.getMessage());
        }
    }

    private ObjectNode event(String name) {
        return mapper.createObjectNode().put("eventVersion", "1.0").put("eventSource", "aws:sagemaker")
                .put("eventName", name);
    }

    private static JsonNode notification(JsonNode config) {
        return config.path("OutputConfig").path("NotificationConfig");
    }

    private static String location(JsonNode output, String member, String extension, String filename) {
        String path = SageMakerService.text(output, member);
        if (path == null || path.isEmpty()) {
            return null;
        }
        StringBuilder location = new StringBuilder(path);
        for (String part : new String[] {extension, filename}) {
            if (!part.isEmpty()) {
                if (location.charAt(location.length() - 1) != '/' && !part.startsWith("/")) {
                    location.append('/');
                }
                location.append(part);
            }
        }
        return location.toString();
    }

    private static void requireS3Object(String location) {
        if (SageMakerService.requiredS3Uri("InputLocation", location, "ValidationError").key().isEmpty()) {
            throw validation("InputLocation must name an object as s3://bucket/key: " + location);
        }
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private synchronized void submit(Queued queued) {
        EndpointQueue queue = queues.compute(queued.endpoint(), (key, held) -> {
            EndpointQueue joined = held == null ? new EndpointQueue() : held;
            joined.add(queued);
            return joined;
        });
        workers.submit(() -> process(queued, queue));
    }

    @Override
    public synchronized void clear() {
        workers.shutdownNow();
        workers = Executors.newVirtualThreadPerTaskExecutor();
        queues.clear();
    }

    @PreDestroy
    synchronized void stop() {
        workers.shutdownNow();
    }
}
