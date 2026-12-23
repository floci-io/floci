package io.floci.aws.services.pipes;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.kafka.KafkaHeaderDto;
import io.floci.aws.core.common.kafka.KafkaOffsetDto;
import io.floci.aws.core.common.kafka.KafkaRecordDto;
import io.floci.aws.core.common.kafka.KafkaTopicPartition;
import io.floci.aws.services.dynamodb.DynamoDbStreamService;
import io.floci.aws.services.dynamodb.DynamoDbTtlIdentity;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisRecord;
import io.floci.aws.services.kinesis.model.KinesisShard;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.aws.services.lambda.StreamBatchFailures;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.sqs.SqsEventRecordBuilder;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.core.lifecycle.Resettable;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

@ApplicationScoped
public class PipesPoller implements Resettable {

    private static final Logger LOG = Logger.getLogger(PipesPoller.class);
    static final long POLL_INTERVAL_MS = 1000;
    private static final int DEFAULT_BATCH_SIZE = 10;
    private static final String RETRY_ATTEMPTS_EXHAUSTED = "RetryAttemptsExhausted";
    private static final String RECORD_AGE_EXCEEDED = "RecordAgeExceeded";
    private static final long FIRST_RETRY_BACKOFF_MS = 300;
    private static final long MAX_RETRY_BACKOFF_MS = 60_000;
    private static final DateTimeFormatter DEAD_LETTER_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DEAD_LETTER_ARRIVAL =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    /**
     * An event bus, queue or topic takes at most this many events in one request, and AWS does not
     * invoke such a target with an enrichment's array past it: the batch fails instead.
     */
    private static final int ENRICHED_BATCH_LIMIT = 10;

