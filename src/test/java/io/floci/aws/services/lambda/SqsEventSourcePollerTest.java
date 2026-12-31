package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.ScalingConfig;
import io.floci.aws.services.pipes.PipesFilterMatcher;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsEventSourcePollerTest {

    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();
    private SqsEventSourcePoller poller;
    private SqsService sqsService;
    private LambdaExecutorService executorService;
    private LambdaFunctionStore functionStore;
    private LambdaAliasStore aliasStore;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambdaConfig = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambdaConfig);
        when(lambdaConfig.pollIntervalMs()).thenReturn(1000L);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");

        sqsService = mock(SqsService.class);
        executorService = mock(LambdaExecutorService.class);
        functionStore = mock(LambdaFunctionStore.class);
        aliasStore = mock(LambdaAliasStore.class);

        poller = new SqsEventSourcePoller(
                mock(Vertx.class),
                sqsService,
                executorService,
                new LambdaTargetResolver(functionStore, aliasStore),
                mock(EsmStore.class),
                config,
                OBJECT_MAPPER,
                new PipesFilterMatcher(OBJECT_MAPPER)
        );
    }

    @AfterEach
    void tearDown() {
        poller.shutdown();
    }

    @Test
    void buildSqsEventIncludesAllRequiredAttributes() throws Exception {
        AtomicLong clock = new AtomicLong(1000L);
        poller.setClockForTest(clock::get);
        Instant firstReceived = Instant.parse("2026-01-15T10:31:00Z");
        Message msg = new Message();
        msg.setBody("{\"key\":\"value\"}");
        msg.setSentTimestamp(Instant.parse("2026-01-15T10:30:00Z"));
        msg.setFirstReceiveTimestamp(firstReceived);

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:my-queue");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode root = OBJECT_MAPPER.readTree(event);
        JsonNode record = root.get("Records").get(0);
        JsonNode attrs = record.get("attributes");

        assertNotNull(attrs.get("ApproximateReceiveCount"));
        assertNotNull(attrs.get("SentTimestamp"));
        assertNotNull(attrs.get("SenderId"));
        assertNotNull(attrs.get("ApproximateFirstReceiveTimestamp"));

        assertEquals("123456789012", attrs.get("SenderId").asString());
        assertEquals(String.valueOf(Instant.parse("2026-01-15T10:30:00Z").toEpochMilli()),
                attrs.get("SentTimestamp").asString());
        assertEquals(String.valueOf(firstReceived.toEpochMilli()),
                attrs.get("ApproximateFirstReceiveTimestamp").asString());
        assertEquals("aws:sqs", record.get("eventSource").asString());
        assertEquals("arn:aws:sqs:us-east-1:123456789012:my-queue", record.get("eventSourceARN").asString());
        assertEquals("us-east-1", record.get("awsRegion").asString());

        // message with no attributes — messageAttributes must be an empty object, not absent
        assertTrue(record.get("messageAttributes").isObject());
        assertEquals(0, record.get("messageAttributes").size());
        assertNull(record.get("md5OfMessageAttributes"));
    }

    @Test
    void buildSqsEventPopulatesStringMessageAttribute() throws Exception {
        Message msg = new Message();
        msg.setBody("hello");
        msg.setSentTimestamp(Instant.now());

        MessageAttributeValue attr =
                new MessageAttributeValue("red", "String");
        msg.getMessageAttributes().put("color", attr);
        msg.updateMd5OfMessageAttributes();

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:test-queue");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode record = OBJECT_MAPPER.readTree(event).get("Records").get(0);
        JsonNode msgAttrs = record.get("messageAttributes");

        assertTrue(msgAttrs.isObject(), "messageAttributes must be an object");
        assertEquals(1, msgAttrs.size());

        JsonNode color = msgAttrs.get("color");
        assertNotNull(color, "color attribute must be present");
        assertEquals("String", color.get("dataType").asString());
        assertEquals("red",    color.get("stringValue").asString());
        assertNull(color.get("binaryValue"));
        assertTrue(color.get("stringListValues").isArray());
        assertTrue(color.get("binaryListValues").isArray());

        // md5OfMessageAttributes must be propagated to the record
        assertNotNull(record.get("md5OfMessageAttributes"),
                "md5OfMessageAttributes must be present when attributes exist");
    }

    @Test
    void buildSqsEventPopulatesNumberMessageAttribute() throws Exception {
        Message msg = new Message();
        msg.setBody("order");
        msg.setSentTimestamp(Instant.now());

        MessageAttributeValue attr =
                new MessageAttributeValue("42", "Number");
        msg.getMessageAttributes().put("count", attr);

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:num-queue");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode color = OBJECT_MAPPER.readTree(event)
                .get("Records").get(0).get("messageAttributes").get("count");

        assertEquals("Number", color.get("dataType").asString());
        assertEquals("42",     color.get("stringValue").asString());
    }

    @Test
    void buildSqsEventPopulatesBinaryMessageAttribute() throws Exception {
        Message msg = new Message();
        msg.setBody("bin");
        msg.setSentTimestamp(Instant.now());

        byte[] raw = {1, 2, 3};
        MessageAttributeValue attr =
                new MessageAttributeValue(raw, "Binary");
        msg.getMessageAttributes().put("data", attr);

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:bin-queue");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode data = OBJECT_MAPPER.readTree(event)
                .get("Records").get(0).get("messageAttributes").get("data");

        assertEquals("Binary", data.get("dataType").asString());
        assertNull(data.get("stringValue"));
        assertEquals(
                Base64.getEncoder().encodeToString(raw),
                data.get("binaryValue").asString());
    }

    @Test
    void buildSqsEventHandlesMultipleAttributesAcrossMultipleMessages() throws Exception {
        MessageAttributeValue a1 =
                new MessageAttributeValue("v1", "String");
        MessageAttributeValue a2 =
                new MessageAttributeValue("v2", "String");

        Message msg1 = new Message();
        msg1.setBody("m1");
        msg1.setSentTimestamp(Instant.now());
        msg1.getMessageAttributes().put("attr1", a1);

        Message msg2 = new Message();
        msg2.setBody("m2");
        msg2.setSentTimestamp(Instant.now());
        msg2.getMessageAttributes().put("attr2", a2);

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:multi-queue");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg1, msg2), esm);
        JsonNode records = OBJECT_MAPPER.readTree(event).get("Records");

        assertEquals("v1", records.get(0).get("messageAttributes").get("attr1").get("stringValue").asString());
        assertEquals("v2", records.get(1).get("messageAttributes").get("attr2").get("stringValue").asString());
    }

    @Test
    void buildSqsEventIncludesFifoSystemAttributes() throws Exception {
        Message msg = new Message();
        msg.setBody("hello-fifo");
        msg.setSentTimestamp(Instant.parse("2026-01-15T10:30:00Z"));
        msg.setMessageGroupId("groupA");
        msg.setSequenceNumber(27);
        msg.setMessageDeduplicationId("6e809cbda0732ac4845916a59016f954");
        msg.setDeadLetterQueueSourceArn("arn:aws:sqs:us-east-1:123456789012:origin.fifo");

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:my-queue.fifo");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode attrs = OBJECT_MAPPER.readTree(event).get("Records").get(0).get("attributes");

        assertEquals("groupA", attrs.get("MessageGroupId").asString());
        assertEquals("27", attrs.get("SequenceNumber").asString());
        assertEquals("6e809cbda0732ac4845916a59016f954",
                attrs.get("MessageDeduplicationId").asString());
        assertEquals("arn:aws:sqs:us-east-1:123456789012:origin.fifo",
                attrs.get("DeadLetterQueueSourceArn").asString());
    }

    @Test
    void buildSqsEventOmitsFifoSystemAttributesForStandardQueueMessages() throws Exception {
        Message msg = new Message();
        msg.setBody("hello");
        msg.setSentTimestamp(Instant.parse("2026-01-15T10:30:00Z"));

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:123456789012:my-queue");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode attrs = OBJECT_MAPPER.readTree(event).get("Records").get(0).get("attributes");

        assertNull(attrs.get("MessageGroupId"));
        assertNull(attrs.get("SequenceNumber"));
        assertNull(attrs.get("MessageDeduplicationId"));
        assertNull(attrs.get("DeadLetterQueueSourceArn"));
    }

    @Test
    void buildSqsEventUsesDefaultAccountWhenArnParsingFails() throws Exception {
        Message msg = new Message();
        msg.setBody("test");
        msg.setSentTimestamp(Instant.now());

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("invalid-arn");
        esm.setRegion("us-east-1");

        String event = poller.buildSqsEvent(List.of(msg), esm);
        JsonNode root = OBJECT_MAPPER.readTree(event);
        JsonNode attrs = root.get("Records").get(0).get("attributes");

        assertEquals("000000000000", attrs.get("SenderId").asString());
    }

    private EventSourceMapping esm() {
        EventSourceMapping esm = new EventSourceMapping();
        esm.setUuid("esm-uuid");
        esm.setAccountId("000000000000");
        esm.setRegion("us-east-1");
        esm.setFunctionName("throwfn");
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:000000000000:esm-src");
        esm.setQueueUrl("http://localhost:4566/000000000000/esm-src");
        esm.setBatchSize(1);
        return esm;
    }

    private Message message(String id) {
        Message msg = new Message();
        msg.setMessageId(id);
        msg.setReceiptHandle("rh-" + id);
        msg.setBody("body-" + id);
        msg.setSentTimestamp(Instant.now());
        msg.setFirstReceiveTimestamp(Instant.now());
        return msg;
    }

    @Test
    void failedInvocationReturnsMessagesToQueueUsingQueueVisibilityTimeout() {
        EventSourceMapping esm = esm();
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("throwfn");
        fn.setTimeout(10);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn"))
                .thenReturn(Optional.of(fn));

        Message msg = message("m1");
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg));
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of("VisibilityTimeout", "2"));

        InvokeResult failure = new InvokeResult();
        failure.setFunctionError("Handled");
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(failure);

        awaitPoll(poller.pollAndInvoke(esm));

        // The failed message must be made visible again after the queue's own visibility
        // timeout (2s here) so the next poll re-receives it and the queue's RedrivePolicy
        // can move it to the DLQ — rather than staying in-flight for fn.timeout + 30s.
        verify(sqsService).changeMessageVisibilityIfUnchanged(esm.getQueueUrl(), "rh-m1", null, 2, "us-east-1");
        verify(sqsService, never()).deleteMessage(any(), any(), any());
    }

    @Test
    void versionQualifiedMappingInvokesThatVersion() {
        EventSourceMapping esm = esm();
        esm.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:throwfn:1");
        stubThrowFn();
        LambdaFunction version1 = new LambdaFunction();
        version1.setFunctionName("throwfn");
        version1.setVersion("1");
        version1.setTimeout(10);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn", "1"))
                .thenReturn(Optional.of(version1));
        stubReceive(esm, List.of(message("m1")));
        when(executorService.invoke(any(LambdaFunction.class), any(byte[].class), eq(InvocationType.RequestResponse), eq(0), eq("1")))
                .thenReturn(new InvokeResult());

        awaitPoll(poller.pollAndInvoke(esm));

        verify(executorService).invoke(eq(version1), any(byte[].class), eq(InvocationType.RequestResponse), eq(0), eq("1"));
    }

    @Test
    void aliasQualifiedMappingInvokesTheAliasVersion() {
        EventSourceMapping esm = esm();
        esm.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:throwfn:live");
        stubThrowFn();
        LambdaAlias alias = new LambdaAlias();
        alias.setName("live");
        alias.setFunctionName("throwfn");
        alias.setFunctionVersion("2");
        when(aliasStore.getForAccount("000000000000", "us-east-1", "throwfn", "live"))
                .thenReturn(Optional.of(alias));
        LambdaFunction version2 = new LambdaFunction();
        version2.setFunctionName("throwfn");
        version2.setVersion("2");
        version2.setTimeout(10);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn", "2"))
                .thenReturn(Optional.of(version2));
        stubReceive(esm, List.of(message("m1")));
        when(executorService.invoke(any(LambdaFunction.class), any(byte[].class), eq(InvocationType.RequestResponse), eq(0), eq("live")))
                .thenReturn(new InvokeResult());

        awaitPoll(poller.pollAndInvoke(esm));

        verify(executorService).invoke(eq(version2), any(byte[].class), eq(InvocationType.RequestResponse), eq(0), eq("live"));
    }

    @Test
    void failedInvocationFallsBackToDefaultVisibilityWhenQueueHasNone() {
        EventSourceMapping esm = esm();
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("throwfn");
        fn.setTimeout(10);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn"))
                .thenReturn(Optional.of(fn));

        Message msg = message("m1");
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg));
        // Queue reports no VisibilityTimeout attribute.
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of());

        InvokeResult failure = new InvokeResult();
        failure.setFunctionError("Handled");
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(failure);

        awaitPoll(poller.pollAndInvoke(esm));

        // Falls back to the AWS default of 30s rather than 0 (which would spin a tight retry loop).
        verify(sqsService).changeMessageVisibilityIfUnchanged(esm.getQueueUrl(), "rh-m1", null, 30, "us-east-1");
    }

    @Test
    void successfulInvocationDeletesMessagesAndDoesNotResetVisibility() {
        EventSourceMapping esm = esm();
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("throwfn");
        fn.setTimeout(10);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn"))
                .thenReturn(Optional.of(fn));

        Message msg = message("m1");
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg));

        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService, never()).changeMessageVisibilityIfUnchanged(any(), any(), any(), anyInt(), any());
    }

    @Test
    void firstReceiveTimestampRemainsStableAcrossRetries() throws Exception {
        AtomicLong clock = new AtomicLong(1000L);
        poller.setClockForTest(clock::get);
        Instant firstReceived = Instant.parse("2026-01-15T10:31:00Z");
        Message msg = new Message();
        msg.setBody("retry-body");
        msg.setSentTimestamp(Instant.parse("2026-01-15T10:30:00Z"));
        msg.setFirstReceiveTimestamp(firstReceived);
        msg.setReceiveCount(3);

        EventSourceMapping esm = new EventSourceMapping();
        esm.setEventSourceArn("arn:aws:sqs:us-east-1:000000000000:test-queue");
        esm.setRegion("us-east-1");

        String firstCall = poller.buildSqsEvent(List.of(msg), esm);
        clock.addAndGet(10L);
        String secondCall = poller.buildSqsEvent(List.of(msg), esm);

        JsonNode firstTs = OBJECT_MAPPER.readTree(firstCall)
                .get("Records").get(0).get("attributes").get("ApproximateFirstReceiveTimestamp");
        JsonNode secondTs = OBJECT_MAPPER.readTree(secondCall)
                .get("Records").get(0).get("attributes").get("ApproximateFirstReceiveTimestamp");

        assertEquals(String.valueOf(firstReceived.toEpochMilli()), firstTs.asString());
        assertEquals(firstTs.asString(), secondTs.asString(),
                "ApproximateFirstReceiveTimestamp must not change between retries");
    }

    @Test
    void missingFirstReceiveTimestampUsesPollerClock() throws Exception {
        AtomicLong clock = new AtomicLong(1000L);
        poller.setClockForTest(clock::get);
        Message msg = message("clock-fallback");
        msg.setFirstReceiveTimestamp(null);

        JsonNode first = OBJECT_MAPPER.readTree(poller.buildSqsEvent(List.of(msg), esm()));
        clock.addAndGet(10L);
        JsonNode second = OBJECT_MAPPER.readTree(poller.buildSqsEvent(List.of(msg), esm()));

        assertEquals("1000", first.at("/Records/0/attributes/ApproximateFirstReceiveTimestamp").asString());
        assertEquals("1010", second.at("/Records/0/attributes/ApproximateFirstReceiveTimestamp").asString());
        assertNull(msg.getFirstReceiveTimestamp());
    }

    // ──────────────────────────── FilterCriteria ────────────────────────────

    private EventSourceMapping esmWithFilter(int batchSize, String... patterns) {
        EventSourceMapping esm = esm();
        esm.setBatchSize(batchSize);
        if (patterns.length > 0) {
            EventSourceMapping.FilterCriteria fc = new EventSourceMapping.FilterCriteria();
            List<EventSourceMapping.Filter> filters = new ArrayList<>();
            for (String p : patterns) {
                EventSourceMapping.Filter f = new EventSourceMapping.Filter();
                f.setPattern(p);
                filters.add(f);
            }
            fc.setFilters(filters);
            esm.setFilterCriteria(fc);
        }
        return esm;
    }

    private Message msgBody(String id, String body) {
        Message m = new Message();
        m.setMessageId(id);
        m.setReceiptHandle("rh-" + id);
        m.setBody(body);
        m.setSentTimestamp(Instant.now());
        m.setFirstReceiveTimestamp(Instant.now());
        return m;
    }

    private LambdaFunction stubThrowFn() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("throwfn");
        fn.setTimeout(10);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn")).thenReturn(Optional.of(fn));
        return fn;
    }

    @Test
    void largeBatchesUseLegalReceiveCountsAndStillDeliverTheWholeBatch() throws Exception {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setBatchSize(25);
        esm.setMaximumBatchingWindowInSeconds(300);
        poller.setClockForTest(() -> 0L);
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            messages.add(message("large-" + i));
        }
        AtomicInteger position = new AtomicInteger();
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenAnswer(call -> {
                    int count = call.getArgument(1);
                    assertTrue(count >= 1 && count <= 10);
                    int start = position.getAndAdd(count);
                    return messages.subList(start, Math.min(start + count, messages.size()));
                });
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());
        for (int i = 0; i < 3; i++) {
            awaitPoll(poller.pollAndInvoke(esm));
        }
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(executorService).invoke(eq(fn), payload.capture(), eq(InvocationType.RequestResponse));
        assertEquals(25, OBJECT_MAPPER.readTree(payload.getValue()).path("Records").size());
    }

    private void stubReceive(EventSourceMapping esm, List<Message> messages) {
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(messages);
    }

    private static void awaitPoll(Future<?> poll) {
        try {
            poll.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the poll", ie);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("poll did not complete", e);
        }
    }

    @Test
    void maximumConcurrencyCapsTheInvocationsOneMappingRunsAtOnce() throws Exception {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setScalingConfig(new ScalingConfig(2));
        stubQueue(esm, "m1", "m2", "m3", "m4");
        BlockingInvocations invocations = new BlockingInvocations(fn);
        poller.startPolling(esm);

        Future<?> firstTick = poller.pollAndInvoke(esm);
        invocations.awaitStarted(2);
        // Both slots are taken, so a later tick leaves the other messages on the queue.
        awaitPoll(poller.pollAndInvoke(esm));
        assertEquals(2, invocations.started.get());
        verify(sqsService, times(2)).receiveMessage(any(), anyInt(), anyInt(), anyInt(), any());

        invocations.release.countDown();
        // The tick's future covers both of its batches, so their deletes are done once it is.
        awaitPoll(firstTick);
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");

        awaitPoll(poller.pollAndInvoke(esm));
        assertEquals(4, invocations.started.get());
        verify(sqsService, times(4)).receiveMessage(any(), anyInt(), anyInt(), anyInt(), any());
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m3", "us-east-1");
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m4", "us-east-1");
        assertEquals(2, invocations.mostAtOnce.get());
    }

    @Test
    void aMappingWithoutMaximumConcurrencyInvokesOneBatchAtATime() throws Exception {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        stubQueue(esm, "m1", "m2");
        BlockingInvocations invocations = new BlockingInvocations(fn);
        poller.startPolling(esm);

        Future<?> firstTick = poller.pollAndInvoke(esm);
        invocations.awaitStarted(1);
        // The one slot is taken, so a later tick receives nothing.
        awaitPoll(poller.pollAndInvoke(esm));
        assertEquals(1, invocations.started.get());
        verify(sqsService, times(1)).receiveMessage(any(), anyInt(), anyInt(), anyInt(), any());

        invocations.release.countDown();
        awaitPoll(firstTick);
        awaitPoll(poller.pollAndInvoke(esm));
        assertEquals(2, invocations.started.get());
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        assertEquals(1, invocations.mostAtOnce.get());
    }

    @Test
    void oneTickInvokesNoMoreBatchesThanMaximumConcurrency() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setScalingConfig(new ScalingConfig(2));
        stubQueue(esm, "m1", "m2", "m3", "m4");
        // A throttled invocation ends at once. Were its slot refilled in the same tick, the whole
        // queue would be received, and counted towards maxReceiveCount, without being processed.
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenThrow(new AwsException("TooManyRequestsException", "Rate Exceeded.", 429));
        poller.startPolling(esm);

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService, times(2)).receiveMessage(any(), anyInt(), anyInt(), anyInt(), any());
    }

    @Test
    void aMappingStoppedDuringATickReceivesNoFurtherBatch() {
        stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setScalingConfig(new ScalingConfig(5));
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenAnswer(inv -> {
                    poller.stopPolling(esm.getUuid());
                    return List.of(message("m1"));
                });
        when(executorService.invoke(any(LambdaFunction.class), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());
        poller.startPolling(esm);

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService, times(1)).receiveMessage(any(), anyInt(), anyInt(), anyInt(), any());
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
    }

    /** Hands out one message per receive, then nothing, as a queue with a batch size of 1 does. */
    private void stubQueue(EventSourceMapping esm, String... messageIds) {
        Queue<String> queue = new ConcurrentLinkedQueue<>(List.of(messageIds));
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenAnswer(inv -> {
                    String id = queue.poll();
                    return id == null ? List.of() : List.of(message(id));
                });
    }

    /** Invocations that run until released, with the most that ever ran at once. */
    private final class BlockingInvocations {
        private final AtomicInteger started = new AtomicInteger();
        private final Semaphore startSignals = new Semaphore(0);
        private final AtomicInteger running = new AtomicInteger();
        private final AtomicInteger mostAtOnce = new AtomicInteger();
        private final CountDownLatch release = new CountDownLatch(1);

        private BlockingInvocations(LambdaFunction fn) {
            when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                    .thenAnswer(inv -> {
                        mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
                        started.incrementAndGet();
                        startSignals.release();
                        try {
                            assertTrue(release.await(5, TimeUnit.SECONDS), "the test never released the invocation");
                            return new InvokeResult();
                        } finally {
                            running.decrementAndGet();
                        }
                    });
        }

        private void awaitStarted(int count) throws InterruptedException {
            assertTrue(startSignals.tryAcquire(count, 5, TimeUnit.SECONDS),
                    "expected " + count + " invocations to start, saw " + started.get());
        }
    }

    @Test
    void aSuccessfulBatchDeletesWithTheReceiptItWasReceivedUnder() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        Message msg = message("m1");
        stubReceive(esm, List.of(msg));
        // A later receive of the same message, while this invocation still runs, replaces the handle
        // on the queue's live instance. The earlier batch must not delete that newer delivery.
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(inv -> {
                    msg.setReceiptHandle("rh-m1-received-again");
                    return new InvokeResult();
                });

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService, never()).deleteMessage(esm.getQueueUrl(), "rh-m1-received-again", "us-east-1");
    }

    @Test
    void batchingWindowHoldsUnderfilledBatchUntilTheWindowElapses() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setBatchSize(2);
        esm.setMaximumBatchingWindowInSeconds(5);

        AtomicLong now = new AtomicLong(0);
        poller.setClockForTest(now::get);

        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(message("m1")))
                .thenReturn(List.of());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());

        // Polls inside the window buffer the record without invoking. Each poll finishes before
        // the clock moves, so the window starts at 0 however long the poll thread takes to run.
        for (int i = 0; i < 4; i++) {
            awaitPoll(poller.pollAndInvoke(esm));
            now.addAndGet(1000); // reaches 4s, short of the 5s window
        }
        verify(sqsService, atLeast(1))
                .receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1"));
        verify(executorService, never()).invoke(any(), any(), any());
        verify(sqsService, never()).deleteMessage(any(), any(), any());

        // Once the window elapses the buffered record is delivered.
        now.set(5000);
        awaitPoll(poller.pollAndInvoke(esm));
        verify(executorService).invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse));
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
    }

    @Test
    void batchingWindowFlushesEarlyOnceTheBatchIsFull() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setBatchSize(2);
        esm.setMaximumBatchingWindowInSeconds(30);

        poller.setClockForTest(() -> 0L); // the window never expires on its own

        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(message("m1")))
                .thenReturn(List.of(message("m2")))
                .thenReturn(List.of());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());

        awaitPoll(poller.pollAndInvoke(esm));
        awaitPoll(poller.pollAndInvoke(esm));
        verify(executorService).invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse));

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
    }

    @Test
    void batchingWindowVisibilityTimeoutCoversTheWindowPlusFunctionTimeout() {
        EventSourceMapping esm = esm();
        esm.setMaximumBatchingWindowInSeconds(60);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("throwfn");
        fn.setTimeout(120);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn"))
                .thenReturn(Optional.of(fn));
        poller.setClockForTest(() -> 0L);
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of());

        awaitPoll(poller.pollAndInvoke(esm));

        ArgumentCaptor<Integer> visibility = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService).receiveMessage(
                eq(esm.getQueueUrl()), anyInt(), visibility.capture(), anyInt(), eq("us-east-1"));
        // held up to 60s buffered, then up to 120s executing, plus AWS's 30s margin
        assertEquals(120 + 60 + 30, visibility.getValue());
    }

    @Test
    void visibilityTimeoutAlsoCoversTheInitBudget() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambdaConfig = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambdaConfig);
        when(lambdaConfig.pollIntervalMs()).thenReturn(1000L);
        when(lambdaConfig.initTimeoutSeconds()).thenReturn(120);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        poller.shutdown();
        poller = new SqsEventSourcePoller(mock(Vertx.class), sqsService,
                executorService, new LambdaTargetResolver(functionStore, aliasStore), mock(EsmStore.class),
                config, OBJECT_MAPPER, new PipesFilterMatcher(OBJECT_MAPPER));
        EventSourceMapping esm = esm();
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("throwfn");
        fn.setTimeout(3);
        when(functionStore.getForAccount("000000000000", "us-east-1", "throwfn"))
                .thenReturn(Optional.of(fn));
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of());

        awaitPoll(poller.pollAndInvoke(esm));

        ArgumentCaptor<Integer> visibility = ArgumentCaptor.forClass(Integer.class);
        verify(sqsService).receiveMessage(
                eq(esm.getQueueUrl()), anyInt(), visibility.capture(), anyInt(), eq("us-east-1"));
        // up to 120s for a cold runtime to request the invocation, then 3s executing, plus the 30s margin
        assertEquals(3 + 120 + 30, visibility.getValue());
    }

    @Test
    void turningTheBatchingWindowOffDeliversAnAlreadyBufferedBatch() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setBatchSize(10);
        esm.setMaximumBatchingWindowInSeconds(300);
        poller.setClockForTest(() -> 0L); // the window never elapses on its own

        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(message("m1")))
                .thenReturn(List.of());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());

        // Poll once with the window open: the record is buffered, not delivered.
        awaitPoll(poller.pollAndInvoke(esm));
        verify(sqsService)
                .receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1"));
        verify(executorService, never()).invoke(any(), any(), any());

        // Window turned off: the next poll must flush the stranded batch instead of ignoring it.
        esm.setMaximumBatchingWindowInSeconds(0);
        awaitPoll(poller.pollAndInvoke(esm));
        verify(executorService).invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse));
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
    }

    private static final String BODY_PATTERN = "{\"body\":{\"type\":[\"order\"]}}";

    @Test
    void filterDeletesNonMatchingAndInvokesMatchedOnly() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esmWithFilter(10, BODY_PATTERN);
        Message m1 = msgBody("m1", "{\"type\":\"order\"}");
        Message m2 = msgBody("m2", "{\"type\":\"refund\"}");
        stubReceive(esm, List.of(m1, m2));
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());

        awaitPoll(poller.pollAndInvoke(esm));

        // Non-matching m2 is deleted immediately (consumed, per AWS SQS filtering).
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        // Only m1 is delivered to the function.
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(executorService).invoke(eq(fn), payload.capture(), eq(InvocationType.RequestResponse));
        try {
            JsonNode records = OBJECT_MAPPER.readTree(payload.getValue()).get("Records");
            assertEquals(1, records.size());
            assertEquals("m1", records.get(0).get("messageId").asString());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        // m1 deleted after successful invoke; nothing returned to the queue.
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService, never()).changeMessageVisibilityIfUnchanged(any(), any(), any(), anyInt(), any());
    }

    @Test
    void fullyFilteredBatchDeletesAllWithoutInvoking() {
        stubThrowFn();
        EventSourceMapping esm = esmWithFilter(10, BODY_PATTERN);
        Message m1 = msgBody("m1", "{\"type\":\"refund\"}");
        Message m2 = msgBody("m2", "{\"type\":\"chargeback\"}");
        stubReceive(esm, List.of(m1, m2));

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        verify(executorService, never()).invoke(any(), any(byte[].class), any());
    }

    @Test
    void invokeErrorStillConsumesFilteredOutButReturnsMatched() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esmWithFilter(10, BODY_PATTERN);
        Message m1 = msgBody("m1", "{\"type\":\"order\"}");   // matches
        Message m2 = msgBody("m2", "{\"type\":\"refund\"}");  // filtered out
        stubReceive(esm, List.of(m1, m2));
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of("VisibilityTimeout", "5"));
        InvokeResult err = new InvokeResult();
        err.setFunctionError("Handled");
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(err);

        awaitPoll(poller.pollAndInvoke(esm));

        // Filtered-out m2 is consumed (deleted) regardless of the invoke outcome.
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        // Matched m1 failed → returned to the queue (visibility reset), NOT deleted.
        verify(sqsService).changeMessageVisibilityIfUnchanged(esm.getQueueUrl(), "rh-m1", null, 5, "us-east-1");
        verify(sqsService, never()).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
    }

    @Test
    void batchItemFailureIdOfFilteredMessageIsInert() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esmWithFilter(10, BODY_PATTERN);
        esm.setFunctionResponseTypes(List.of("ReportBatchItemFailures"));
        Message m1 = msgBody("m1", "{\"type\":\"order\"}");   // matches, delivered
        Message m2 = msgBody("m2", "{\"type\":\"refund\"}");  // filtered out, deleted pre-invoke
        stubReceive(esm, List.of(m1, m2));
        // Function (defensively) reports the already-filtered id m2 as failed.
        InvokeResult result = new InvokeResult();
        result.setPayload("{\"batchItemFailures\":[{\"itemIdentifier\":\"m2\"}]}".getBytes());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(result);

        awaitPoll(poller.pollAndInvoke(esm));

        // m1 (delivered, not reported failed) is deleted post-success; m2 was deleted once as filtered-out.
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        // The stale failure id does not cause a second delete or a visibility reset.
        verify(sqsService, never()).changeMessageVisibilityIfUnchanged(any(), any(), any(), anyInt(), any());
    }

    @Test
    void nonJsonBodyDroppedByObjectPattern() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esmWithFilter(10, BODY_PATTERN);
        Message m1 = msgBody("m1", "not json");                 // dropped by object pattern
        Message m2 = msgBody("m2", "{\"type\":\"order\"}");      // matches
        stubReceive(esm, List.of(m1, m2));
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult());

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(executorService).invoke(eq(fn), payload.capture(), eq(InvocationType.RequestResponse));
        try {
            JsonNode records = OBJECT_MAPPER.readTree(payload.getValue()).get("Records");
            assertEquals(1, records.size());
            assertEquals("m2", records.get(0).get("messageId").asString());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ───────────────────────── ReportBatchItemFailures ─────────────────────────

    /** Delivers m1 and m2 to a ReportBatchItemFailures mapping whose function returns {@code payload}. */
    private EventSourceMapping pollReportingBatch(String payload) {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setBatchSize(2);
        esm.setFunctionResponseTypes(List.of("ReportBatchItemFailures"));
        stubReceive(esm, List.of(message("m1"), message("m2")));
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of("VisibilityTimeout", "2"));
        InvokeResult result = new InvokeResult();
        result.setPayload(payload.getBytes());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(result);

        awaitPoll(poller.pollAndInvoke(esm));
        return esm;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"batchItemFailures\":[{\"itemIdentifier\":\"\"}]}",
            "{\"batchItemFailures\":[{\"itemIdentifier\":null}]}",
            "{\"batchItemFailures\":[{\"itemIdentifier\":\"unknown\"}]}",
            "{\"batchItemFailures\":[{\"wrongKey\":\"m1\"}]}",
            "{\"batchItemFailures\":\"invalid\"}",
            "not json",
    })
    void malformedBatchItemFailuresResponseFailsWholeBatch(String payload) {
        EventSourceMapping esm = pollReportingBatch(payload);

        // AWS treats these as a complete failure: nothing is deleted, every delivered
        // message goes back to the queue for retry/redrive.
        verify(sqsService).changeMessageVisibilityIfUnchanged(esm.getQueueUrl(), "rh-m1", null, 2, "us-east-1");
        verify(sqsService).changeMessageVisibilityIfUnchanged(esm.getQueueUrl(), "rh-m2", null, 2, "us-east-1");
        verify(sqsService, never()).deleteMessage(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"batchItemFailures\":[]}",
            "{\"batchItemFailures\":null}",
            "{}",
            "null",
    })
    void emptyOrNullBatchItemFailuresResponseDeletesWholeBatch(String payload) {
        EventSourceMapping esm = pollReportingBatch(payload);

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        verify(sqsService, never()).changeMessageVisibilityIfUnchanged(any(), any(), any(), anyInt(), any());
    }

    @Test
    void validPartialBatchFailureRetriesOnlyReportedMessage() {
        EventSourceMapping esm = pollReportingBatch("{\"batchItemFailures\":[{\"itemIdentifier\":\"m2\"}]}");

        verify(sqsService).deleteMessage(esm.getQueueUrl(), "rh-m1", "us-east-1");
        verify(sqsService).changeMessageVisibilityIfUnchanged(esm.getQueueUrl(), "rh-m2", null, 2, "us-east-1");
        verify(sqsService, never()).deleteMessage(esm.getQueueUrl(), "rh-m2", "us-east-1");
        verify(sqsService, never()).changeMessageVisibilityIfUnchanged(eq(esm.getQueueUrl()), eq("rh-m1"), any(), anyInt(), any());
    }

    @Test
    void partialBatchFailure_functionChangedVisibility_returnsTheMessageAgainstItsReceiveTimeVisibility() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setFunctionResponseTypes(List.of("ReportBatchItemFailures"));
        Instant setByReceive = Instant.parse("2026-01-15T10:31:00Z");
        Message msg = message("m1");
        msg.setVisibleAt(setByReceive);
        stubReceive(esm, List.of(msg));
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of("VisibilityTimeout", "2"));
        InvokeResult result = new InvokeResult();
        result.setPayload("{\"batchItemFailures\":[{\"itemIdentifier\":\"m1\"}]}".getBytes());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    // The received message is the queue's live instance, so a ChangeMessageVisibility
                    // call the function makes shows up on it.
                    msg.setVisibleAt(setByReceive.plusSeconds(5));
                    return result;
                });

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).changeMessageVisibilityIfUnchanged(
                esm.getQueueUrl(), "rh-m1", setByReceive, 2, "us-east-1");
        verify(sqsService, never()).changeMessageVisibility(any(), any(), anyInt(), any());
        verify(sqsService, never()).deleteMessage(any(), any(), any());
    }

    @Test
    void batchingWindow_failedMessage_isReturnedAgainstTheVisibilityItsReceiveSet() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setBatchSize(2);
        esm.setMaximumBatchingWindowInSeconds(5);
        AtomicLong now = new AtomicLong(0);
        poller.setClockForTest(now::get);
        Instant setByReceive = Instant.parse("2026-01-15T10:31:00Z");
        Message msg = message("m1");
        msg.setVisibleAt(setByReceive);
        when(sqsService.receiveMessage(eq(esm.getQueueUrl()), anyInt(), anyInt(), anyInt(), eq("us-east-1")))
                .thenReturn(List.of(msg))
                .thenReturn(List.of());
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of("VisibilityTimeout", "2"));
        InvokeResult failure = new InvokeResult();
        failure.setFunctionError("Handled");
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    msg.setVisibleAt(setByReceive.plusSeconds(5));
                    return failure;
                });

        awaitPoll(poller.pollAndInvoke(esm));
        verify(executorService, never()).invoke(any(), any(), any());
        now.set(5000);
        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).changeMessageVisibilityIfUnchanged(
                esm.getQueueUrl(), "rh-m1", setByReceive, 2, "us-east-1");
    }

    @Test
    void partialBatchFailure_messageReceivedAgainDuringInvocation_returnsItWithTheOriginalReceipt() {
        LambdaFunction fn = stubThrowFn();
        EventSourceMapping esm = esm();
        esm.setFunctionResponseTypes(List.of("ReportBatchItemFailures"));
        Instant setByReceive = Instant.parse("2026-01-15T10:31:00Z");
        Message msg = message("m1");
        msg.setVisibleAt(setByReceive);
        stubReceive(esm, List.of(msg));
        when(sqsService.getQueueAttributes(eq(esm.getQueueUrl()), any(), eq("us-east-1")))
                .thenReturn(Map.of("VisibilityTimeout", "2"));
        InvokeResult result = new InvokeResult();
        result.setPayload("{\"batchItemFailures\":[{\"itemIdentifier\":\"m1\"}]}".getBytes());
        when(executorService.invoke(eq(fn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    // Another consumer receives the message once the function's short visibility
                    // runs out, which gives the queue's live instance a new handle and visibility.
                    msg.setReceiptHandle("rh-m1-second");
                    msg.setVisibleAt(setByReceive.plusSeconds(30));
                    return result;
                });

        awaitPoll(poller.pollAndInvoke(esm));

        verify(sqsService).changeMessageVisibilityIfUnchanged(
                esm.getQueueUrl(), "rh-m1", setByReceive, 2, "us-east-1");
        verify(sqsService, never()).changeMessageVisibilityIfUnchanged(
                eq(esm.getQueueUrl()), eq("rh-m1-second"), any(), anyInt(), any());
    }
}
