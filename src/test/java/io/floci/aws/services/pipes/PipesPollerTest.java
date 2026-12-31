package io.floci.aws.services.pipes;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.kafka.KafkaHeaderDto;
import io.floci.aws.core.common.kafka.KafkaOffsetDto;
import io.floci.aws.core.common.kafka.KafkaRecordDto;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisRecord;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PipesPollerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STREAM_ARN =
            "arn:aws:dynamodb:us-east-1:000000000000:table/orders/stream/2026-09-01T00:00:00.000";
    private static final String SHARD_ID = "shardId-0000000001-00000000001";
    private static final String OTHER_SHARD_ID = "shardId-0000000001-00000000002";
    private static final String DLQ_ARN = "arn:aws:sqs:us-east-1:000000000000:pipe-dlq";
    private static final String BUS_ARN = "arn:aws:events:us-east-1:000000000000:event-bus/orders-bus";
    private static final String ENRICHMENT_ARN = "arn:aws:lambda:us-east-1:000000000000:function:enrich";
    /** How long a DynamoDB stream keeps a record on AWS. */
    private static final long STREAM_RETENTION_SECONDS = Duration.ofHours(24).toSeconds();

    @Mock private Vertx vertx;
    @Mock private SqsService sqsService;
    @Mock private KinesisService kinesisService;
    @Mock private PipesKafkaConsumerManager kafkaConsumerManager;
    @Mock private PipesTargetInvoker targetInvoker;
    @Mock private EmulatorConfig config;

    private FakeStreamReader streams;
    private PipesPoller poller;
    private final AtomicLong clock = new AtomicLong(1_796_000_000_000L);

    @BeforeEach
    void setUp() {
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        lenient().when(kafkaConsumerManager.resolveBatchSize(any(), anyInt())).thenReturn(10);
        streams = new FakeStreamReader();
        poller = pollerOver(streams);
        poller.setClockForTest(clock::get);
    }

    private PipesPoller pollerOver(DynamoDbStreamReader streamReader) {
        return pollerOver(streamReader, new RegionResolver("us-east-1", "000000000000"));
    }

    private PipesPoller pollerOver(DynamoDbStreamReader streamReader, RegionResolver regionResolver) {
        return new PipesPoller(vertx, sqsService, kinesisService, streamReader,
                kafkaConsumerManager, targetInvoker, new PipesFilterMatcher(MAPPER), MAPPER, config, regionResolver);
    }

    /**
     * Serves one open shard from memory the way the native engine does. A cursor is the sequence to
     * read after, or empty for the trim horizon, and a sequence older than the oldest retained record
     * is trimmed.
     */
    static class FakeStreamReader implements DynamoDbStreamReader {

        final List<Record> shard = new CopyOnWriteArrayList<>();
        /** A second shard, listed while {@link #listOtherShard} is set. */
        final List<Record> otherShard = new CopyOnWriteArrayList<>();
        volatile boolean listOtherShard;

        @Override
        public ShardsPage describeStream(Stream stream, String exclusiveStartShardId, Integer limit) {
            return new ShardsPage(stream, listOtherShard
                    ? List.of(new Shard(SHARD_ID, null, null, null), new Shard(OTHER_SHARD_ID, null, null, null))
                    : List.of(new Shard(SHARD_ID, null, null, null)), null);
        }

        @Override
        public Cursor getShardIterator(Stream stream, String shardId, Position position, String sequenceNumber) {
            return new Cursor(stream, shardId, position == Position.TRIM_HORIZON ? "" : sequenceNumber);
        }

        @Override
        public RecordsPage getRecords(Cursor cursor, int limit) {
            String after = cursor.token();
            List<Record> shard = OTHER_SHARD_ID.equals(cursor.shardId()) ? otherShard : this.shard;
            if (!after.isEmpty() && !shard.isEmpty() && after.compareTo(shard.get(0).sequenceNumber()) < 0) {
                throw new AwsException("TrimmedDataAccessException",
                        "The requested sequence number has been trimmed", 400);
            }
            List<Record> page = shard.stream()
                    .filter(record -> record.sequenceNumber().compareTo(after) > 0)
                    .limit(limit)
                    .toList();
            return new RecordsPage(page, page.isEmpty() ? cursor
                    : new Cursor(cursor.stream(), cursor.shardId(), page.get(page.size() - 1).sequenceNumber()));
        }

        @Override
        public CheckpointLifetime checkpointLifetime() {
            return CheckpointLifetime.PROCESS;
        }
    }

    @Test
    void stoppingOnePipePreservesTheOtherTimerUntilReset() throws Exception {
        Pipe stream = dynamoDbPipe("{}");
        Pipe kafka = selfManagedKafkaPipe();
        long streamTimer = 11L;
        long kafkaTimer = 22L;
        long restartedStreamTimer = 33L;
        when(vertx.setPeriodic(eq(PipesPoller.POLL_INTERVAL_MS), any()))
                .thenReturn(streamTimer, kafkaTimer, restartedStreamTimer);
        poller.startPolling(stream);
        poller.startPolling(kafka);

        poller.stopPolling(stream);
        verify(vertx).cancelTimer(streamTimer);
        verify(vertx, never()).cancelTimer(kafkaTimer);
        assertFalse(poller.isPolling(stream));
        assertTrue(poller.isPolling(kafka));

        poller.startPolling(stream);
        poller.clear();
        verify(vertx).cancelTimer(kafkaTimer);
        verify(vertx).cancelTimer(restartedStreamTimer);
        verify(vertx).cancelTimer(streamTimer);
        assertFalse(poller.isPolling(stream));
        assertFalse(poller.isPolling(kafka));
    }

    @Test
    void aSourceWithoutAnArnRegionPollsInTheDeploymentDefaultRegion() throws Exception {
        PipesPoller chinaPoller = pollerOver(streams, new RegionResolver("cn-north-1", "000000000000"));
        Pipe pipe = selfManagedKafkaPipe();
        pipe.setDesiredState(DesiredState.RUNNING);
        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(kafkaRecord("orders", 0, 42L,
                "customer-123".getBytes(StandardCharsets.UTF_8),
                "{\"status\":\"active\"}".getBytes(StandardCharsets.UTF_8))));
        chinaPoller.startPolling(pipe);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Handler<Long>> tick = ArgumentCaptor.forClass(Handler.class);
        verify(vertx).setPeriodic(eq(1000L), tick.capture());

        tick.getValue().handle(1L);

        verify(targetInvoker, timeout(5000)).invoke(eq(pipe), anyString(), eq("cn-north-1"));
    }

    @Test
    void asEventArrayWrapsSingleObjectInBatchArray() throws Exception {
        // Pipes delivers events to a target as a batch array; a single-object enrichment response
        // must become a one-element array so a target like "InputPath": "$.[0]" can unwrap it.
        String wrapped = PipesPoller.asEventArray(MAPPER, "{\"systemId\":\"S1\",\"solutions\":[1]}");
        JsonNode node = MAPPER.readTree(wrapped);
        assertTrue(node.isArray());
        assertEquals(1, node.size());
        assertEquals("S1", node.get(0).path("systemId").asString());
    }

    @Test
    void asEventArrayLeavesArrayResponseUnchanged() throws Exception {
        String out = PipesPoller.asEventArray(MAPPER, "[{\"a\":1},{\"a\":2}]");
        JsonNode node = MAPPER.readTree(out);
        assertTrue(node.isArray());
        assertEquals(2, node.size());
        assertEquals(2, node.get(1).path("a").asInt());
    }

    @Test
    void asEventArrayWrapsNonJsonAsSingleStringEvent() throws Exception {
        String out = PipesPoller.asEventArray(MAPPER, "not-json");
        JsonNode node = MAPPER.readTree(out);
        assertTrue(node.isArray());
        assertEquals(1, node.size());
        assertEquals("not-json", node.get(0).asString());
    }

    @Test
    void sqsPollingKeepsConfiguredLargeBatchesWithinTheReceiveLimit() throws Exception {
        Pipe pipe = new Pipe();
        pipe.setName("large-sqs-batch");
        pipe.setSource("arn:aws:sqs:us-east-1:000000000000:src-queue");
        pipe.setSourceParameters(MAPPER.readTree("{\"SqsQueueParameters\":{\"BatchSize\":25}}"));
        when(sqsService.receiveMessage(anyString(), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of());
        poller.pollSqs(pipe, "us-east-1");
        verify(sqsService).receiveMessage(anyString(), eq(10), anyInt(), anyInt(), eq("us-east-1"));
    }

    @Test
    void sqsDeliveryIncludesFifoSystemAttributes() throws Exception {
        Message message = new Message("fifo-body");
        message.setSequenceNumber(27);
        message.setMessageGroupId("orders");
        message.setMessageDeduplicationId("order-42");
        message.setDeadLetterQueueSourceArn("arn:aws:sqs:us-east-1:000000000000:orders.fifo");

        JsonNode record = deliveredSqsRecord(message);

        assertEquals("27", record.at("/attributes/SequenceNumber").asString());
        assertEquals("orders", record.at("/attributes/MessageGroupId").asString());
        assertEquals("order-42", record.at("/attributes/MessageDeduplicationId").asString());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:orders.fifo",
                record.at("/attributes/DeadLetterQueueSourceArn").asString());
        assertEquals("fifo-body", record.path("body").asString());
        assertEquals("aws:sqs", record.path("eventSource").asString());
        assertEquals("us-east-1", record.path("awsRegion").asString());
    }

    @Test
    void sqsDeliveryOmitsAbsentFifoSystemAttributes() throws Exception {
        JsonNode record = deliveredSqsRecord(new Message("standard-body"));

        assertFalse(record.path("attributes").has("SequenceNumber"));
        assertFalse(record.path("attributes").has("MessageGroupId"));
        assertFalse(record.path("attributes").has("MessageDeduplicationId"));
        assertFalse(record.path("attributes").has("DeadLetterQueueSourceArn"));
    }

    @Test
    void missingSqsReceiveTimestampUsesThePollerClockWithoutMutatingTheMessage() throws Exception {
        AtomicLong clock = new AtomicLong(1000);
        poller.setClockForTest(clock::get);
        Message message = new Message("body");
        message.setFirstReceiveTimestamp(null);
        Pipe pipe = sqsDeliveryPipe(message);

        poller.pollSqs(pipe, "us-east-1");
        clock.addAndGet(10);
        poller.pollSqs(pipe, "us-east-1");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker, times(2)).invoke(eq(pipe), payload.capture(), eq("us-east-1"));
        assertEquals("1000", MAPPER.readTree(payload.getAllValues().get(0))
                .at("/Records/0/attributes/ApproximateFirstReceiveTimestamp").asString());
        assertEquals("1010", MAPPER.readTree(payload.getAllValues().get(1))
                .at("/Records/0/attributes/ApproximateFirstReceiveTimestamp").asString());
        assertNull(message.getFirstReceiveTimestamp());
    }

    @Test
    void storedSqsReceiveTimestampDoesNotReadTheFallbackClock() throws Exception {
        poller.setClockForTest(() -> {
            throw new AssertionError("A stored timestamp must not read the fallback clock");
        });
        Message message = new Message("body");
        message.setFirstReceiveTimestamp(Instant.ofEpochMilli(7));

        JsonNode record = deliveredSqsRecord(message);

        assertEquals("7", record.at("/attributes/ApproximateFirstReceiveTimestamp").asString());
        assertEquals(Instant.ofEpochMilli(7), message.getFirstReceiveTimestamp());
    }

    @Test
    void pollSqs_aRecordTheTargetRefusesGoesToADeadLetterTopic() throws Exception {
        String topic = "arn:aws:sns:us-east-1:000000000000:pipe-dlq-topic";
        Message message = new Message("{\"n\":1}");
        message.setMessageId("m1");
        message.setReceiptHandle("rh1");
        Pipe pipe = sqsDeliveryPipe(message);
        pipe.setSourceParameters(MAPPER.readTree("{\"SqsQueueParameters\":{\"DeadLetterConfig\":{\"Arn\":\"" + topic + "\"}}}"));
        doThrow(new RuntimeException("target gone")).when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.pollSqs(pipe, "us-east-1");

        verify(targetInvoker).publishDeadLetter(eq(topic), contains("\"messageId\":\"m1\""), eq("us-east-1"));
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        verify(sqsService).deleteMessage(anyString(), eq("rh1"), eq("us-east-1"));
    }

    private Pipe sqsDeliveryPipe(Message message) {
        Pipe pipe = new Pipe();
        pipe.setName("sqs-record");
        pipe.setSource("arn:aws:sqs:us-east-1:000000000000:orders.fifo");
        pipe.setTarget("arn:aws:lambda:us-east-1:000000000000:function:target");
        when(sqsService.receiveMessage(anyString(), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(message));
        return pipe;
    }

    private JsonNode deliveredSqsRecord(Message message) throws Exception {
        Pipe pipe = sqsDeliveryPipe(message);
        poller.pollSqs(pipe, "us-east-1");
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payload.capture(), eq("us-east-1"));
        return MAPPER.readTree(payload.getValue()).path("Records").get(0);
    }

    @Test
    void pollSqs_enrichmentToNonLambdaTargetForwardsRawResponse() throws Exception {
        // A non-Lambda target (here Step Functions) must receive the raw enrichment response, not a
        // one-element batch array — array-wrapping would start the execution with [{...}] instead of {...}.
        Pipe pipe = new Pipe();
        pipe.setName("enrich-sfn");
        pipe.setSource("arn:aws:sqs:us-east-1:000000000000:src-queue");
        pipe.setEnrichment("arn:aws:lambda:us-east-1:000000000000:function:enrich");
        pipe.setTarget("arn:aws:states:us-east-1:000000000000:stateMachine:tgt");

        Message msg = new Message("{\"orderId\":\"o1\"}");
        msg.setMessageId("m1");
        msg.setReceiptHandle("rh1");
        when(sqsService.receiveMessage(anyString(), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenReturn("{\"systemId\":\"S1\"}");

        poller.pollSqs(pipe, "us-east-1");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payload.capture(), eq("us-east-1"));
        JsonNode delivered = MAPPER.readTree(payload.getValue());
        assertFalse(delivered.isArray(),
                "non-Lambda target must receive the raw enrichment response, not a batch array");
        assertEquals("S1", delivered.path("systemId").asString());
    }

    @Test
    void pollSqs_enrichmentToLambdaTargetWrapsResponseInBatchArray() throws Exception {
        // A Lambda target expects the SQSRecord[]-style batch, so a single-object enrichment response
        // is wrapped in a one-element array.
        Pipe pipe = new Pipe();
        pipe.setName("enrich-lambda");
        pipe.setSource("arn:aws:sqs:us-east-1:000000000000:src-queue");
        pipe.setEnrichment("arn:aws:lambda:us-east-1:000000000000:function:enrich");
        pipe.setTarget("arn:aws:lambda:us-east-1:000000000000:function:tgt");

        Message msg = new Message("{\"orderId\":\"o1\"}");
        msg.setMessageId("m1");
        msg.setReceiptHandle("rh1");
        when(sqsService.receiveMessage(anyString(), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenReturn("{\"systemId\":\"S1\"}");

        poller.pollSqs(pipe, "us-east-1");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payload.capture(), eq("us-east-1"));
        JsonNode delivered = MAPPER.readTree(payload.getValue());
        assertTrue(delivered.isArray(), "Lambda target must receive the batch array shape");
        assertEquals(1, delivered.size());
        assertEquals("S1", delivered.get(0).path("systemId").asString());
    }

    @Test
    void pollSqs_enrichmentArrayReachesAnEventBusOneElementAtATime() throws Exception {
        Pipe pipe = enrichedSqsPipe("arn:aws:events:us-east-1:000000000000:event-bus/orders-bus");
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenReturn("[{\"n\":1},{\"n\":2},{\"n\":3}]");

        poller.pollSqs(pipe, "us-east-1");

        assertEquals(List.of("{\"n\":1}", "{\"n\":2}", "{\"n\":3}"), targetPayloads(pipe));
        verify(sqsService).deleteMessage(anyString(), eq("rh1"), eq("us-east-1"));
    }

    @Test
    void pollSqs_enrichmentArrayReachesAQueueAndATopicOneElementAtATime() throws Exception {
        for (String target : List.of("arn:aws:sqs:us-east-1:000000000000:tgt", "arn:aws:sns:us-east-1:000000000000:tgt")) {
            Pipe pipe = enrichedSqsPipe(target);
            when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                    .thenReturn("[{\"n\":1},{\"n\":2}]");

            poller.pollSqs(pipe, "us-east-1");

            assertEquals(List.of("{\"n\":1}", "{\"n\":2}"), targetPayloads(pipe), target);
        }
    }

    @Test
    void pollSqs_enrichmentArrayReachesALambdaOrAStateMachineWhole() throws Exception {
        for (String target : List.of("arn:aws:lambda:us-east-1:000000000000:function:tgt",
                "arn:aws:states:us-east-1:000000000000:stateMachine:tgt")) {
            Pipe pipe = enrichedSqsPipe(target);
            when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                    .thenReturn("[{\"n\":1},{\"n\":2}]");

            poller.pollSqs(pipe, "us-east-1");

            assertEquals(List.of("[{\"n\":1},{\"n\":2}]"), targetPayloads(pipe), target);
        }
    }

    @Test
    void pollSqs_enrichmentArrayReachesRedshiftWholeHoweverLongItIs() throws Exception {
        for (String target : List.of("arn:aws:redshift:us-east-1:000000000000:cluster:warehouse",
                "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/warehouse")) {
            Pipe pipe = enrichedSqsPipe(target);
            String eleven = elements(11);
            when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1"))).thenReturn(eleven);

            poller.pollSqs(pipe, "us-east-1");

            assertEquals(List.of(eleven), targetPayloads(pipe), target);
        }
    }

    @Test
    void pollKafka_filtersUsingDecodedPayloadButDeliversOriginalRecord() throws Exception {
        Pipe pipe = selfManagedKafkaPipe();
        byte[] key = "customer-123".getBytes(StandardCharsets.UTF_8);
        byte[] value = "{\"status\":\"active\",\"id\":\"order-1\"}".getBytes(StandardCharsets.UTF_8);
        byte[] traceId = "abc123".getBytes(StandardCharsets.UTF_8);
        KafkaRecordDto record = kafkaRecord("orders", 0, 42L, key, value, new KafkaHeaderDto("traceId", traceId));

        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(record));
        when(kafkaConsumerManager.resolveBootstrapServers(pipe)).thenReturn("broker-1:9092");

        poller.pollKafka(pipe, "us-east-1");

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payloadCaptor.capture(), eq("us-east-1"));
        verify(kafkaConsumerManager).commit(eq(pipe), anyList());

        JsonNode delivered = MAPPER.readTree(payloadCaptor.getValue());
        assertEquals("orders", delivered.path("topic").asString());
        assertTrue(delivered.path("partition").isInt());
        assertEquals("broker-1:9092", delivered.path("bootstrapServers").asString());
        assertEquals("Y3VzdG9tZXItMTIz", delivered.path("key").asString());
        assertEquals("eyJzdGF0dXMiOiJhY3RpdmUiLCJpZCI6Im9yZGVyLTEifQ==", delivered.path("value").asString());
        assertTrue(delivered.path("headers").get(0).path("traceId").isArray());
        assertEquals(List.of(97, 98, 99, 49, 50, 51),
                MAPPER.convertValue(delivered.path("headers").get(0).path("traceId"), List.class));
        assertFalse(delivered.has("eventSourceKey"));
        assertTrue(delivered.path("value").isString());
    }

    @Test
    void pollKafka_doesNotCommitWhenDeliveryFails() throws Exception {
        Pipe pipe = selfManagedKafkaPipe();
        KafkaRecordDto record = kafkaRecord("orders", 0, 7L, null,
                "{\"status\":\"active\"}".getBytes(StandardCharsets.UTF_8));

        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(record));
        when(kafkaConsumerManager.resolveBootstrapServers(pipe)).thenReturn("broker-1:9092");
        doThrow(new RuntimeException("boom"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.pollKafka(pipe, "us-east-1");

        verify(kafkaConsumerManager, never()).commit(eq(pipe), anyList());
    }

    @Test
    void pollKafka_commitsDeliveredPrefixWhenLaterRecordFails() throws Exception {
        Pipe pipe = selfManagedKafkaPipe();
        KafkaRecordDto first = kafkaRecord("orders", 0, 0L, null,
                "{\"status\":\"active\",\"id\":\"order-1\"}".getBytes(StandardCharsets.UTF_8));
        KafkaRecordDto second = kafkaRecord("orders", 0, 1L, null,
                "{\"status\":\"active\",\"id\":\"order-2\"}".getBytes(StandardCharsets.UTF_8));

        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(first, second));
        when(kafkaConsumerManager.resolveBootstrapServers(pipe)).thenReturn("broker-1:9092");
        doNothing()
                .doThrow(new RuntimeException("boom"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.pollKafka(pipe, "us-east-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KafkaOffsetDto>> offsetsCaptor = ArgumentCaptor.forClass(List.class);
        verify(kafkaConsumerManager).commit(eq(pipe), offsetsCaptor.capture());
        assertEquals(1L, singleOffset(offsetsCaptor.getValue(), "orders", 0));
    }

    @Test
    void pollKafka_laterGeneratedBatchDoesNotCommitPastAnEarlierFailureInTheSamePartition() throws Exception {
        // A REST Proxy poll can return more than one BatchSize worth of records, so pollKafka
        // splits them into several generated batches. If the first batch fails to deliver record 0
        // and a later batch then succeeds delivering record 1 from the same partition, the second
        // batch's commit must not advance past record 0, or it is lost forever.
        Pipe pipe = selfManagedKafkaPipe();
        when(kafkaConsumerManager.resolveBatchSize(eq(pipe), anyInt())).thenReturn(1);
        KafkaRecordDto first = kafkaRecord("orders", 0, 0L, null,
                "{\"status\":\"active\",\"id\":\"order-1\"}".getBytes(StandardCharsets.UTF_8));
        KafkaRecordDto second = kafkaRecord("orders", 0, 1L, null,
                "{\"status\":\"active\",\"id\":\"order-2\"}".getBytes(StandardCharsets.UTF_8));

        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(first, second));
        when(kafkaConsumerManager.resolveBootstrapServers(pipe)).thenReturn("broker-1:9092");
        doThrow(new RuntimeException("boom"))
                .doNothing()
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.pollKafka(pipe, "us-east-1");

        verify(kafkaConsumerManager, never()).commit(eq(pipe), anyList());
    }

    @Test
    void pollKafka_representsNullKeyAndValueAsJsonNull() throws Exception {
        Pipe pipe = nullableSelfManagedKafkaPipe();
        KafkaRecordDto record = kafkaRecord("orders", 0, 3L, null, null);

        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(record));
        when(kafkaConsumerManager.resolveBootstrapServers(pipe)).thenReturn("broker-1:9092");

        poller.pollKafka(pipe, "us-east-1");

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payloadCaptor.capture(), eq("us-east-1"));
        JsonNode delivered = MAPPER.readTree(payloadCaptor.getValue());
        assertTrue(delivered.path("key").isNull());
        assertTrue(delivered.path("value").isNull());
    }

    @Test
    void pollKafka_lambdaCommitsSuccessfulPrefixBeforeLaterFailure() throws Exception {
        Pipe pipe = lambdaSelfManagedKafkaPipe();
        KafkaRecordDto first = kafkaRecord("orders", 0, 0L, null,
                "{\"status\":\"active\",\"id\":\"order-1\"}".getBytes(StandardCharsets.UTF_8));
        KafkaRecordDto skipped = kafkaRecord("orders", 0, 1L, null,
                "{\"status\":\"inactive\",\"id\":\"order-2\"}".getBytes(StandardCharsets.UTF_8));
        KafkaRecordDto failing = kafkaRecord("orders", 0, 2L, null,
                "{\"status\":\"active\",\"id\":\"order-3\"}".getBytes(StandardCharsets.UTF_8));

        when(kafkaConsumerManager.poll(pipe)).thenReturn(List.of(first, skipped, failing));
        when(kafkaConsumerManager.resolveBootstrapServers(pipe)).thenReturn("broker-1:9092");
        doNothing()
                .doThrow(new RuntimeException("boom"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.pollKafka(pipe, "us-east-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KafkaOffsetDto>> offsetsCaptor = ArgumentCaptor.forClass(List.class);
        verify(kafkaConsumerManager).commit(eq(pipe), offsetsCaptor.capture());
        assertEquals(2L, singleOffset(offsetsCaptor.getValue(), "orders", 0));
    }

    // ──────────────────────────── DynamoDB Streams ────────────────────────────

    @Test
    void targetFailureWithoutDlqRereadsTheSameDynamoDbRecords() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"StartingPosition\":\"TRIM_HORIZON\"}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down")).doNothing()
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(List.of(List.of("001"), List.of("001")), deliveredSequences(pipe));
    }

    @Test
    void dynamoDbBatchSentToTheDeadLetterQueueIsCommitted() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":0,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        streams.shard.add(ddbRecord("002", "active"));
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(List.of(List.of("001"), List.of("002")), deliveredSequences(pipe));
        verify(sqsService, times(2)).sendMessage(contains("pipe-dlq"), anyString(), isNull(), eq("us-east-1"));
    }

    @Test
    void aBatchTheDeadLetterQueueRefusesIsDroppedAndTheShardMovesOn() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":0,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        failDeliveriesOf(pipe, "001");
        doThrow(new RuntimeException("dlq down")).doReturn(null)
                .when(sqsService).sendMessage(anyString(), anyString(), any(), anyString());

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.add(ddbRecord("002", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("002")), deliveredSequences(pipe),
                "the refused batch is dropped, as the Lambda event source mapping drops one, and the next record follows");
        verify(sqsService, times(1)).sendMessage(contains("pipe-dlq"), anyString(), isNull(), eq("us-east-1"));
    }

    @Test
    void aRetriedBatchKeepsItsRecordsAndARecordWrittenMeanwhileWaitsBehindIt() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.add(ddbRecord("002", "active"));
        pollDynamoDbAfterBackoff(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("001"), List.of("002")), deliveredSequences(pipe),
                "002 neither joins the failing batch nor takes on its retries");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"001\""), isNull(), eq("us-east-1"));
        verify(sqsService, never()).sendMessage(anyString(), contains("\"002\""), any(), anyString());
    }

    @Test
    void onlyTheRecordsOfABatchPastMaximumRecordAgeGoToTheDeadLetterQueue() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":2,\"MaximumRecordAgeInSeconds\":60,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        long nowSeconds = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", nowSeconds - 60));
        streams.shard.add(ddbRecordCreatedAt("002", nowSeconds));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"001\""), isNull(), eq("us-east-1"));
        verify(sqsService, never()).sendMessage(anyString(), contains("\"002\""), any(), anyString());
    }

    @Test
    void aRetrySendsAQueueTargetTheWholeBatchAgainAndTheWholeBatchGoesToTheDeadLetterQueue() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":2,\"MaximumRetryAttempts\":2,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        pipe.setTarget("arn:aws:sqs:us-east-1:000000000000:orders-target");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        refuseQueueDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        for (int poll = 0; poll < 4; poll++) {
            pollDynamoDbAfterBackoff(pipe);
        }

        verify(targetInvoker, times(3)).invoke(eq(pipe), contains("\"001\""), eq("us-east-1"));
        verify(targetInvoker, times(3)).invoke(eq(pipe), contains("\"002\""), eq("us-east-1"));
        ArgumentCaptor<String> dead = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(contains("pipe-dlq"), dead.capture(), isNull(), eq("us-east-1"));
        JsonNode batch = MAPPER.readTree(dead.getValue()).path("DDBStreamBatchInfo");
        assertEquals("001", batch.path("startSequenceNumber").asString());
        assertEquals("002", batch.path("endSequenceNumber").asString());
        assertEquals(2, batch.path("batchSize").asInt(), "002, which the target took each time, goes there too");
    }

    @Test
    void aFailingBatchWhoseOnlyRecordLeftTheStreamLeavesNoBackoffForTheNextRecord() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.remove(0);
        pollDynamoDbAfterBackoff(pipe);
        streams.shard.add(ddbRecord("002", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        assertEquals(List.of(List.of("001"), List.of("002")), deliveredSequences(pipe),
                "002 is delivered on the poll that reads it, not a poll later");
    }

    @Test
    void aFailingBatchWhoseFirstRecordLeftTheStreamStartsItsRetriesAgain() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.add(ddbRecord("002", "active"));
        streams.shard.remove(0);
        pollDynamoDbAfterBackoff(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        assertEquals(List.of(List.of("001"), List.of("002")), deliveredSequences(pipe),
                "002 gets its own first delivery and retry, not the trimmed batch's last one");
    }

    @Test
    void withStreamRetentionOffAFailingBatchLosesItsHeadAt24HoursAndTheRestFollowsAsANewBatch() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":2,\"MaximumRetryAttempts\":-1,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        long written = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", written));
        streams.shard.add(ddbRecordCreatedAt("002", written + 60));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.set((written + STREAM_RETENTION_SECONDS) * 1_000L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(1_000L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001", "002"), List.of("001", "002"), List.of("002")), deliveredSequences(pipe),
                "001 is retried until it is 24 hours old, then skipped, and 002 follows as a new batch at once");
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aRecordAlreadyPastTheStreams24HoursOnTheFirstReadIsNeverDelivered() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        long nowSeconds = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", nowSeconds - STREAM_RETENTION_SECONDS - 1));
        streams.shard.add(ddbRecordCreatedAt("002", nowSeconds));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aLambdaThrottleCountsAsARetry() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new AwsException("TooManyRequestsException", "Rate Exceeded.", 429))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(2, deliveredSequences(pipe).size());
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("RetryAttemptsExhausted"), isNull(), eq("us-east-1"));
    }

    @Test
    void aStreamSourceDeadLetterQueueCanBeAnSnsTopic() throws Exception {
        String topic = "arn:aws:sns:us-east-1:000000000000:pipe-dlq-topic";
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":0,\"DeadLetterConfig\":{\"Arn\":\"" + topic + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        verify(targetInvoker).publishDeadLetter(eq(topic), contains("\"startSequenceNumber\":\"001\""), eq("us-east-1"));
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aFilteredBatchWhoseHeadExpiresKeepsItsRetriesForTheRecordsAfterIt() throws Exception {
        Pipe pipe = dynamoDbPipe("{}");
        pipe.setSourceParameters(MAPPER.readTree("""
                {"DynamoDBStreamParameters":{"StartingPosition":"TRIM_HORIZON","BatchSize":4,
                   "MaximumRetryAttempts":1,"MaximumRecordAgeInSeconds":60,
                   "DeadLetterConfig":{"Arn":"%s"}},
                 "FilterCriteria":{"Filters":[
                   {"Pattern":"{\\"dynamodb\\":{\\"NewImage\\":{\\"status\\":{\\"S\\":[\\"active\\"]}}}}"}]}}"""
                .formatted(DLQ_ARN)));
        long nowSeconds = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", nowSeconds - 30));
        DynamoDbStreamReader.Record inactive = ddbRecord("002", "inactive");
        ((ObjectNode) inactive.awsRecord().path("dynamodb")).put("ApproximateCreationDateTime", nowSeconds - 30);
        streams.shard.add(inactive);
        streams.shard.add(ddbRecordCreatedAt("003", nowSeconds));
        streams.shard.add(ddbRecordCreatedAt("004", nowSeconds));
        doAnswer(invocation -> {
            String body = invocation.getArgument(1);
            if (body.contains("\"001\"") || body.contains("\"003\"")) {
                throw new RuntimeException("target down");
            }
            return null;
        }).when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(30_000L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.add(ddbRecordCreatedAt("005", clock.get() / 1_000L));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001", "003", "004"), List.of("003", "004"), List.of("005")),
                deliveredSequences(pipe), "the carried batch is retried once, as its limit allows, then 005 follows");
        ArgumentCaptor<String> dead = ArgumentCaptor.forClass(String.class);
        verify(sqsService, times(2)).sendMessage(contains("pipe-dlq"), dead.capture(), isNull(), eq("us-east-1"));
        assertTrue(dead.getAllValues().get(0).contains("\"001\"") && !dead.getAllValues().get(0).contains("\"003\""));
        assertTrue(dead.getAllValues().get(1).contains("\"003\"") && dead.getAllValues().get(1).contains("\"004\""));
    }

    @Test
    void aStoppedAndRestartedPipeRetriesAFailingBatchFromScratch() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.stopPolling(pipe);
        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(3, deliveredSequences(pipe).size(),
                "the restart delivers at once, without the backoff, and the record gets a first delivery and a retry again");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"001\""), isNull(), eq("us-east-1"));
    }

    @Test
    void aPipeStoppedWhileItsDeliveryFailsRetriesTheBatchFromScratchWhenRestarted() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doAnswer(invocation -> {
            poller.stopPolling(pipe);
            throw new RuntimeException("target down while the pipe stops");
        }).doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        assertEquals(2, deliveredSequences(pipe).size(), "the restart delivers at once, without the old backoff");
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(3, deliveredSequences(pipe).size());
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"001\""), isNull(), eq("us-east-1"));
    }

    @Test
    void aFailureRecordedAfterTheRestartByAPollThatOutlivedTheStopIsNotKept() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3}");
        streams.shard.add(ddbRecord("001", "active"));
        doAnswer(invocation -> {
            poller.stopPolling(pipe);
            poller.startPolling(pipe);
            throw new RuntimeException("target down while the pipe restarts");
        }).doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(2, deliveredSequences(pipe).size(), "the restarted pipe delivers at once, without that backoff");
    }

    @Test
    void startingAPipeThatIsAlreadyPollingKeepsTheRetriesOfAFailingBatch() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(1, deliveredSequences(pipe).size(),
                "an UpdatePipe that leaves the pipe RUNNING calls startPolling; the batch still waits out its backoff");
    }

    @Test
    void aPollThatRunsOnPastAStopLeavesTheRestartedPipeAFreshRetrySeries() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.stopPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(3, deliveredSequences(pipe).size(),
                "the failure of the poll that ran past the stop leaves no backoff for the restarted pipe");
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aFailingBatchStillInTheStreamKeepsItsRetriesWhenOnlyItsCheckpointIsTrimmed() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRetryAttempts\":3,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        failDeliveriesOf(pipe, "002");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        pollDynamoDbAfterBackoff(pipe);
        streams.shard.remove(0);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(List.of(List.of("001"), List.of("002"), List.of("002"), List.of("002"), List.of("002")),
                deliveredSequences(pipe), "002 gets its first attempt and 3 retries in all, the trim in between");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"startSequenceNumber\":\"002\""),
                isNull(), eq("us-east-1"));
    }

    @Test
    void anExpiredRecordWithoutADeadLetterQueueIsDiscardedAndTheNextRecordFollows() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRecordAgeInSeconds\":60}");
        long nowSeconds = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", nowSeconds - 60));
        streams.shard.add(ddbRecordCreatedAt("002", nowSeconds));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        verify(targetInvoker, never()).publishDeadLetter(anyString(), anyString(), anyString());
    }

    @Test
    void anExpiredRecordReachesAnSnsDeadLetterTopicAsRecordAgeExceeded() throws Exception {
        String topic = "arn:aws:sns:us-east-1:000000000000:pipe-dlq-topic";
        Pipe pipe = dynamoDbPipe("{\"MaximumRecordAgeInSeconds\":60,\"DeadLetterConfig\":{\"Arn\":\"" + topic + "\"}}");
        streams.shard.add(ddbRecordCreatedAt("001", clock.get() / 1_000L - 60));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        verify(targetInvoker, never()).invoke(any(), anyString(), anyString());
        verify(targetInvoker).publishDeadLetter(eq(topic), contains("\"condition\":\"RecordAgeExceeded\""), eq("us-east-1"));
    }

    @Test
    void aFailingBatchWhoseCheckpointWasTrimmedStartsAgainAtTheTrimHorizonWithNoRetries() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        doNothing().doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.clear();
        streams.shard.add(ddbRecord("003", "active"));
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(List.of(List.of("001"), List.of("002"), List.of("003"), List.of("003")), deliveredSequences(pipe),
                "003 gets a first attempt and its own retry, not the trimmed batch's last one");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"startSequenceNumber\":\"003\""),
                isNull(), eq("us-east-1"));
    }

    @Test
    void aFailingShardWaitsOutItsBackoffWithoutHoldingBackItsSiblingShard() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3}");
        streams.listOtherShard = true;
        streams.shard.add(ddbRecord("001", "active"));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.otherShard.add(ddbRecord("101", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("101")), deliveredSequences(pipe),
                "101 is delivered while 001 waits out its backoff");
    }

    @Test
    void aShardTheStreamStopsListingTakesItsFailingBatchsRetriesWithIt() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3}");
        streams.listOtherShard = true;
        streams.otherShard.add(ddbRecord("101", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.listOtherShard = false;
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.listOtherShard = true;
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(2, deliveredSequences(pipe).size(), "a shard listed again starts without the old backoff");
    }

    @Test
    void aDeadLetterTopicThatRefusesTheMessageDropsTheBatchAndTheShardMovesOn() throws Exception {
        String topic = "arn:aws:sns:us-east-1:000000000000:pipe-dlq-topic";
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRetryAttempts\":0,\"DeadLetterConfig\":{\"Arn\":\"" + topic + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        failDeliveriesOf(pipe, "001");
        doThrow(new RuntimeException("topic gone")).when(targetInvoker).publishDeadLetter(anyString(), anyString(), anyString());

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("002")), deliveredSequences(pipe));
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void anUpdatedTargetKeepsTheRetriesOfAFailingBatch() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        pipe.setTarget("arn:aws:lambda:us-east-1:000000000000:function:other-target");
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(2, deliveredSequences(pipe).size(), "the new target's delivery is the batch's one retry");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"001\""), isNull(), eq("us-east-1"));
    }

    @Test
    void theDeadLetterMessageNamesTheBatchInTheShapeAwsSends() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":2,\"MaximumRetryAttempts\":0,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        long nowSeconds = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", nowSeconds - 2));
        streams.shard.add(ddbRecordCreatedAt("002", nowSeconds - 1));
        clock.addAndGet(166L);
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        ArgumentCaptor<String> dead = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(contains("pipe-dlq"), dead.capture(), isNull(), eq("us-east-1"));
        assertEquals("{\"context\":{\"partnerResourceArn\":\"arn:aws:pipes:us-east-1:000000000000:pipe/orders-stream-pipe\","
                + "\"condition\":\"RetryAttemptsExhausted\"},\"version\":\"1.0\",\"timestamp\":\"2026-11-30T00:53:20.166Z\","
                + "\"DDBStreamBatchInfo\":{\"shardId\":\"" + SHARD_ID + "\",\"startSequenceNumber\":\"001\","
                + "\"endSequenceNumber\":\"002\",\"approximateArrivalOfFirstRecord\":\"2026-11-30T00:53:18Z\","
                + "\"approximateArrivalOfLastRecord\":\"2026-11-30T00:53:19Z\",\"batchSize\":2,"
                + "\"streamArn\":\"" + STREAM_ARN + "\"}}", dead.getValue());
    }

    @Test
    void aRecordsAgeIsCheckedWhenItsRetryIsDueNotWhileItWaits() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRecordAgeInSeconds\":60,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecordCreatedAt("001", clock.get() / 1_000L - 59));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(300L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(600L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(600L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        clock.addAndGet(600L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(3, deliveredSequences(pipe).size(), "no delivery once the record expired");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("RecordAgeExceeded"), isNull(), eq("us-east-1"));
    }

    @Test
    void withADeadLetterQueueButNoRetryLimitAFailingBatchIsNeverSentToIt() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        for (int poll = 0; poll < 10; poll++) {
            pollDynamoDbAfterBackoff(pipe);
        }

        assertEquals(10, deliveredSequences(pipe).size());
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aForgottenPipeKeepsNoRetryStateFromBeforeIt() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down")).doNothing()
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.forget(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("001")), deliveredSequences(pipe),
                "delivered at once, with no backoff carried over");
    }

    @Test
    void laterDynamoDbRecordsWaitBehindAnUndeliveredBatch() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1}");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        doThrow(new RuntimeException("target down")).doNothing()
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(List.of(List.of("001"), List.of("001"), List.of("002")), deliveredSequences(pipe));
    }

    @Test
    void aStreamBatchIsRetriedMaximumRetryAttemptsTimesThenSentToTheDeadLetterQueue() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRetryAttempts\":3,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        for (int poll = 0; poll < 6; poll++) {
            pollDynamoDbAfterBackoff(pipe);
        }

        assertEquals(List.of(List.of("001"), List.of("001"), List.of("001"), List.of("001"), List.of("002")),
                deliveredSequences(pipe), "a first delivery and 3 retries, then the next record");
        ArgumentCaptor<String> dead = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(contains("pipe-dlq"), dead.capture(), isNull(), eq("us-east-1"));
        JsonNode message = MAPPER.readTree(dead.getValue());
        assertEquals("RetryAttemptsExhausted", message.path("context").path("condition").asString());
        assertEquals("001", message.path("DDBStreamBatchInfo").path("startSequenceNumber").asString());
    }

    @Test
    void aFailedStreamBatchIsNotRetriedBeforeItsBackoffEnds() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":3}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(299L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        assertEquals(1, deliveredSequences(pipe).size(), "the first retry waits 300 ms");

        clock.addAndGet(1L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(599L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        assertEquals(2, deliveredSequences(pipe).size(), "the second retry waits twice as long");

        clock.addAndGet(1L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        assertEquals(3, deliveredSequences(pipe).size());
    }

    @Test
    void theRetryBackoffDoublesFrom300MillisecondsUpToAMinute() {
        assertEquals(List.of(300L, 600L, 1_200L, 38_400L, 60_000L, 60_000L),
                List.of(PipesPoller.retryBackoffMs(1), PipesPoller.retryBackoffMs(2), PipesPoller.retryBackoffMs(3),
                        PipesPoller.retryBackoffMs(8), PipesPoller.retryBackoffMs(9), PipesPoller.retryBackoffMs(200)));
    }

    @Test
    void retriesThatRunOutWithoutADeadLetterQueueDiscardTheBatch() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRetryAttempts\":1}");
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "active"));
        failDeliveriesOf(pipe, "001");

        poller.startPolling(pipe);
        for (int poll = 0; poll < 4; poll++) {
            pollDynamoDbAfterBackoff(pipe);
        }

        assertEquals(List.of(List.of("001"), List.of("001"), List.of("002")), deliveredSequences(pipe));
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aRetryLimitOfMinusOneRetriesAFailingBatchWithoutEndAsAnUnsetOneDoes() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRetryAttempts\":-1,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecord("001", "active"));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        for (int poll = 0; poll < 25; poll++) {
            pollDynamoDbAfterBackoff(pipe);
        }

        assertEquals(25, deliveredSequences(pipe).size());
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aStreamBatchOlderThanMaximumRecordAgeGoesToTheDeadLetterQueueUndelivered() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"BatchSize\":1,\"MaximumRecordAgeInSeconds\":60,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        long nowSeconds = clock.get() / 1_000L;
        streams.shard.add(ddbRecordCreatedAt("001", nowSeconds - 60));
        streams.shard.add(ddbRecordCreatedAt("002", nowSeconds - 59));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"startSequenceNumber\":\"001\""), isNull(), eq("us-east-1"));
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"condition\":\"RecordAgeExceeded\""),
                isNull(), eq("us-east-1"));
    }

    @Test
    void aFailingStreamBatchThatAgesPastMaximumRecordAgeGoesToTheDeadLetterQueue() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"MaximumRecordAgeInSeconds\":60,"
                + "\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}");
        streams.shard.add(ddbRecordCreatedAt("001", clock.get() / 1_000L));
        doThrow(new RuntimeException("target down"))
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        clock.addAndGet(59_000L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), anyString());
        clock.addAndGet(1_000L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(2, deliveredSequences(pipe).size(), "an expired batch is not delivered again");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"001\""), isNull(), eq("us-east-1"));
    }

    @Test
    void latestStartingPositionDeliversOnlyDynamoDbRecordsWrittenAfterTheFirstPoll() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"StartingPosition\":\"LATEST\"}");
        streams.shard.add(ddbRecord("001", "active"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.add(ddbRecord("002", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
    }

    @Test
    void stoppedAndRestartedLatestPipeResumesAfterItsLastDeliveredRecord() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"StartingPosition\":\"LATEST\"}");
        streams.shard.add(ddbRecord("000", "active"));
        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.add(ddbRecord("001", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        poller.stopPolling(pipe);
        streams.shard.add(ddbRecord("002", "active"));
        poller.startPolling(pipe);
        streams.shard.add(ddbRecord("003", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("002", "003")), deliveredSequences(pipe));
    }

    @Test
    void deletedPipeForgetsItsProgress() throws Exception {
        PipesService pipes = pipesOverPoller();
        Pipe pipe = createDynamoDbPipe(pipes);
        streams.shard.add(ddbRecord("001", "active"));
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        pipes.deletePipe(pipe.getName(), "us-east-1");
        Pipe recreated = createDynamoDbPipe(pipes);
        poller.pollDynamoDbStreams(recreated, "us-east-1");

        assertEquals(List.of(List.of("001")), deliveredSequences(recreated));
    }

    @Test
    void aPollThatOutlivesItsDeletedPipeLeavesTheRecreatedPipeAlone() throws Exception {
        Pipe pipe = dynamoDbPipe("{\"StartingPosition\":\"TRIM_HORIZON\"}");
        pipe.setCreationTime(Instant.parse("2026-09-01T00:00:00Z"));
        streams.shard.add(ddbRecord("001", "active"));
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            delivering.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(targetInvoker).invoke(any(), anyString(), eq("us-east-1"));
        poller.startPolling(pipe);
        CompletableFuture<Void> inFlight =
                CompletableFuture.runAsync(() -> poller.pollDynamoDbStreams(pipe, "us-east-1"));
        assertTrue(delivering.await(5, TimeUnit.SECONDS));

        poller.stopPolling(pipe);
        poller.forget(pipe);
        release.countDown();
        inFlight.get(5, TimeUnit.SECONDS);
        Pipe recreated = dynamoDbPipe("{\"StartingPosition\":\"TRIM_HORIZON\"}");
        recreated.setCreationTime(Instant.parse("2026-09-02T00:00:00Z"));
        poller.startPolling(recreated);
        // A tick the delete raced: it starts once the pipe is recreated under the same ARN.
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(recreated, "us-east-1");

        assertEquals(List.of(List.of("001")), deliveredSequences(recreated));
        assertEquals(List.of(List.of("001")), deliveredSequences(pipe));
    }

    @Test
    void latestPinFailureDoesNotFailStartPolling() throws Exception {
        AtomicBoolean readerDown = new AtomicBoolean(true);
        FakeStreamReader flaky = new FakeStreamReader() {
            @Override
            public Map<String, String> newestSequenceNumbers(Stream stream) {
                if (readerDown.get()) {
                    throw new IllegalStateException("engine unreachable");
                }
                return super.newestSequenceNumbers(stream);
            }
        };
        PipesPoller flakyPoller = pollerOver(flaky);
        Pipe pipe = dynamoDbPipe("{\"StartingPosition\":\"LATEST\"}");
        flaky.shard.add(ddbRecord("001", "active"));

        flakyPoller.startPolling(pipe);
        assertThrows(IllegalStateException.class, () -> flakyPoller.pollDynamoDbStreams(pipe, "us-east-1"));
        readerDown.set(false);
        flakyPoller.pollDynamoDbStreams(pipe, "us-east-1");
        flaky.shard.add(ddbRecord("002", "active"));
        flakyPoller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
    }

    @Test
    void dynamoDbRecordsAreFilteredAndDeliveredInTheAwsStreamRecordShape() throws Exception {
        Pipe pipe = dynamoDbPipe("{}");
        pipe.setSourceParameters(MAPPER.readTree("""
                {"DynamoDBStreamParameters":{"StartingPosition":"TRIM_HORIZON"},
                 "FilterCriteria":{"Filters":[
                   {"Pattern":"{\\"dynamodb\\":{\\"NewImage\\":{\\"status\\":{\\"S\\":[\\"active\\"]}}}}"}]}}"""));
        DynamoDbStreamReader.Record active = ddbRecord("001", "active");
        JsonNode original = active.awsRecord().deepCopy();
        streams.shard.add(active);
        streams.shard.add(ddbRecord("002", "inactive"));

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payload.capture(), eq("us-east-1"));
        ObjectNode expected = (ObjectNode) original.deepCopy();
        expected.put("eventSourceARN", STREAM_ARN);
        ObjectNode event = MAPPER.createObjectNode();
        event.putArray("Records").add(expected);
        assertEquals(event, MAPPER.readTree(payload.getValue()));
        assertEquals(original, active.awsRecord(), "the reader's record is never mutated");
    }

    @Test
    void userIdentityFilterDeliversOnlyTheTtlDeletionWithTheEventRecordIdentity() throws Exception {
        Pipe pipe = dynamoDbPipe("{}");
        pipe.setSourceParameters(MAPPER.readTree("""
                {"DynamoDBStreamParameters":{"StartingPosition":"TRIM_HORIZON"},
                 "FilterCriteria":{"Filters":[{"Pattern":
                   "{\\"userIdentity\\":{\\"type\\":[\\"Service\\"],\\"principalId\\":[\\"dynamodb.amazonaws.com\\"]}}"}]}}"""));
        streams.shard.add(ddbRemoval("001", false));
        DynamoDbStreamReader.Record ttlRemoval = ddbRemoval("002", true);
        JsonNode original = ttlRemoval.awsRecord().deepCopy();
        streams.shard.add(ttlRemoval);

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("002")), deliveredSequences(pipe));
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker).invoke(eq(pipe), payload.capture(), eq("us-east-1"));
        assertEquals(MAPPER.createObjectNode().put("type", "Service").put("principalId", "dynamodb.amazonaws.com"),
                MAPPER.readTree(payload.getValue()).path("Records").path(0).path("userIdentity"));
        assertEquals(original, ttlRemoval.awsRecord(), "the reader's record is never mutated");
    }

    @Test
    void trimmedDynamoDbCheckpointRestartsAtTheTrimHorizon() throws Exception {
        Pipe pipe = dynamoDbPipe("{}");
        streams.shard.add(ddbRecord("001", "active"));
        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        streams.shard.clear();
        streams.shard.add(ddbRecord("003", "active"));

        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of(List.of("001"), List.of("003")), deliveredSequences(pipe));
    }

    @Test
    void pollTickReturnsAtOnceAndReadsTheStreamOnAPipesPollerThread() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> readThread = new AtomicReference<>();
        AtomicBoolean readReturned = new AtomicBoolean();
        PipesPoller blockedPoller = pollerOver(new FakeStreamReader() {
            @Override
            public ShardsPage describeStream(Stream stream, String exclusiveStartShardId, Integer limit) {
                readThread.set(Thread.currentThread().getName());
                reading.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                readReturned.set(true);
                return super.describeStream(stream, exclusiveStartShardId, limit);
            }
        });
        Pipe pipe = dynamoDbPipe("{}");
        blockedPoller.startPolling(pipe);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Handler<Long>> tick = ArgumentCaptor.forClass(Handler.class);
        verify(vertx).setPeriodic(eq(1000L), tick.capture());

        try {
            tick.getValue().handle(1L);

            assertFalse(readReturned.get(), "the tick returned while the read is still blocked");
            assertTrue(reading.await(5, TimeUnit.SECONDS), "the tick hands the read to the poll executor");
            assertEquals("pipes-poller", readThread.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aStreamBatchIsEnrichedOnceWithItsFilteredRecords() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        pipe.setSourceParameters(MAPPER.readTree("""
                {"DynamoDBStreamParameters":{"StartingPosition":"TRIM_HORIZON"},
                 "FilterCriteria":{"Filters":[
                   {"Pattern":"{\\"dynamodb\\":{\\"NewImage\\":{\\"status\\":{\\"S\\":[\\"active\\"]}}}}"}]}}"""));
        streams.shard.add(ddbRecord("001", "active"));
        streams.shard.add(ddbRecord("002", "inactive"));
        streams.shard.add(ddbRecord("003", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1"))).thenReturn("{\"n\":1}");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        JsonNode events = MAPPER.readTree(enrichmentInputs(pipe).get(0));
        assertEquals(1, enrichmentInputs(pipe).size());
        assertTrue(events.isArray(), "the enrichment takes a bare array");
        assertEquals(2, events.size());
        for (JsonNode event : events) {
            assertEquals("INSERT", event.path("eventName").asString());
            assertEquals("order-1", event.at("/dynamodb/Keys/pk/S").asString());
            assertEquals(STREAM_ARN, event.path("eventSourceARN").asString());
        }
        assertEquals("001", events.get(0).at("/dynamodb/SequenceNumber").asString());
        assertEquals("003", events.get(1).at("/dynamodb/SequenceNumber").asString());
        assertEquals(List.of("{\"n\":1}"), targetPayloads(pipe));
    }

    @Test
    void anEnrichmentArrayOfThreeReachesAnEventBusAsThreeInvocations() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        streams.shard.add(ddbRecord("001", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenReturn("[{\"n\":1},{\"n\":2},{\"n\":3}]");

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        assertEquals(List.of("{\"n\":1}", "{\"n\":2}", "{\"n\":3}"), targetPayloads(pipe));
        assertEquals(1, enrichmentInputs(pipe).size(), "a delivered batch is committed");
    }

    @Test
    void anEnrichmentArrayOnAStreamReachesALambdaOrAStateMachineWhole() throws Exception {
        for (String target : List.of("arn:aws:lambda:us-east-1:000000000000:function:tgt",
                "arn:aws:states:us-east-1:000000000000:stateMachine:tgt")) {
            FakeStreamReader shard = new FakeStreamReader();
            PipesPoller streamPoller = pollerOver(shard);
            Pipe pipe = enrichedDynamoDbPipe(target);
            shard.shard.add(ddbRecord("001", "active"));
            when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                    .thenReturn("[{\"n\":1},{\"n\":2}]");

            streamPoller.startPolling(pipe);
            streamPoller.pollDynamoDbStreams(pipe, "us-east-1");

            assertEquals(List.of("[{\"n\":1},{\"n\":2}]"), targetPayloads(pipe), target);
        }
    }

    @Test
    void anEmptyEnrichmentAnswerInvokesNoTargetAndCommitsTheBatch() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        streams.shard.add(ddbRecord("001", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1"))).thenReturn(null);

        poller.startPolling(pipe);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
        poller.pollDynamoDbStreams(pipe, "us-east-1");

        verify(targetInvoker, never()).invoke(any(), anyString(), anyString());
        assertEquals(1, enrichmentInputs(pipe).size(), "the stream's position moved past the batch");
    }

    @Test
    void anEnrichmentFunctionErrorWithNoDeadLetterQueueRereadsTheBatch() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        streams.shard.add(ddbRecord("001", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenThrow(new RuntimeException("function error"))
                .thenReturn(null);

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        verify(targetInvoker, never()).invoke(any(), anyString(), anyString());
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        List<String> inputs = enrichmentInputs(pipe);
        assertEquals(2, inputs.size(), "read once more after the error, then committed");
        assertEquals(inputs.get(0), inputs.get(1));
    }

    @Test
    void anEnrichmentFunctionErrorSendsTheBatchToTheDeadLetterQueueAndCommits() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        pipe.setSourceParameters(MAPPER.readTree(
                "{\"DynamoDBStreamParameters\":{\"MaximumRetryAttempts\":0,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}}"));
        streams.shard.add(ddbRecord("001", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenThrow(new RuntimeException("function error"));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        List<String> inputs = enrichmentInputs(pipe);
        assertEquals(1, inputs.size(), "a batch the queue took is committed");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"startSequenceNumber\":\"001\""), isNull(), eq("us-east-1"));
        verify(targetInvoker, never()).invoke(any(), anyString(), anyString());
    }

    @Test
    void anEnrichmentArrayPastTheTargetsBatchLimitFailsTheBatchWithoutInvokingTheTarget() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        pipe.setSourceParameters(MAPPER.readTree(
                "{\"DynamoDBStreamParameters\":{\"MaximumRetryAttempts\":0,\"DeadLetterConfig\":{\"Arn\":\"" + DLQ_ARN + "\"}}}"));
        streams.shard.add(ddbRecord("001", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1"))).thenReturn(elements(11));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        verify(targetInvoker, never()).invoke(any(), anyString(), anyString());
        List<String> inputs = enrichmentInputs(pipe);
        assertEquals(1, inputs.size(), "the batch the queue took is committed");
        verify(sqsService).sendMessage(contains("pipe-dlq"), contains("\"startSequenceNumber\":\"001\""), isNull(), eq("us-east-1"));
    }

    @Test
    void aFailedElementFailsTheBatchAndItsRetryRunsThroughTheEnrichmentAgain() throws Exception {
        Pipe pipe = enrichedDynamoDbPipe(BUS_ARN);
        streams.shard.add(ddbRecord("001", "active"));
        when(targetInvoker.applyEnrichment(eq(pipe), anyString(), eq("us-east-1")))
                .thenReturn("[{\"n\":1},{\"n\":2}]");
        doNothing().doThrow(new RuntimeException("target down")).doNothing()
                .when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));

        poller.startPolling(pipe);
        pollDynamoDbAfterBackoff(pipe);
        pollDynamoDbAfterBackoff(pipe);

        assertEquals(2, enrichmentInputs(pipe).size());
        assertEquals(List.of("{\"n\":1}", "{\"n\":2}", "{\"n\":1}", "{\"n\":2}"), targetPayloads(pipe));
    }

    /** Polls once the longest backoff between two deliveries of a failing stream batch has passed. */
    private void pollDynamoDbAfterBackoff(Pipe pipe) {
        clock.addAndGet(60_000L);
        poller.pollDynamoDbStreams(pipe, "us-east-1");
    }

    private Pipe dynamoDbPipe(String dynamoDbStreamParameters) throws Exception {
        Pipe pipe = new Pipe();
        pipe.setName("orders-stream-pipe");
        pipe.setArn("arn:aws:pipes:us-east-1:000000000000:pipe/orders-stream-pipe");
        pipe.setSource(STREAM_ARN);
        pipe.setTarget("arn:aws:lambda:us-east-1:000000000000:function:orders-target");
        pipe.setDesiredState(DesiredState.RUNNING);
        pipe.setSourceParameters(MAPPER.readTree("{\"DynamoDBStreamParameters\":" + dynamoDbStreamParameters + "}"));
        return pipe;
    }

    private PipesService pipesOverPoller() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        doReturn(AccountAwareStorageBackend.inMemory("000000000000"))
                .when(storageFactory).create(anyString(), anyString(), any());
        return new PipesService(storageFactory, new RegionResolver("us-east-1", "000000000000"), poller);
    }

    private Pipe createDynamoDbPipe(PipesService pipes) throws Exception {
        return pipes.createPipe("orders-stream-pipe", STREAM_ARN,
                "arn:aws:lambda:us-east-1:000000000000:function:orders-target",
                "arn:aws:iam::000000000000:role/pipe-role", null, null, null,
                MAPPER.readTree("{\"DynamoDBStreamParameters\":{\"StartingPosition\":\"TRIM_HORIZON\"}}"),
                null, null, null, "us-east-1");
    }

    private Pipe enrichedDynamoDbPipe(String target) throws Exception {
        Pipe pipe = dynamoDbPipe("{\"StartingPosition\":\"TRIM_HORIZON\"}");
        pipe.setEnrichment(ENRICHMENT_ARN);
        pipe.setTarget(target);
        return pipe;
    }

    private Pipe enrichedSqsPipe(String target) {
        Pipe pipe = new Pipe();
        pipe.setName("enrich-sqs");
        pipe.setSource("arn:aws:sqs:us-east-1:000000000000:src-queue");
        pipe.setEnrichment(ENRICHMENT_ARN);
        pipe.setTarget(target);

        Message msg = new Message("{\"orderId\":\"o1\"}");
        msg.setMessageId("m1");
        msg.setReceiptHandle("rh1");
        when(sqsService.receiveMessage(anyString(), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg));
        return pipe;
    }

    /** An enrichment response of {@code count} events, {@code [{"n":1},...]}. */
    private static String elements(int count) {
        StringBuilder array = new StringBuilder("[");
        for (int n = 1; n <= count; n++) {
            array.append(n > 1 ? "," : "").append("{\"n\":").append(n).append("}");
        }
        return array.append("]").toString();
    }

    /** What the enrichment was invoked with, in invocation order. */
    private List<String> enrichmentInputs(Pipe pipe) {
        ArgumentCaptor<String> inputs = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker, atLeastOnce()).applyEnrichment(eq(pipe), inputs.capture(), eq("us-east-1"));
        return inputs.getAllValues();
    }

    /** What the target was invoked with, in invocation order. */
    private List<String> targetPayloads(Pipe pipe) {
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker, atLeastOnce()).invoke(eq(pipe), payloads.capture(), eq("us-east-1"));
        return payloads.getAllValues();
    }

    /** A GetRecords {@code Records[]} element as the native engine returns it. */
    private static DynamoDbStreamReader.Record ddbRecord(String sequenceNumber, String status) {
        ObjectNode awsRecord = MAPPER.createObjectNode()
                .put("eventID", "event-" + sequenceNumber)
                .put("eventName", "INSERT")
                .put("eventVersion", "1.1")
                .put("eventSource", "aws:dynamodb")
                .put("awsRegion", "us-east-1");
        ObjectNode dynamodb = awsRecord.putObject("dynamodb");
        dynamodb.putObject("Keys").putObject("pk").put("S", "order-1");
        dynamodb.putObject("NewImage").putObject("status").put("S", status);
        dynamodb.put("SequenceNumber", sequenceNumber).put("SizeBytes", 50).put("StreamViewType", "NEW_IMAGE");
        return new DynamoDbStreamReader.Record(sequenceNumber, awsRecord);
    }

    /** A record whose {@code ApproximateCreationDateTime} is {@code epochSeconds}. */
    private static DynamoDbStreamReader.Record ddbRecordCreatedAt(String sequenceNumber, long epochSeconds) {
        DynamoDbStreamReader.Record record = ddbRecord(sequenceNumber, "active");
        ((ObjectNode) record.awsRecord().path("dynamodb")).put("ApproximateCreationDateTime", epochSeconds);
        return record;
    }

    /** Refuses the one-record payloads a queue target is sent for {@code sequenceNumber}, and takes the rest. */
    private void refuseQueueDeliveriesOf(Pipe pipe, String sequenceNumber) {
        doAnswer(invocation -> {
            if (((String) invocation.getArgument(1)).contains("\"" + sequenceNumber + "\"")) {
                throw new RuntimeException("target refuses " + sequenceNumber);
            }
            return null;
        }).when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));
    }

    /** Fails every delivery whose batch holds the record {@code sequenceNumber}, and lets the others through. */
    private void failDeliveriesOf(Pipe pipe, String sequenceNumber) {
        doAnswer(invocation -> {
            for (JsonNode record : MAPPER.readTree((String) invocation.getArgument(1)).path("Records")) {
                if (sequenceNumber.equals(record.path("dynamodb").path("SequenceNumber").asString())) {
                    throw new RuntimeException("target refuses " + sequenceNumber);
                }
            }
            return null;
        }).when(targetInvoker).invoke(eq(pipe), anyString(), eq("us-east-1"));
    }

    /**
     * A REMOVE record as GetRecords returns it. One that time to live made carries the DynamoDB service
     * identity with the Streams API's capitalised member names, as AWS writes it.
     */
    private static DynamoDbStreamReader.Record ddbRemoval(String sequenceNumber, boolean byTtl) {
        DynamoDbStreamReader.Record record = ddbRecord(sequenceNumber, "expired");
        ObjectNode awsRecord = (ObjectNode) record.awsRecord();
        awsRecord.put("eventName", "REMOVE");
        ObjectNode dynamodb = (ObjectNode) awsRecord.path("dynamodb");
        dynamodb.set("OldImage", dynamodb.remove("NewImage"));
        if (byTtl) {
            awsRecord.putObject("userIdentity").put("PrincipalId", "dynamodb.amazonaws.com").put("Type", "Service");
        }
        return record;
    }

    /** The sequence numbers of each batch the Lambda target was invoked with, in invocation order. */
    private List<List<String>> deliveredSequences(Pipe pipe) throws Exception {
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(targetInvoker, atLeastOnce()).invoke(eq(pipe), payloads.capture(), eq("us-east-1"));
        List<List<String>> batches = new ArrayList<>();
        for (String payload : payloads.getAllValues()) {
            List<String> batch = new ArrayList<>();
            for (JsonNode record : MAPPER.readTree(payload).path("Records")) {
                batch.add(record.path("dynamodb").path("SequenceNumber").asString());
            }
            batches.add(batch);
        }
        return batches;
    }

    private Pipe selfManagedKafkaPipe() throws Exception {
        Pipe pipe = new Pipe();
        pipe.setName("orders-pipe");
        pipe.setArn("arn:aws:pipes:us-east-1:000000000000:pipe/orders-pipe");
        pipe.setSource("smk://broker-1:9092");
        pipe.setTarget("arn:aws:sqs:us-east-1:000000000000:orders-target");
        pipe.setSourceParameters(MAPPER.readTree("""
                {
                  "SelfManagedKafkaParameters": {
                    "TopicName": "orders"
                  },
                  "FilterCriteria": {
                    "Filters": [
                      {"Pattern": "{\\\"value\\\": {\\\"status\\\": [\\\"active\\\"]}}"}
                    ]
                  }
                }
                """));
        return pipe;
    }

    private Pipe nullableSelfManagedKafkaPipe() throws Exception {
        Pipe pipe = new Pipe();
        pipe.setName("nullable-orders-pipe");
        pipe.setArn("arn:aws:pipes:us-east-1:000000000000:pipe/nullable-orders-pipe");
        pipe.setSource("smk://broker-1:9092");
        pipe.setTarget("arn:aws:sqs:us-east-1:000000000000:orders-target");
        pipe.setSourceParameters(MAPPER.readTree("""
                {
                  "SelfManagedKafkaParameters": {
                    "TopicName": "orders"
                  },
                  "FilterCriteria": {
                    "Filters": [
                      {"Pattern": "{\\\"key\\\": [null]}"}
                    ]
                  }
                }
                """));
        return pipe;
    }

    private Pipe lambdaSelfManagedKafkaPipe() throws Exception {
        Pipe pipe = selfManagedKafkaPipe();
        pipe.setTarget("arn:aws:lambda:us-east-1:000000000000:function:orders-target");
        return pipe;
    }

    private static KafkaRecordDto kafkaRecord(String topic, int partition, long offset, byte[] key, byte[] value,
                                              KafkaHeaderDto... headers) {
        return new KafkaRecordDto(topic, partition, offset, System.currentTimeMillis(),
                KafkaRecordDto.DEFAULT_TIMESTAMP_TYPE, key, value, List.of(headers));
    }

    private static long singleOffset(List<KafkaOffsetDto> offsets, String topic, int partition) {
        return offsets.stream()
                .filter(offset -> offset.topic().equals(topic) && offset.partition() == partition)
                .mapToLong(KafkaOffsetDto::offset)
                .findFirst()
                .orElseThrow();
    }

    @Test
    void kinesisStreamNameReadsTheStreamOfAStreamOrConsumerArn() {
        assertEquals("orders", PipesPoller.kinesisStreamName("arn:aws:kinesis:us-east-1:111111111111:stream/orders"));
        assertEquals("orders", PipesPoller.kinesisStreamName(
                "arn:aws-cn:kinesis:cn-north-1:111111111111:stream/orders/consumer/reader:1700000000"));
        assertEquals("orders", PipesPoller.kinesisStreamName("orders"));
    }

    @Test
    void buildKinesisRecordNodes_carriesGuideFields() {
        Pipe pipe = new Pipe();
        pipe.setName("kinesis-pipe");
        pipe.setSource("arn:aws:kinesis:us-east-1:000000000000:stream/orders");
        pipe.setRoleArn("arn:aws:iam::000000000000:role/pipe-role");

        KinesisRecord kr = new KinesisRecord(
                "hello".getBytes(StandardCharsets.UTF_8),
                "partition-1",
                "49545115243490985018280067714973144582180062593244413954",
                Instant.ofEpochMilli(1545084650987L));

        List<ObjectNode> nodes = poller.buildKinesisRecordNodes(List.of(kr), pipe, "shardId-000000000006", "us-east-1");
        assertEquals(1, nodes.size());
        ObjectNode node = nodes.get(0);
        assertEquals("aws:kinesis", node.get("eventSource").asString());
        assertEquals("1.0", node.get("eventVersion").asString());
        assertEquals("shardId-000000000006:49545115243490985018280067714973144582180062593244413954",
                node.get("eventID").asString());
        assertEquals("aws:kinesis:record", node.get("eventName").asString());
        assertEquals("arn:aws:iam::000000000000:role/pipe-role", node.get("invokeIdentityArn").asString());
        assertEquals("us-east-1", node.get("awsRegion").asString());
        assertEquals("arn:aws:kinesis:us-east-1:000000000000:stream/orders", node.get("eventSourceARN").asString());
        assertEquals("1.0", node.get("kinesisSchemaVersion").asString());
        assertEquals("partition-1", node.get("partitionKey").asString());
        assertEquals("49545115243490985018280067714973144582180062593244413954",
                node.get("sequenceNumber").asString());
        assertEquals(Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8)),
                node.get("data").asString());
    }

}