    private final Vertx vertx;
    private final SqsService sqsService;
    private final KinesisService kinesisService;
    private final DynamoDbStreamReader streamReader;
    private final PipesKafkaConsumerManager kafkaConsumerManager;
    private final PipesTargetInvoker targetInvoker;
    private final PipesFilterMatcher filterMatcher;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final RegionResolver regionResolver;
    private volatile LongSupplier clockMs = System::currentTimeMillis;
    private volatile long pollIntervalMs = POLL_INTERVAL_MS;
    private final ConcurrentHashMap<String, Long> timerIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> activePolls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, KinesisProgress> kinesisProgress = new ConcurrentHashMap<>();
    /** Per pipe, its DynamoDB Stream progress, which a poll only starts while the pipe polls. */
    private final ConcurrentHashMap<String, DynamoDbProgress> dynamoDbProgress = new ConcurrentHashMap<>();
    private final ExecutorService pollExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "pipes-poller");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public PipesPoller(Vertx vertx,
                       SqsService sqsService,
                       KinesisService kinesisService,
                       DynamoDbStreamReader streamReader,
                       PipesKafkaConsumerManager kafkaConsumerManager,
                       PipesTargetInvoker targetInvoker,
                       PipesFilterMatcher filterMatcher,
                       ObjectMapper objectMapper,
                       EmulatorConfig config,
                       RegionResolver regionResolver) {
        this.vertx = vertx;
        this.sqsService = sqsService;
        this.kinesisService = kinesisService;
        this.streamReader = streamReader;
        this.kafkaConsumerManager = kafkaConsumerManager;
        this.targetInvoker = targetInvoker;
        this.filterMatcher = filterMatcher;
        this.objectMapper = objectMapper;
        this.baseUrl = config.effectiveBaseUrl();
        this.regionResolver = regionResolver;
    }

    void setClockForTest(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    /** Lets a test start pipes whose timer does not fire while it drives their polls itself. */
    void setPollIntervalForTest(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    @PreDestroy
    void shutdown() {
        pollExecutor.shutdownNow();
        timerIds.values().forEach(vertx::cancelTimer);
        timerIds.clear();
        LOG.info("PipesPoller shut down");
    }

    public void clear() {
        timerIds.values().forEach(vertx::cancelTimer);
        timerIds.clear();
        activePolls.clear();
        kinesisProgress.clear();
        dynamoDbProgress.clear();
    }

    public void startPolling(Pipe pipe) {
        String pipeKey = pipeKey(pipe);
        if (timerIds.containsKey(pipeKey)) {
            return;
        }
        // A restarted pipe resumes from its checkpoint but retries a failing batch from scratch, as AWS does.
        // The retries get a new map rather than a cleared one, so a poll that outlived the stop records its
        // failure where no later poll looks.
        dynamoDbProgress.computeIfPresent(pipeKey, (key, progress) -> new DynamoDbProgress(
                progress.committed(), progress.finished(), new ConcurrentHashMap<>()));
        long timerId = vertx.setPeriodic(pollIntervalMs, id -> pollAndInvoke(pipe));
        timerIds.put(pipeKey, timerId);
        LOG.infov("Pipe {0}: started polling source {1}", pipe.getName(), pipe.getSource());
    }

    public void stopPolling(Pipe pipe) {
        String pipeKey = pipeKey(pipe);
        Long timerId = timerIds.remove(pipeKey);
        if (timerId != null) {
            vertx.cancelTimer(timerId);
            kinesisProgress.remove(pipeKey);
            kafkaConsumerManager.close(pipe);
            LOG.infov("Pipe {0}: stopped polling", pipe.getName());
        }
    }

    public boolean isPolling(Pipe pipe) {
        return timerIds.containsKey(pipeKey(pipe));
    }

    /** Drops the pipe's DynamoDB Stream progress, which a stop keeps so a restart resumes from it. */
    public void forget(Pipe pipe) {
        dynamoDbProgress.remove(pipeKey(pipe));
    }

    private void pollAndInvoke(Pipe pipe) {
        String pipeKey = pipeKey(pipe);
        if (activePolls.putIfAbsent(pipeKey, Boolean.TRUE) != null) {
            return;
        }
        pollExecutor.submit(() -> {
            try {
                if (pipe.getDesiredState() != DesiredState.RUNNING) {
                    return;
                }
                String sourceArn = pipe.getSource();
                // A source that names no Region, such as a self-managed Kafka URI, polls in the default Region.
                String region = regionResolver.regionOf(sourceArn);
                if (AwsArnUtils.isArnFor(sourceArn, "sqs")) {
                    pollSqs(pipe, region);
                } else if (AwsArnUtils.isArnFor(sourceArn, "kinesis")) {
                    pollKinesis(pipe, region);
                } else if (AwsArnUtils.isArnFor(sourceArn, "dynamodb")) {
                    pollDynamoDbStreams(pipe, region);
                } else if (isKafkaSource(sourceArn)) {
                    pollKafka(pipe, region);
                } else {
                    LOG.warnv("Pipe {0}: unsupported source type: {1}", pipe.getName(), sourceArn);
                }
            } catch (Exception e) {
                LOG.warnv("Pipe {0}: poll error: {1} ({2})",
                        pipe.getName(), e.getMessage(), e.getClass().getSimpleName());
            } finally {
                activePolls.remove(pipeKey);
            }
        });
    }

    void pollSqs(Pipe pipe, String region) {
        String queueUrl = AwsArnUtils.arnToQueueUrl(pipe.getSource(), baseUrl);
        int batchSize = getBatchSize(pipe, "SqsQueueParameters");
        List<Message> messages = sqsService.receiveMessage(queueUrl, Math.min(10, batchSize), 30, 0, region);
        if (messages.isEmpty()) {
            return;
        }
        LOG.infov("Pipe {0}: received {1} SQS message(s)", pipe.getName(), messages.size());

        List<ObjectNode> recordNodes = buildSqsRecordNodes(messages, pipe);
        List<JsonNode> filtered = filterMatcher.applyFilterCriteria(
                new ArrayList<>(recordNodes), pipe.getSourceParameters());

        // Build a set of messageIds that matched the filter
        Set<String> matchedMessageIds = new HashSet<>();
        for (JsonNode node : filtered) {
            if (node.has("messageId")) {
                matchedMessageIds.add(JsonNodes.asText(node.get("messageId")));
            }
        }

        // Delete non-matching messages immediately (AWS behavior: filtered-out messages are consumed)
        for (Message msg : messages) {
            if (!matchedMessageIds.contains(msg.getMessageId())) {
                try {
                    sqsService.deleteMessage(queueUrl, msg.getReceiptHandle(), region);
                } catch (Exception e) {
                    LOG.warnv("Pipe {0}: failed to delete SQS message {1}: {2}",
                            pipe.getName(), msg.getMessageId(), e.getMessage());
                }
            }
        }

        if (filtered.isEmpty()) {
            return;
        }

        // AWS EventBridge Pipes: source → filter → ENRICHMENT → target. When an enrichment is
        // configured it is invoked once with the filtered events (as a bare JSON array, matching the
        // Lambda's SQSRecord[] input) and its response is forwarded to the target.
        if (hasEnrichment(pipe)) {
            if (deliverEnrichedBatch(pipe, filtered, region)) {
                deleteMatchedMessages(pipe, queueUrl, messages, matchedMessageIds, region);
            }
            return;
        }

        if (isLambdaTarget(pipe)) {
            String eventJson = wrapRecords(filtered);
            if (invokeWithDlq(pipe, eventJson, region)) {
                deleteMatchedMessages(pipe, queueUrl, messages, matchedMessageIds, region);
            }
        } else {
            Map<String, Message> messagesById = new HashMap<>();
            for (Message msg : messages) {
                messagesById.put(msg.getMessageId(), msg);
            }
            for (JsonNode record : filtered) {
                String messageId = JsonNodes.asText(record.get("messageId"));
                if (invokeWithDlq(pipe, record.toString(), region)) {
                    Message msg = messagesById.get(messageId);
                    if (msg != null) {
                        try {
                            sqsService.deleteMessage(queueUrl, msg.getReceiptHandle(), region);
                        } catch (Exception e) {
                            LOG.warnv("Pipe {0}: failed to delete SQS message {1}: {2}",
                                    pipe.getName(), msg.getMessageId(), e.getMessage());
                        }
                    }
                }
            }
        }
    }

    /** Deletes the messages a delivered batch consumed, the ones the filter admitted. */
    private void deleteMatchedMessages(Pipe pipe, String queueUrl, List<Message> messages,
                                       Set<String> matchedMessageIds, String region) {
        for (Message msg : messages) {
            if (matchedMessageIds.contains(msg.getMessageId())) {
                try {
                    sqsService.deleteMessage(queueUrl, msg.getReceiptHandle(), region);
                } catch (Exception e) {
                    LOG.warnv("Pipe {0}: failed to delete SQS message {1}: {2}",
                            pipe.getName(), msg.getMessageId(), e.getMessage());
                }
            }
        }
    }

    /**
     * The next iterator of each shard being read, and the closed shards read to their end, by shard ID.
     * A stream recreated under the same name reuses the shard IDs of the one before it, so this holds
     * only for the stream created at {@code streamCreated}. {@code atStart} holds the shards the pipe found on
     * its first poll, the ones a {@code LATEST} starting position applies to.
     */
    private record KinesisProgress(Instant streamCreated, Map<String, String> iterators, Set<String> finished,
                                   Set<String> atStart) {}

    /**
     * Reads every readable shard once. A shard that a split or merge created waits until its parents are
     * read to their end, so the records of a partition key stay in order. A {@code LATEST} pipe is pinned
     * after the newest record of every shard it finds on its first poll, so only later writes are delivered;
     * a shard that appears afterwards, and a stream recreated under the same name, is read from its oldest
     * record. An {@code AT_TIMESTAMP} pipe reads every shard from its timestamp.
     */
    void pollKinesis(Pipe pipe, String region) {
        String streamName = kinesisStreamName(pipe.getSource());
        KinesisStream stream = kinesisService.describeStreamForAccount(pipe.getAccountId(), streamName, region);
        Instant streamCreated = stream.getStreamCreationTimestamp();
        Set<String> listed = new HashSet<>();
        stream.getShards().forEach(shard -> listed.add(shard.getShardId()));
        KinesisStart start = KinesisStart.of(pipe.getSourceParameters());
        KinesisProgress progress = kinesisProgress.compute(pipeKey(pipe), (key, current) -> {
            if (current != null && Objects.equals(current.streamCreated(), streamCreated)) {
                return current;
            }
            Set<String> atStart = ConcurrentHashMap.newKeySet();
            if (current == null && "LATEST".equals(start.type())) {
                atStart.addAll(listed);
            }
            return new KinesisProgress(streamCreated, new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet(),
                    atStart);
        });
        // Before any shard is read: a shard that waits for its parent is pinned now, not when its turn comes.
        for (String shardId : progress.atStart()) {
            if (!progress.finished().contains(shardId)) {
                progress.iterators().computeIfAbsent(shardId, id ->
                        initKinesisIterator(streamName, id, region, pipe.getAccountId(), start));
            }
        }
        for (KinesisShard shard : stream.getShards()) {
            String shardId = shard.getShardId();
            if (progress.finished().contains(shardId)
                    || awaitsParent(shard.getParentShardId(), listed, progress)
                    || awaitsParent(shard.getAdjacentParentShardId(), listed, progress)) {
                continue;
            }
            try {
                pollKinesisShard(pipe, region, streamName, shardId, progress);
            } catch (Exception e) {
                LOG.warnv("Pipe {0}: failed to poll {1} of Kinesis stream {2}: {3} ({4})", pipe.getName(),
                        shardId, streamName, e.getMessage(), e.getClass().getSimpleName());
            }
        }
    }

    private static boolean awaitsParent(String parentShardId, Set<String> listed, KinesisProgress progress) {
        return parentShardId != null && listed.contains(parentShardId)
                && !progress.finished().contains(parentShardId);
    }

    private void pollKinesisShard(Pipe pipe, String region, String streamName, String shardId,
                                  KinesisProgress progress) {
        String pipeAccountId = pipe.getAccountId();
        int batchSize = getBatchSize(pipe, "KinesisStreamParameters");
        String iterator = progress.iterators().get(shardId);
        boolean seeking = false;
        if (iterator == null) {
            KinesisStart start = KinesisStart.of(pipe.getSourceParameters());
            KinesisStart from = "AT_TIMESTAMP".equals(start.type()) || progress.atStart().contains(shardId)
                    ? start : KinesisStart.TRIM_HORIZON;
            iterator = initKinesisIterator(streamName, shardId, region, pipeAccountId, from);
            if (iterator == null) {
                return;
            }
            seeking = "AT_TIMESTAMP".equals(from.type());
        }
        try {
            Map<String, Object> result = (pipeAccountId != null)
                    ? kinesisService.getRecordsForAccount(pipeAccountId, iterator, batchSize, region)
                    : kinesisService.getRecords(iterator, batchSize, region);
            String nextIterator = (String) result.get("NextShardIterator");
            List<?> records = (List<?>) result.get("Records");
            // Moves on before filtering or delivery, so a batch is read once whatever becomes of it.
            if (nextIterator == null) {
                progress.iterators().remove(shardId);
                progress.finished().add(shardId);
            } else if (!seeking || (records != null && !records.isEmpty())) {
                // Nothing at or after the timestamp yet: the next poll seeks by timestamp again, because
                // the continuation would also deliver a record that arrives before a timestamp still ahead.
                progress.iterators().put(shardId, nextIterator);
            }
            if (records == null || records.isEmpty()) {
                return;
            }
            LOG.infov("Pipe {0}: received {1} Kinesis record(s) from {2}", pipe.getName(), records.size(), shardId);
            List<ObjectNode> recordNodes = buildKinesisRecordNodes(records, pipe, shardId, region);
            List<JsonNode> filtered = filterMatcher.applyFilterCriteria(
                    new ArrayList<>(recordNodes), pipe.getSourceParameters());
            if (filtered.isEmpty()) {
                return;
            }
            int failed = deliverRecords(pipe, filtered, region);
            if (failed > 0) {
                LOG.warnv("Pipe {0}: {1} Kinesis record(s) dropped — delivery and DLQ both failed",
                        pipe.getName(), failed);
            }
        } catch (AwsException e) {
            if ("ExpiredIteratorException".equals(e.getErrorCode())) {
                progress.iterators().remove(shardId);
            }
            throw e;
        }
    }

    /**
     * Where a Kinesis source starts reading: {@code KinesisStreamParameters.StartingPosition}, and for
     * {@code AT_TIMESTAMP} its {@code StartingPositionTimestamp}, which the wire carries as epoch seconds.
     * No position, and an {@code AT_TIMESTAMP} without a numeric timestamp, read from the oldest record.
     */
    private record KinesisStart(String type, Long timestampMillis) {
        static final KinesisStart TRIM_HORIZON = new KinesisStart("TRIM_HORIZON", null);

        static KinesisStart of(JsonNode sourceParameters) {
            if (sourceParameters == null) {
                return TRIM_HORIZON;
            }
            JsonNode params = sourceParameters.path("KinesisStreamParameters");
            String position = JsonNodes.asText(params.path("StartingPosition"));
            if ("LATEST".equals(position)) {
                return new KinesisStart("LATEST", null);
            }
            JsonNode timestamp = params.path("StartingPositionTimestamp");
            if ("AT_TIMESTAMP".equals(position) && timestamp.isNumber()) {
                return new KinesisStart("AT_TIMESTAMP", EpochSeconds.toMillis(timestamp.asDouble()));
            }
            return TRIM_HORIZON;
        }
    }

    /**
     * Opens an iterator at {@code start}. Floci reads the shards in turn and delivers one
     * batch at a time from each, so a pipe's {@code ParallelizationFactor} is persisted and returned on the
     * wire but not enforced here: see docs/services/pipes.md.
     */
    private String initKinesisIterator(String streamName, String shardId, String region, String accountId,
                                       KinesisStart start) {
        try {
            return (accountId != null)
                    ? kinesisService.getShardIteratorForAccount(
                            accountId, streamName, shardId, start.type(), null, start.timestampMillis(), region)
                    : kinesisService.getShardIterator(
                            streamName, shardId, start.type(), null, start.timestampMillis(), region);
        } catch (Exception e) {
            LOG.warnv("Failed to get Kinesis shard iterator for {0} of {1}: {2}", shardId, streamName, e.getMessage());
            return null;
        }
    }

    /**
     * Reads every readable shard once. A LATEST pipe is pinned after each shard's newest record on
     * its first poll, so only later writes are delivered.
     */
    void pollDynamoDbStreams(Pipe pipe, String region) {
        DynamoDbStreamReader.Stream stream = DynamoDbStreamReader.Stream.of(pipe.getSource());
        JsonNode sp = pipe.getSourceParameters();
        boolean latest = sp != null
                && "LATEST".equals(JsonNodes.asText(sp.path("DynamoDBStreamParameters").path("StartingPosition")));
        // A delete stops polling before it forgets, so a poll it raced finds no timer for its pipe's lifetime and
        // cannot start progress again, nor touch a pipe recreated under the same ARN.
        DynamoDbProgress progress = dynamoDbProgress.computeIfAbsent(pipeKey(pipe), key -> timerIds.containsKey(key)
                ? new DynamoDbProgress(latest
                        ? new ConcurrentHashMap<>(streamReader.newestSequenceNumbers(stream))
                        : new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet(), new ConcurrentHashMap<>())
                : null);
        if (progress == null) {
            return;
        }
        // ponytail: a shard whose read throws ends the tick for the shards after it; the next tick
        // starts over from committed progress, so it only delays them.
        List<DynamoDbStreamReader.Shard> shards = streamReader.shards(stream);
        // A shard the stream no longer lists took its failing batch with it.
        Set<String> listed = new HashSet<>();
        shards.forEach(shard -> listed.add(shard.shardId()));
        progress.retries().keySet().removeIf(key -> !listed.contains(key.shardId()));
        for (DynamoDbStreamReader.Shard shard : DynamoDbStreamReader.readable(shards, progress.finished())) {
            pollDynamoDbShard(pipe, region, stream, shard.shardId(), progress);
        }
    }

    /**
     * The newest sequence disposed of by shard, the shards read to their end, and the failing batches
     * waiting for a retry, by {@link RetryKey}. A delete drops it whole, so a poll that raced the
     * delete writes only to a progress no pipe reads.
     */
    private record DynamoDbProgress(Map<String, String> committed, Set<String> finished,
                                    Map<RetryKey, StreamRetry> retries) {}

    /**
     * Reads one batch after the shard's committed sequence and commits it only once the batch is
     * filtered out, delivered, sent to the DLQ or discarded, so an undisposed batch is read again next
     * poll. A failing batch is read again with the records it first had, so later records wait behind
     * it rather than join it, and not before its backoff ends. Records past {@code MaximumRecordAgeInSeconds}
     * at the head of the batch are sent to the DLQ, or discarded, undelivered, and the rest of the batch
     * follows on the next poll. As on AWS, a record's age is checked when the batch is read and when its
     * retry is due, not while it waits. Records past the stream's 24 hours at the head of the batch are skipped
     * as a trimmed head is, on the first read or a retry, whether or not the stream's retention is on, as AWS no
     * longer has them.
     */
    private void pollDynamoDbShard(Pipe pipe, String region, DynamoDbStreamReader.Stream stream, String shardId,
                                   DynamoDbProgress progress) {
        Map<String, String> committed = progress.committed();
        String sequence = committed.get(shardId);
        RetryKey retryKey = new RetryKey(shardId, sequence);
        StreamRetry retry = progress.retries().get(retryKey);
        if (retry != null && clockMs.getAsLong() < retry.notBefore()) {
            return;
        }
        int limit = retry == null ? getBatchSize(pipe, "DynamoDBStreamParameters") : retry.recordCount();
        DynamoDbStreamReader.RecordsPage page;
        try {
            page = streamReader.readAfter(stream, shardId, sequence, limit);
        } catch (AwsException e) {
            if (!"TrimmedDataAccessException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.warnv("Pipe {0}: DynamoDB Stream checkpoint {1} on {2} was trimmed, restarting at the trim "
                    + "horizon; records between were dropped from the stream", pipe.getName(), sequence, shardId);
            committed.remove(shardId);
            progress.retries().keySet().removeIf(key -> key.shardId().equals(shardId));
            if (retry != null) {
                // The failing batch may still be at the trim horizon; the head check of the next read keeps its
                // retries if so, and drops them if it was trimmed too.
                progress.retries().put(new RetryKey(shardId, null), retry);
            }
            return;
        }
        List<DynamoDbStreamReader.Record> records = page.records();
        if (records.isEmpty()) {
            progress.retries().remove(retryKey);
            if (page.closed()) {
                progress.finished().add(shardId);
            }
            return;
        }
        if (retry != null && !records.getFirst().sequenceNumber().equals(retry.first())) {
            // The failing batch's head left the stream (trimmed by retention or by the stream's record cap),
            // so its retries belong to records that are gone; the next poll reads a new batch.
            LOG.warnv("Pipe {0}: the failing DynamoDB Stream batch from {1} on {2} left the stream before it was "
                    + "delivered; its records were dropped from the stream", pipe.getName(), retry.first(), shardId);
            progress.retries().remove(retryKey);
            return;
        }
        Instant now = Instant.ofEpochMilli(clockMs.getAsLong());
        int gone = DynamoDbStreamService.leadingRecordsWritten(
                records.stream().map(DynamoDbStreamReader.Record::awsRecord).toList(),
                created -> DynamoDbStreamService.pastRetention(created, now));
        if (gone > 0) {
            // On AWS a record past the stream's 24 hours has left it. Floci's stream still holds it while its retention
            // is off, so the pipe skips it as a trimmed head, and the next poll reads a new batch with fresh retries.
            LOG.warnv("Pipe {0}: {1} DynamoDB Stream record(s) from {2} on {3} are older than the 24 hours a stream "
                    + "keeps a record; they were skipped undelivered", pipe.getName(), gone,
                    records.getFirst().sequenceNumber(), shardId);
            progress.retries().remove(retryKey);
            committed.put(shardId, records.get(gone - 1).sequenceNumber());
            return;
        }
        if (retry != null) {
            LOG.debugv("Pipe {0}: retrying {1} DynamoDB Stream record(s) of a failing batch",
                    pipe.getName(), records.size());
        } else {
            LOG.infov("Pipe {0}: received {1} DynamoDB Stream record(s)", pipe.getName(), records.size());
        }
        List<JsonNode> recordNodes = new ArrayList<>(records.size());
        for (DynamoDbStreamReader.Record record : records) {
            ObjectNode node = DynamoDbTtlIdentity.toEventRecord(record.awsRecord());
            node.put("eventSourceARN", pipe.getSource());
            recordNodes.add(node);
        }
        List<JsonNode> filtered = filterMatcher.applyFilterCriteria(recordNodes, pipe.getSourceParameters());
        String disposedThrough = records.getLast().sequenceNumber();
        if (!filtered.isEmpty()) {
            JsonNode params = dynamoDbStreamParameters(pipe);
            int expired = expiredRecords(params, filtered, clockMs.getAsLong());
            if (expired > 0) {
                LOG.warnv("Pipe {0}: {1} DynamoDB Stream record(s) on {2} older than MaximumRecordAgeInSeconds, "
                        + "not delivered", pipe.getName(), expired, shardId);
                deadLetter(pipe, filtered.subList(0, expired), region, shardId, RECORD_AGE_EXCEEDED);
                if (expired < filtered.size()) {
                    disposedThrough = sequenceOf(filtered.get(expired - 1));
                    if (retry != null) {
                        carryRetryPast(progress.retries(), retryKey, retry, records, shardId, disposedThrough);
                    }
                    committed.put(shardId, disposedThrough);
                    return;
                }
            } else if (!disposeDynamoDbBatch(pipe, params, filtered, region, shardId,
                    retry == null ? 0 : retry.retries())) {
                int retries = retry == null ? 1 : retry.retries() + 1;
                progress.retries().put(retryKey, new StreamRetry(retries, clockMs.getAsLong() + retryBackoffMs(retries),
                        records.size(), records.getFirst().sequenceNumber()));
                return;
            }
        }
        progress.retries().remove(retryKey);
        committed.put(shardId, disposedThrough);
    }

    /**
     * Delivers a stream batch under the source's retry policy and returns whether it is disposed of:
     * delivered, sent to the dead-letter queue, or discarded. A failed batch is read again once its
     * backoff ends, and after {@code MaximumRetryAttempts} retries it goes to the dead-letter queue, or is
     * discarded when the pipe has none. Unset or {@code -1}, the limit never runs out, as on AWS. Every
     * failure counts, a throttled Lambda function too, as AWS counts it.
     */
    private boolean disposeDynamoDbBatch(Pipe pipe, JsonNode params, List<JsonNode> filtered, String region,
                                         String shardId, int retries) {
        if (tryDeliverStreamBatch(pipe, filtered, region)) {
            return true;
        }
        if (retriesSpent(params, retries)) {
            LOG.warnv("Pipe {0}: DynamoDB Stream batch on {1} failed after {2} retries, MaximumRetryAttempts "
                    + "reached", pipe.getName(), shardId, retries);
            deadLetter(pipe, filtered, region, shardId, RETRY_ATTEMPTS_EXHAUSTED);
            return true;
        }
        LOG.warnv("Pipe {0}: DynamoDB Stream batch on {1} was not delivered, retry {2} after its backoff",
                pipe.getName(), shardId, retries + 1);
        return false;
    }

    private JsonNode dynamoDbStreamParameters(Pipe pipe) {
        JsonNode sourceParameters = pipe.getSourceParameters();
        return sourceParameters == null
                ? objectMapper.createObjectNode()
                : sourceParameters.path("DynamoDBStreamParameters");
    }

    /**
     * Moves a failing batch's retry state past its expired head records to the checkpoint after them, so the
     * younger records keep their retries and their backoff.
     */
    private static void carryRetryPast(Map<RetryKey, StreamRetry> retryStates, RetryKey key, StreamRetry retry,
                                       List<DynamoDbStreamReader.Record> read, String shardId, String checkpoint) {
        int next = 0;
        while (!read.get(next).sequenceNumber().equals(checkpoint)) {
            next++;
        }
        next++;
        retryStates.remove(key);
        retryStates.put(new RetryKey(shardId, checkpoint), new StreamRetry(retry.retries(), retry.notBefore(),
                read.size() - next, read.get(next).sequenceNumber()));
    }

    private static String sequenceOf(JsonNode record) {
        return JsonNodes.asText(record.path("dynamodb").path("SequenceNumber"));
    }

    /**
     * The retries a failing stream batch has had, the time before which it is not tried again, and how many
     * records it was read with and the first of them.
     */
    private record StreamRetry(int retries, long notBefore, int recordCount, String first) {}

    /**
     * A failing stream batch is known by its shard and the checkpoint it is read after, {@code null} for the
     * trim horizon.
     */
    private record RetryKey(String shardId, String checkpoint) {}

    /**
     * The wait before retry {@code retries} of a failing stream batch: 300 ms, doubled per retry, up to a
     * minute, as observed on AWS (which adds jitter). The poller ticks every second, so the first retries
     * come on the next ticks.
     */
    static long retryBackoffMs(int retries) {
        int doublings = Math.min(Math.max(retries - 1, 0), 16);
        return Math.min(FIRST_RETRY_BACKOFF_MS << doublings, MAX_RETRY_BACKOFF_MS);
    }

    /** Whether a batch that failed after {@code retries} retries has no retry left under {@code MaximumRetryAttempts}. */
    private static boolean retriesSpent(JsonNode streamParameters, int retries) {
        int maximum = JsonNodes.asInt(streamParameters.path("MaximumRetryAttempts"), -1);
        return StreamBatchFailures.retryAttemptsExhausted(maximum, retries + 1);
    }

    /**
     * How many records at the head of the batch were written {@code MaximumRecordAgeInSeconds} ago or more.
     */
    private static int expiredRecords(JsonNode streamParameters, List<JsonNode> records, long nowMillis) {
        int maximum = JsonNodes.asInt(streamParameters.path("MaximumRecordAgeInSeconds"), -1);
        return DynamoDbStreamService.leadingRecordsWritten(records,
                created -> StreamBatchFailures.maximumRecordAgeExceeded(maximum, created * 1_000L, nowMillis));
    }

    /**
     * Delivers the batch once, without the dead-letter queue, and returns whether the target took all of
     * it. A Lambda function or an enrichment gets the batch in one call; any other target gets each record
     * in its own request, all of them even after one fails, and a retry sends the whole batch again, so a
     * record the target took is delivered again, as AWS does.
     */
    private boolean tryDeliverStreamBatch(Pipe pipe, List<JsonNode> records, String region) {
        try {
            if (hasEnrichment(pipe)) {
                enrichAndDeliver(pipe, bareArray(records), region);
                return true;
            }
            if (isLambdaTarget(pipe)) {
                targetInvoker.invoke(pipe, wrapRecords(records), region);
                return true;
            }
        } catch (Exception e) {
            LOG.warnv("Pipe {0}: delivery failed: {1} ({2})",
                    pipe.getName(), e.getMessage(), e.getClass().getSimpleName());
            return false;
        }
        boolean delivered = true;
        for (JsonNode record : records) {
            try {
                targetInvoker.invoke(pipe, record.toString(), region);
            } catch (Exception e) {
                LOG.warnv("Pipe {0}: delivery failed: {1} ({2})",
                        pipe.getName(), e.getMessage(), e.getClass().getSimpleName());
                delivered = false;
            }
        }
        return delivered;
    }

    /**
     * Sends the dead-letter message of discarded stream records: not the records, but where they are in
     * the stream, in the shape AWS sends. Without a queue, or when it refuses the message, the records are
     * dropped, as AWS drops them and moves on.
     */
    private void deadLetter(Pipe pipe, List<JsonNode> records, String region, String shardId, String condition) {
        String first = sequenceOf(records.getFirst());
        String last = sequenceOf(records.getLast());
        String dlqArn = getDlqArn(pipe);
        if (dlqArn == null) {
            LOG.warnv("Pipe {0}: no dead-letter queue, DynamoDB Stream record(s) {1} to {2} on {3} dropped",
                    pipe.getName(), first, last, shardId);
            return;
        }
        ObjectNode message = objectMapper.createObjectNode();
        message.putObject("context")
                .put("partnerResourceArn", pipe.getArn())
                .put("condition", condition);
        message.put("version", "1.0");
        message.put("timestamp", DEAD_LETTER_TIMESTAMP.format(Instant.ofEpochMilli(clockMs.getAsLong())));
        message.putObject("DDBStreamBatchInfo")
                .put("shardId", shardId)
                .put("startSequenceNumber", first)
                .put("endSequenceNumber", last)
                .put("approximateArrivalOfFirstRecord", arrivalOf(records.getFirst()))
                .put("approximateArrivalOfLastRecord", arrivalOf(records.getLast()))
                .put("batchSize", records.size())
                .put("streamArn", pipe.getSource());
        if (!sendToDeadLetterQueue(pipe, message.toString(), region)) {
            LOG.warnv("Pipe {0}: DLQ {1} refused DynamoDB Stream record(s) {2} to {3} on {4}, dropped",
                    pipe.getName(), dlqArn, first, last, shardId);
        }
    }

    private static String arrivalOf(JsonNode record) {
        long created = JsonNodes.asLong(record.path("dynamodb").path("ApproximateCreationDateTime"), 0L);
        return DEAD_LETTER_ARRIVAL.format(Instant.ofEpochSecond(created));
    }

    void pollKafka(Pipe pipe, String region) {
        List<KafkaRecordDto> records = kafkaConsumerManager.poll(pipe);
        if (records.isEmpty()) {
            return;
        }

        LOG.infov("Pipe {0}: received {1} Kafka record(s)", pipe.getName(), records.size());
        int batchSize = kafkaConsumerManager.resolveBatchSize(pipe, DEFAULT_BATCH_SIZE);
        Set<KafkaTopicPartition> blockedPartitions = new HashSet<>();
        for (List<KafkaRecordDto> batch : partition(records, batchSize)) {
            deliverKafkaBatch(pipe, region, batch, blockedPartitions);
        }
    }

    /**
     * A REST Proxy poll can return more records than one Pipe {@code BatchSize} worth (unlike the
     * native consumer, it has no per-call record cap), so one poll cycle may deliver several
     * batches in sequence. {@code blockedPartitions} is shared across that whole sequence: once a
     * partition fails delivery in one batch, its records in every later batch this cycle are left
     * uncommitted too, so a later batch's success can never commit past an earlier record that is
     * still awaiting redelivery.
     */
    private void deliverKafkaBatch(Pipe pipe, String region, List<KafkaRecordDto> batch,
                                    Set<KafkaTopicPartition> blockedPartitions) {
        List<KafkaRecordDto> deliverable = batch.stream()
                .filter(record -> !blockedPartitions.contains(new KafkaTopicPartition(record.topic(), record.partition())))
                .toList();
        if (deliverable.isEmpty()) {
            return;
        }

        List<ObjectNode> deliveryNodes = buildKafkaRecordNodes(deliverable, pipe);
        List<ObjectNode> filterNodes = buildKafkaFilterNodes(deliveryNodes, deliverable);
        List<JsonNode> filtered = filterMatcher.applyFilterCriteria(new ArrayList<>(filterNodes), pipe.getSourceParameters());
        if (filtered.isEmpty()) {
            commitWholeBatch(pipe, deliverable);
            return;
        }

        Map<String, JsonNode> deliveryRecordsByIdentity = new HashMap<>();
        for (JsonNode record : deliveryNodes) {
            deliveryRecordsByIdentity.put(kafkaRecordIdentity(record), record);
        }

        List<JsonNode> deliveryRecords = new ArrayList<>(filtered.size());
        for (JsonNode record : filtered) {
            JsonNode deliveryRecord = deliveryRecordsByIdentity.get(kafkaRecordIdentity(record));
            if (deliveryRecord != null) {
                deliveryRecords.add(deliveryRecord);
            }
        }
        if (deliveryRecords.isEmpty()) {
            commitWholeBatch(pipe, deliverable);
            return;
        }

        int failed = isLambdaTarget(pipe)
                ? deliverKafkaLambdaRecords(pipe, region, deliverable, deliveryRecordsByIdentity, filtered, blockedPartitions)
                : deliverKafkaRecords(pipe, region, deliverable, deliveryRecordsByIdentity, filtered, blockedPartitions);
        if (failed == 0) {
            return;
        }

        LOG.warnv("Pipe {0}: {1} Kafka record(s) not committed because delivery failed",
                pipe.getName(), failed);
    }

    private int deliverKafkaLambdaRecords(Pipe pipe,
                                          String region,
                                          List<KafkaRecordDto> batch,
                                          Map<String, JsonNode> deliveryRecordsByIdentity,
                                          List<JsonNode> filtered,
                                          Set<KafkaTopicPartition> blockedPartitions) {
        Set<String> matchedIdentities = new HashSet<>(filtered.size());
        filtered.forEach(record -> matchedIdentities.add(kafkaRecordIdentity(record)));

        Map<KafkaTopicPartition, Long> offsetsToCommit = new HashMap<>();
        Map<KafkaTopicPartition, List<KafkaRecordDto>> recordsByPartition = groupKafkaRecordsByPartition(batch);
        int failed = 0;

        for (Map.Entry<KafkaTopicPartition, List<KafkaRecordDto>> entry : recordsByPartition.entrySet()) {
            int partitionFailed = deliverKafkaLambdaPartition(pipe, region, entry.getKey(), entry.getValue(),
                    deliveryRecordsByIdentity, matchedIdentities, offsetsToCommit);
            if (partitionFailed > 0) {
                blockedPartitions.add(entry.getKey());
            }
            failed += partitionFailed;
        }

        commitOffsets(pipe, offsetsToCommit);
        return failed;
    }

    private int deliverKafkaLambdaPartition(Pipe pipe,
                                            String region,
                                            KafkaTopicPartition partition,
                                            List<KafkaRecordDto> partitionRecords,
                                            Map<String, JsonNode> deliveryRecordsByIdentity,
                                            Set<String> matchedIdentities,
                                            Map<KafkaTopicPartition, Long> offsetsToCommit) {
        List<JsonNode> pendingBatch = new ArrayList<>();
        long pendingOffset = -1L;

        for (KafkaRecordDto record : partitionRecords) {
            String identity = kafkaRecordIdentity(record);
            if (!matchedIdentities.contains(identity)) {
                if (!pendingBatch.isEmpty()) {
                    if (!invokeWithDlq(pipe, wrapRecords(pendingBatch), region)) {
                        return pendingBatch.size();
                    }
                    offsetsToCommit.put(partition, pendingOffset);
                    pendingBatch.clear();
                }
                offsetsToCommit.put(partition, record.offset() + 1);
                continue;
            }

            JsonNode deliveryRecord = deliveryRecordsByIdentity.get(identity);
            if (deliveryRecord != null) {
                pendingBatch.add(deliveryRecord);
                pendingOffset = record.offset() + 1;
            }
        }

        if (!pendingBatch.isEmpty()) {
            if (!invokeWithDlq(pipe, wrapRecords(pendingBatch), region)) {
                return pendingBatch.size();
            }
            offsetsToCommit.put(partition, pendingOffset);
        }
        return 0;
    }

    private int deliverKafkaRecords(Pipe pipe,
                                    String region,
                                    List<KafkaRecordDto> batch,
                                    Map<String, JsonNode> deliveryRecordsByIdentity,
                                    List<JsonNode> filtered,
                                    Set<KafkaTopicPartition> blockedPartitions) {
        Set<String> matchedIdentities = new HashSet<>(filtered.size());
        filtered.forEach(record -> matchedIdentities.add(kafkaRecordIdentity(record)));

        Map<KafkaTopicPartition, Long> offsetsToCommit = new HashMap<>();
        int failed = 0;

        for (KafkaRecordDto record : batch) {
            KafkaTopicPartition partition = new KafkaTopicPartition(record.topic(), record.partition());
            if (blockedPartitions.contains(partition)) {
                continue;
            }

            String identity = kafkaRecordIdentity(record);
            if (!matchedIdentities.contains(identity)) {
                offsetsToCommit.put(partition, record.offset() + 1);
                continue;
            }

            JsonNode deliveryRecord = deliveryRecordsByIdentity.get(identity);
            if (deliveryRecord != null && invokeWithDlq(pipe, deliveryRecord.toString(), region)) {
                offsetsToCommit.put(partition, record.offset() + 1);
                continue;
            }

            blockedPartitions.add(partition);
            failed++;
        }

        commitOffsets(pipe, offsetsToCommit);
        return failed;
    }

    // ──────────────────────────── Invocation & DLQ ────────────────────────────

    private int deliverRecords(Pipe pipe, List<JsonNode> records, String region) {
        // Enrichment (source → filter → ENRICHMENT → target) is applied on the SQS source path (see
        // deliverEnrichedBatch) and the DynamoDB Streams one (see tryDeliverStreamBatch). Kinesis and
        // Kafka sources deliver the filtered records straight to the target, so a pipe that configures an
        // enrichment on those sources bypasses it; see docs/services/pipes.md.
        if (isLambdaTarget(pipe)) {
            return invokeWithDlq(pipe, wrapRecords(records), region) ? 0 : records.size();
        }
        int failed = 0;
        for (JsonNode record : records) {
            if (!invokeWithDlq(pipe, record.toString(), region)) {
                failed++;
            }
        }
        return failed;
    }

    private boolean invokeWithDlq(Pipe pipe, String eventJson, String region) {
        try {
            targetInvoker.invoke(pipe, eventJson, region);
            return true;
        } catch (Exception e) {
            LOG.warnv("Pipe {0}: delivery failed: {1} ({2})",
                    pipe.getName(), e.getMessage(), e.getClass().getSimpleName());
            return sendToDeadLetterQueue(pipe, eventJson, region);
        }
    }

    private static boolean hasEnrichment(Pipe pipe) {
        return pipe.getEnrichment() != null && !pipe.getEnrichment().isBlank();
    }

    /**
     * Runs the pipe enrichment once over the filtered batch and forwards its response to the target.
     * The enrichment Lambda receives the events as a bare JSON array; a null/empty enrichment response
     * skips the target (AWS behavior) while the batch still counts as delivered. A failure sends the
     * batch to the DLQ. Returns whether the batch is disposed of, so SQS can delete its messages. A
     * DynamoDB stream source goes through {@link #tryDeliverStreamBatch} instead, under its retry policy.
     */
    private boolean deliverEnrichedBatch(Pipe pipe, List<JsonNode> filtered, String region) {
        String eventsArray = bareArray(filtered);
        try {
            enrichAndDeliver(pipe, eventsArray, region);
            return true;
        } catch (Exception e) {
            LOG.warnv("Pipe {0}: enriched delivery failed: {1} ({2})",
                    pipe.getName(), e.getMessage(), e.getClass().getSimpleName());
            return sendToDeadLetterQueue(pipe, eventsArray, region);
        }
    }

    /**
     * Runs the enrichment on the batch and invokes the target with what it returned; an empty answer invokes
     * nothing. Throws when the enrichment or a target invocation fails.
     */
    private void enrichAndDeliver(Pipe pipe, String eventsArray, String region) {
        String enriched = targetInvoker.applyEnrichment(pipe, eventsArray, region);
        if (enriched != null) {
            for (String targetPayload : enrichedTargetPayloads(pipe, enriched)) {
                targetInvoker.invoke(pipe, targetPayload, region);
            }
        }
    }

    /**
     * What each target invocation takes of an enrichment's response. A target with no batch API, Lambda,
     * Step Functions or Redshift, gets the entire JSON array in one request; an event bus, queue or topic
     * gets one event per element, each rendered through the target's template apart, and an array past
     * the target's batch limit fails the batch, as AWS invokes no target with it. A response that is no
     * array is one event, raw, and only a Lambda target expects it in the batch (JSON array) shape.
     */
    private List<String> enrichedTargetPayloads(Pipe pipe, String enriched) {
        if (isLambdaTarget(pipe)) {
            return List.of(asEventArray(objectMapper, enriched));
        }
        if (isStateMachineTarget(pipe) || PipesTargetInvoker.isRedshiftTarget(pipe.getTarget())) {
            return List.of(enriched);
        }
        JsonNode response;
        try {
            response = objectMapper.readTree(enriched);
        } catch (JacksonException e) {
            LOG.debugv("Pipe enrichment response was not JSON, forwarding it as one event: {0}",
                    e.getOriginalMessage());
            return List.of(enriched);
        }
        if (!response.isArray()) {
            return List.of(enriched);
        }
        if (response.size() > ENRICHED_BATCH_LIMIT) {
            throw new AwsException("InternalException", "Pipe enrichment answered " + response.size()
                    + " events, more than the " + ENRICHED_BATCH_LIMIT + " the target takes in one batch", 500);
        }
        List<String> elements = new ArrayList<>(response.size());
        response.forEach(element -> elements.add(element.toString()));
        return elements;
    }

    private String bareArray(List<JsonNode> records) {
        ArrayNode arr = objectMapper.createArrayNode();
        records.forEach(arr::add);
        return arr.toString();
    }

    /**
     * EventBridge Pipes delivers events to a target as a batch (JSON array). An enrichment that
     * returns a single (non-array) JSON value represents one event, so it is wrapped in a
     * one-element array; an array response is already a batch and is forwarded unchanged.
     */
    static String asEventArray(ObjectMapper objectMapper, String payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            if (node.isArray()) {
                return payload;
            }
            return objectMapper.createArrayNode().add(node).toString();
        } catch (Exception e) {
            LOG.debugv("Pipe enrichment response was not JSON, wrapping as a single string event: {0}",
                    e.getMessage());
            return objectMapper.createArrayNode().add(payload).toString();
        }
    }

    private boolean sendToDeadLetterQueue(Pipe pipe, String payload, String region) {
        String dlqArn = getDlqArn(pipe);
        if (dlqArn == null) {
            return false;
        }
        try {
            // A dead-letter queue can be an SNS topic as well as an SQS queue.
            if (AwsArnUtils.isArnFor(dlqArn, "sns")) {
                targetInvoker.publishDeadLetter(dlqArn, payload, region);
            } else {
                sqsService.sendMessage(AwsArnUtils.arnToQueueUrl(dlqArn, baseUrl), payload, null, region);
            }
            LOG.infov("Pipe {0}: sent failed records to DLQ {1}", pipe.getName(), dlqArn);
            return true;
        } catch (Exception e) {
            LOG.errorv("Pipe {0}: failed to send to DLQ {1}: {2}",
                    pipe.getName(), dlqArn, e.getMessage());
            return false;
        }
    }

    private String getDlqArn(Pipe pipe) {
        JsonNode sp = pipe.getSourceParameters();
        if (sp == null) {
            return null;
        }
        for (String key : List.of("SqsQueueParameters", "KinesisStreamParameters", "DynamoDBStreamParameters")) {
            JsonNode dlq = sp.path(key).path("DeadLetterConfig").path("Arn");
            if (!dlq.isMissingNode() && dlq.isString()) {
                return JsonNodes.asText(dlq);
            }
        }
        return null;
    }

    private int getBatchSize(Pipe pipe, String sourceParamKey) {
        JsonNode sp = pipe.getSourceParameters();
        if (sp != null && sp.has(sourceParamKey)) {
            return JsonNodes.asInt(sp.path(sourceParamKey).path("BatchSize"), DEFAULT_BATCH_SIZE);
        }
        return DEFAULT_BATCH_SIZE;
    }

    private String wrapRecords(List<JsonNode> records) {
        try {
            ArrayNode recordsArray = objectMapper.createArrayNode();
            records.forEach(recordsArray::add);
            ObjectNode root = objectMapper.createObjectNode();
            root.set("Records", recordsArray);
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"Records\":[]}";
        }
    }

    // ──────────────────────────── Record Builders ────────────────────────────

    private List<ObjectNode> buildSqsRecordNodes(List<Message> messages, Pipe pipe) {
        List<ObjectNode> nodes = new ArrayList<>();
        for (Message msg : messages) {
            nodes.add(SqsEventRecordBuilder.build(objectMapper, msg, pipe.getSource(),
                    regionResolver.regionOf(pipe.getSource()), clockMs));
        }
        return nodes;
    }

    List<ObjectNode> buildKinesisRecordNodes(List<?> records, Pipe pipe, String shardId, String region) {
        List<ObjectNode> nodes = new ArrayList<>();
        for (Object record : records) {
            KinesisRecord kr = (KinesisRecord) record;
            ObjectNode eventRecord = objectMapper.createObjectNode();
            eventRecord.put("eventSource", "aws:kinesis");
            eventRecord.put("eventVersion", "1.0");
            eventRecord.put("eventID", shardId + ":" + kr.getSequenceNumber());
            eventRecord.put("eventName", "aws:kinesis:record");
            eventRecord.put("invokeIdentityArn", pipe.getRoleArn());
            eventRecord.put("awsRegion", region);
            eventRecord.put("eventSourceARN", pipe.getSource());
            eventRecord.put("kinesisSchemaVersion", "1.0");
            eventRecord.put("partitionKey", kr.getPartitionKey());
            eventRecord.put("sequenceNumber", kr.getSequenceNumber());
            eventRecord.put("approximateArrivalTimestamp",
                    kr.getApproximateArrivalTimestamp() != null
                            ? kr.getApproximateArrivalTimestamp().toEpochMilli() / 1000.0 : 0.0);
            String data = kr.getData() != null
                    ? Base64.getEncoder().encodeToString(kr.getData()) : "";
            eventRecord.put("data", data);
            nodes.add(eventRecord);
        }
        return nodes;
    }

    private List<ObjectNode> buildKafkaRecordNodes(List<KafkaRecordDto> records, Pipe pipe) {
        List<ObjectNode> nodes = new ArrayList<>();
        String eventSource = AwsArnUtils.isArnFor(pipe.getSource(), "kafka") ? "aws:kafka" : "SelfManagedKafka";
        String bootstrapServers = kafkaConsumerManager.resolveBootstrapServers(pipe);
        for (KafkaRecordDto record : records) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("eventSource", eventSource);
            if (AwsArnUtils.isArnFor(pipe.getSource(), "kafka")) {
                node.put("eventSourceArn", pipe.getSource());
            } else {
                node.put("bootstrapServers", bootstrapServers);
            }
            node.put("topic", record.topic());
            node.put("partition", record.partition());
            node.put("offset", record.offset());
            node.put("timestamp", record.timestamp());
            node.put("timestampType", record.timestampType());
            putKafkaBinaryField(node, "key", record.key());
            putKafkaBinaryField(node, "value", record.value());

            ArrayNode headersNode = node.putArray("headers");
            for (KafkaHeaderDto header : record.headers()) {
                ObjectNode headerNode = objectMapper.createObjectNode();
                byte[] headerValue = header.value();
                if (headerValue == null) {
                    headerNode.putNull(header.key());
                } else {
                    ArrayNode values = headerNode.putArray(header.key());
                    for (byte b : headerValue) {
                        values.add(b & 0xFF);
                    }
                }
                headersNode.add(headerNode);
            }
            nodes.add(node);
        }
        return nodes;
    }

    private List<ObjectNode> buildKafkaFilterNodes(List<ObjectNode> deliveryNodes, List<KafkaRecordDto> records) {
        List<ObjectNode> nodes = new ArrayList<>(deliveryNodes.size());
        for (int i = 0; i < deliveryNodes.size(); i++) {
            ObjectNode node = deliveryNodes.get(i).deepCopy();
            KafkaRecordDto record = records.get(i);
            applyDecodedKafkaField(node, "key", record.key());
            applyDecodedKafkaField(node, "value", record.value());
            nodes.add(node);
        }
        return nodes;
    }

    // ──────────────────────────── Utilities ────────────────────────────

    private static boolean isLambdaTarget(Pipe pipe) {
        return AwsArnUtils.isArnFor(pipe.getTarget(), "lambda");
    }

    private static boolean isStateMachineTarget(Pipe pipe) {
        return AwsArnUtils.isArnFor(pipe.getTarget(), "states");
    }

    private static boolean isKafkaSource(String sourceArn) {
        return sourceArn.startsWith("smk://") || AwsArnUtils.isArnFor(sourceArn, "kafka");
    }

    private static String base64(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private static String kafkaRecordIdentity(JsonNode record) {
        return JsonNodes.asText(record.path("topic")) + ":"
                + JsonNodes.asText(record.path("partition")) + ":"
                + JsonNodes.asText(record.path("offset"));
    }

    private static String kafkaRecordIdentity(KafkaRecordDto record) {
        return record.topic() + ":" + record.partition() + ":" + record.offset();
    }

    private void applyDecodedKafkaField(ObjectNode node, String fieldName, byte[] value) {
        if (value == null) {
            node.putNull(fieldName);
            return;
        }
        String decoded = new String(value, StandardCharsets.UTF_8);
        try {
            JsonNode parsed = objectMapper.readTree(decoded);
            node.set(fieldName, parsed);
        } catch (JacksonException e) {
            LOG.debugv("Kafka {0} is not valid JSON: {1}", fieldName, e.getOriginalMessage());
            node.put(fieldName, decoded);
        }
    }

    private void putKafkaBinaryField(ObjectNode node, String fieldName, byte[] value) {
        if (value == null) {
            node.putNull(fieldName);
            return;
        }
        node.put(fieldName, base64(value));
    }

    private Map<KafkaTopicPartition, List<KafkaRecordDto>> groupKafkaRecordsByPartition(List<KafkaRecordDto> records) {
        Map<KafkaTopicPartition, List<KafkaRecordDto>> recordsByPartition = new HashMap<>();
        for (KafkaRecordDto record : records) {
            KafkaTopicPartition partition = new KafkaTopicPartition(record.topic(), record.partition());
            recordsByPartition.computeIfAbsent(partition, ignored -> new ArrayList<>()).add(record);
        }
        return recordsByPartition;
    }

    /**
     * Commits past every record in {@code batch}, for when none of them are being delivered (no
     * filter match). The REST Proxy has no "commit everything consumed" shortcut (unlike the
     * native consumer's no-args {@code commitSync()}), so this computes the equivalent explicitly:
     * the highest offset seen per partition, plus one.
     */
    private void commitWholeBatch(Pipe pipe, List<KafkaRecordDto> batch) {
        Map<KafkaTopicPartition, Long> offsetsToCommit = new HashMap<>();
        for (KafkaRecordDto record : batch) {
            KafkaTopicPartition partition = new KafkaTopicPartition(record.topic(), record.partition());
            offsetsToCommit.merge(partition, record.offset() + 1, Math::max);
        }
        commitOffsets(pipe, offsetsToCommit);
    }

    private void commitOffsets(Pipe pipe, Map<KafkaTopicPartition, Long> offsetsToCommit) {
        if (offsetsToCommit.isEmpty()) {
            return;
        }
        List<KafkaOffsetDto> offsets = new ArrayList<>(offsetsToCommit.size());
        offsetsToCommit.forEach((partition, offset) ->
                offsets.add(new KafkaOffsetDto(partition.topic(), partition.partition(), offset)));
        kafkaConsumerManager.commit(pipe, offsets);
    }

    private static <T> List<List<T>> partition(List<T> list, int size) {
        int step = Math.max(1, size);
        List<List<T>> partitions = new ArrayList<>();
        for (int i = 0; i < list.size(); i += step) {
            partitions.add(list.subList(i, Math.min(i + step, list.size())));
        }
        return partitions;
    }

    /** Keys polling state by pipe lifetime, so a pipe recreated under the same ARN starts afresh. */
    private static String pipeKey(Pipe pipe) {
        return pipe.getArn() + "@" + pipe.getCreationTime();
    }

    /**
     * The stream a Kinesis source names: the segment after {@code stream/}, so a stream-consumer ARN
     * ({@code stream/S/consumer/C:123}) still names stream {@code S}.
     */
    static String kinesisStreamName(String source) {
        String resource = AwsArnUtils.resourceIfArnFor(source, "kinesis").orElse(source);
        String name = resource.startsWith("stream/") ? resource.substring("stream/".length()) : resource;
        int slash = name.indexOf('/');
        return slash >= 0 ? name.substring(0, slash) : name;
    }
}
