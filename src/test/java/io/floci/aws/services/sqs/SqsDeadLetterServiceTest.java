package io.floci.aws.services.sqs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SqsFifoQueues;
import io.floci.aws.testing.SqsMoveTasks;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a consumer reads of a message a redrive policy moved to a dead-letter queue. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsDeadLetterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String COUNT = "ApproximateReceiveCount";
    private static final String SOURCE = "DeadLetterQueueSourceArn";
    private static final String DEDUPLICATION_ID = "MessageDeduplicationId";
    private static final Map<String, String> CONTENT_BASED = Map.of("ContentBasedDeduplication", "true");
    private static final Map<String, String> HIGH_THROUGHPUT =
            Map.of("DeduplicationScope", "messageGroup", "FifoThroughputLimit", "perMessageGroupId");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The two ways to send ReceiveMessage, each answering the system attributes of the messages it received. */
    private enum Protocol {
        QUERY {
            @Override
            List<Map<String, String>> receive(SqsService sqs, String url, String namesParameter, String name) {
                MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
                request.putSingle("QueueUrl", url);
                request.putSingle("VisibilityTimeout", "0");
                request.putSingle(namesParameter + "Name.1", name);
                String response = (String) new SqsQueryHandler(sqs).handle("ReceiveMessage", request, REGION).getEntity();
                return XmlParser.extractPairsPerGroup(response, "Message", "Attribute", "Name", "Value");
            }
        },
        JSON {
            @Override
            List<Map<String, String>> receive(SqsService sqs, String url, String namesParameter, String name)
                    throws Exception {
                ObjectNode request = MAPPER.createObjectNode().put("QueueUrl", url).put("VisibilityTimeout", 0);
                request.putArray(namesParameter + "Names").add(name);
                JsonNode response = (JsonNode) new SqsJsonHandler(sqs, MAPPER)
                        .handle("ReceiveMessage", request, REGION).getEntity();
                return response.path("Messages").valueStream()
                        .map(message -> MAPPER.convertValue(message.path("Attributes"),
                                new TypeReference<Map<String, String>>() {}))
                        .toList();
            }
        };

        /** {@code namesParameter} is {@code MessageSystemAttribute}, or {@code Attribute} for the older parameter. */
        abstract List<Map<String, String>> receive(SqsService sqs, String url, String namesParameter, String name)
                throws Exception;

        List<Map<String, String>> receive(SqsService sqs, String url) throws Exception {
            return receive(sqs, url, "MessageSystemAttribute", "All");
        }
    }

    private MutableClock clock;
    private SqsService sqs;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        sqs = SqsServiceFactory.createInMemory(
                "http://localhost:4566", new RegionResolver(REGION, "000000000000"), clock);
    }

    @ParameterizedTest
    @CsvSource({"QUERY,false,1", "QUERY,true,2", "JSON,false,2", "JSON,true,1"})
    void theFirstReadOfADeadLetteredMessageCountsOneMoreThanTheSourceDeliveredAndNamesTheSource(
            Protocol protocol, boolean fifo, int maxReceiveCount) throws Exception {
        String dlq = createQueue("dlq", fifo, Map.of());
        String source = createSource("source", fifo, dlq, maxReceiveCount);
        send(source, fifo);

        for (int receive = 1; receive <= maxReceiveCount; receive++) {
            assertRead(protocol, source, receive, null);
        }
        assertEquals(List.of(), protocol.receive(sqs, source));

        assertRead(protocol, dlq, maxReceiveCount + 1, source);
        assertRead(protocol, dlq, maxReceiveCount + 2, source);
    }

    @ParameterizedTest
    @CsvSource({"QUERY,MessageSystemAttribute", "QUERY,Attribute", "JSON,MessageSystemAttribute", "JSON,Attribute"})
    void theSourceIsReturnedOnlyWhenAskedFor(Protocol protocol, String namesParameter) throws Exception {
        DeadLettered moved = deadLetterNewMessage(false);
        String dlq = moved.dlqUrl();
        String sourceArn = arn(moved.sourceUrl());

        assertEquals(List.of(Map.of(SOURCE, sourceArn)), protocol.receive(sqs, dlq, namesParameter, SOURCE));
        assertEquals(sourceArn, protocol.receive(sqs, dlq, namesParameter, "All").getFirst().get(SOURCE));
        assertEquals(List.of(Map.of(COUNT, "4")), protocol.receive(sqs, dlq, namesParameter, COUNT));
    }

    @ParameterizedTest
    @EnumSource(Protocol.class)
    void aMessageSentStraightToTheDeadLetterQueueNamesNoSource(Protocol protocol) throws Exception {
        String dlq = createQueue("dlq", false, Map.of());
        createSource("source", false, dlq, 1);
        send(dlq, false);

        assertRead(protocol, dlq, 1, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMessageMovedBackStartsOverAndCanBeDeadLetteredAgain(boolean fifo) throws Exception {
        DeadLettered moved = deadLetterNewMessage(fifo);
        String dlq = moved.dlqUrl();
        String source = moved.sourceUrl();
        String sentId = moved.sent().getMessageId();

        moveBack(dlq);

        Message movedBack = sqs.peekMessages(source, REGION).getFirst();
        assertNotEquals(sentId, movedBack.getMessageId());
        assertEquals(fifo ? sentId : null, movedBack.getMessageDeduplicationId());
        if (fifo) {
            // The source still deduplicates a send under the ID the producer used
            assertEquals(sentId, send(source, true).getMessageId());
        }
        assertRead(Protocol.JSON, source, 1, null);
        assertEquals(List.of(), Protocol.JSON.receive(sqs, source));
        assertRead(Protocol.JSON, dlq, 2, source);
    }

    @Test
    void aMessageAnEarlierVersionDeadLetteredStillMovesBackToItsSource() throws Exception {
        DeadLettered moved = deadLetterNewMessage(false);
        String dlq = moved.dlqUrl();
        String source = moved.sourceUrl();
        Message stored = sqs.peekMessages(dlq, REGION).getFirst();
        stored.setDeadLetterQueueSourceArn(null);
        stored.setReceiveCountOnArrival(0);
        stored.setOriginalSourceQueueUrl(source);

        assertRead(Protocol.JSON, dlq, 2, null);
        moveBack(dlq);

        assertRead(Protocol.JSON, source, 1, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachQueueOfAChainDeliversTheMessageUpToItsOwnLimit(boolean fifo) throws Exception {
        String last = createQueue("last", fifo, Map.of());
        String middle = createSource("middle", fifo, last, 2);
        String first = createSource("first", fifo, middle, 1);
        Message sent = send(first, fifo);
        deadLetter(first);

        assertRead(Protocol.JSON, middle, 2, first);
        assertRead(Protocol.JSON, middle, 3, first);
        assertEquals(List.of(), Protocol.JSON.receive(sqs, middle));
        assertRead(Protocol.JSON, last, 4, middle);
        assertEquals(fifo ? sent.getMessageId() : null,
                sqs.peekMessages(last, REGION).getFirst().getMessageDeduplicationId());
    }

    private static Stream<Arguments> fifoQueuePairs() {
        return Stream.of(
                Arguments.of(Protocol.QUERY, Map.of(), Map.of(), "deduplication"),
                Arguments.of(Protocol.JSON, Map.of(), Map.of(), "deduplication"),
                Arguments.of(Protocol.QUERY, CONTENT_BASED, Map.of(), null),
                Arguments.of(Protocol.JSON, CONTENT_BASED, CONTENT_BASED, null),
                Arguments.of(Protocol.QUERY, Map.of(), CONTENT_BASED, "deduplication"),
                Arguments.of(Protocol.JSON, HIGH_THROUGHPUT, HIGH_THROUGHPUT, "deduplication"));
    }

    @ParameterizedTest
    @MethodSource("fifoQueuePairs")
    void aDeadLetteredFifoMessageCarriesItsMessageIdAsItsDeduplicationId(
            Protocol protocol, Map<String, String> sourceAttributes, Map<String, String> dlqAttributes,
            String deduplicationId) throws Exception {
        DeadLettered moved = deadLetterNewMessage(true, sourceAttributes, dlqAttributes, deduplicationId);
        String dlq = moved.dlqUrl();
        String sentId = moved.sent().getMessageId();

        Map<String, String> read = protocol.receive(sqs, dlq).getFirst();
        assertEquals(sentId, read.get(DEDUPLICATION_ID));
        assertEquals("group", read.get("MessageGroupId"));

        Message received = sqs.receiveMessage(dlq, 1, 0, 0, REGION).getFirst();
        assertEquals(sentId, received.getMessageId());
        // The record Lambda event source mappings and Pipes deliver
        assertEquals(sentId, SqsEventRecordBuilder.build(MAPPER, received, arn(dlq), REGION, clock::millis)
                .path("attributes").path(DEDUPLICATION_ID).asString());
    }

    /** With no {@code deduplicationId}, the equal bodies give the messages the same one. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "deduplication")
    void messagesSentUnderOneDeduplicationIdAllReachTheDeadLetterQueue(String deduplicationId) {
        String dlq = createQueue("dlq", true, CONTENT_BASED);
        String source = createSource("source", true, dlq, 1, CONTENT_BASED);
        String otherSource = createSource("other-source", true, dlq, 1, CONTENT_BASED);

        Message sentStraight = send(dlq, "group", deduplicationId);
        Message first = send(source, "group", deduplicationId);
        deadLetter(source);
        Message fromOtherSource = send(otherSource, "group", deduplicationId);
        deadLetter(otherSource);
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        Message afterTheInterval = send(source, "group", deduplicationId);
        deadLetter(source);

        List<Message> received = sqs.receiveMessage(dlq, 10, 0, 0, REGION);
        assertEquals(Stream.of(sentStraight, first, fromOtherSource, afterTheInterval).map(Message::getMessageId).toList(),
                received.stream().map(Message::getMessageId).toList());
        assertEquals(List.of(sentStraight.getMessageDeduplicationId(), first.getMessageId(),
                        fromOtherSource.getMessageId(), afterTheInterval.getMessageId()),
                received.stream().map(Message::getMessageDeduplicationId).toList());
    }

    @Test
    void aQueueThatIsItsOwnDeadLetterQueueKeepsDeliveringTheMessage() {
        String url = createQueue("own", false, Map.of());
        sqs.setQueueAttributes(url, Map.of("RedrivePolicy", redrivePolicy(arn(url))), REGION);
        send(url, false);

        for (int receive = 1; receive <= 4; receive++) {
            // The wait lets a receive that moves the message find it again; it returns at once.
            List<Message> received = sqs.receiveMessage(url, 1, 0, 1, REGION);
            assertEquals(1, received.size());
            assertEquals(receive, received.getFirst().getReceiveCount());
            assertEquals(receive == 1 ? null : arn(url), received.getFirst().getDeadLetterQueueSourceArn());
        }
    }

    private void assertRead(Protocol protocol, String url, int count, String source) throws Exception {
        List<Map<String, String>> received = protocol.receive(sqs, url);
        assertEquals(1, received.size());
        assertEquals(String.valueOf(count), received.getFirst().get(COUNT));
        if (source == null) {
            assertFalse(received.getFirst().containsKey(SOURCE));
        } else {
            assertEquals(arn(source), received.getFirst().get(SOURCE));
        }
    }

    /** A message sent to {@code sourceUrl} that the queue's policy moved to {@code dlqUrl}. */
    private record DeadLettered(String dlqUrl, String sourceUrl, Message sent) {
    }

    private DeadLettered deadLetterNewMessage(boolean fifo) {
        return deadLetterNewMessage(fifo, Map.of(), Map.of(), fifo ? "deduplication" : null);
    }

    private DeadLettered deadLetterNewMessage(boolean fifo, Map<String, String> sourceAttributes,
                                              Map<String, String> dlqAttributes, String deduplicationId) {
        String dlq = createQueue("dlq", fifo, dlqAttributes);
        String source = createSource("source", fifo, dlq, 1, sourceAttributes);
        Message sent = send(source, fifo ? "group" : null, deduplicationId);
        deadLetter(source);
        return new DeadLettered(dlq, source, sent);
    }

    /** Receives past a {@code maxReceiveCount} of 1. */
    private void deadLetter(String url) {
        assertEquals(1, sqs.receiveMessage(url, 1, 0, 0, REGION).size());
        assertTrue(sqs.receiveMessage(url, 1, 0, 0, REGION).isEmpty());
    }

    /** Waits for the task to end, as its worker would also take a message dead-lettered again meanwhile. */
    private void moveBack(String dlqUrl) {
        String taskHandle = sqs.startMessageMoveTask(arn(dlqUrl), null, REGION);
        SqsMoveTasks.awaitStatus(sqs, arn(dlqUrl), taskHandle, "COMPLETED", REGION);
    }

    private Message send(String url, boolean fifo) {
        return send(url, fifo ? "group" : null, fifo ? "deduplication" : null);
    }

    private Message send(String url, String groupId, String deduplicationId) {
        return sqs.sendMessage(url, "body", 0, groupId, deduplicationId, REGION);
    }

    private String createSource(String name, boolean fifo, String dlqUrl, int maxReceiveCount) {
        return createSource(name, fifo, dlqUrl, maxReceiveCount, Map.of());
    }

    private String createSource(String name, boolean fifo, String dlqUrl, int maxReceiveCount,
                                Map<String, String> attributes) {
        Map<String, String> sourceAttributes = new HashMap<>(attributes);
        sourceAttributes.put("RedrivePolicy", redrivePolicy(arn(dlqUrl), maxReceiveCount));
        return createQueue(name, fifo, sourceAttributes);
    }

    private String createQueue(String name, boolean fifo, Map<String, String> attributes) {
        Queue queue = fifo ? SqsFifoQueues.create(sqs, name + ".fifo", attributes, REGION)
                : sqs.createQueue(name, attributes, REGION);
        return queue.getQueueUrl();
    }

    private String arn(String url) {
        return sqs.getQueueAttributes(url, List.of("QueueArn"), REGION).get("QueueArn");
    }
}
