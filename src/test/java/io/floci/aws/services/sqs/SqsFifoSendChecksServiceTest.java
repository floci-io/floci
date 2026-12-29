package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SqsFifoQueues;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.sqs.SqsFifoSendRefusals.MISSING_DEDUPLICATION_ID;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.MISSING_GROUP_ID;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.invalid;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.invalidInBatch;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Send refusals through both handlers. Query parity is inferred. For FIFO queues the non-ASCII ID
 * and batch failures for malformed IDs other than an empty deduplication ID are also inferred.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsFifoSendChecksServiceTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "MessageGroupId";
    private static final String DEDUPLICATION = "MessageDeduplicationId";
    private static final String INVALID_VALUE = "InvalidParameterValue";
    private static final String TOO_LONG = "x".repeat(129);
    private static final String PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
    private static final Refusal ACCEPTED = new Refusal(null, null);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The code and message a request is refused with, both null for one that is accepted. */
    private record Refusal(String code, String message) {
    }

    private enum Protocol {
        QUERY {
            @Override
            Refusal send(SqsService sqs, String url, Map<String, String> message) {
                return call(sqs, "SendMessage", url, new MultivaluedHashMap<>(message));
            }

            @Override
            Refusal sendBatch(SqsService sqs, String url, List<Map<String, String>> entries) {
                MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
                for (int i = 0; i < entries.size(); i++) {
                    String prefix = "SendMessageBatchRequestEntry." + (i + 1) + ".";
                    entries.get(i).forEach((name, value) -> request.putSingle(prefix + name, value));
                }
                return call(sqs, "SendMessageBatch", url, request);
            }

            private Refusal call(SqsService sqs, String action, String url, MultivaluedMap<String, String> request) {
                request.putSingle("QueueUrl", url);
                Response response = new SqsQueryHandler(sqs).handle(action, request, REGION);
                if (response.getStatus() == 200) {
                    return ACCEPTED;
                }
                String xml = response.getEntity().toString();
                return new Refusal(XmlParser.extractFirst(xml, "Code", null),
                        XmlParser.extractFirst(xml, "Message", null));
            }
        },
        JSON {
            @Override
            Refusal send(SqsService sqs, String url, Map<String, String> message) {
                return call(sqs, "SendMessage", url, node(message));
            }

            @Override
            Refusal sendBatch(SqsService sqs, String url, List<Map<String, String>> entries) {
                ObjectNode request = MAPPER.createObjectNode();
                ArrayNode nodes = request.putArray("Entries");
                entries.forEach(entry -> nodes.add(node(entry)));
                return call(sqs, "SendMessageBatch", url, request);
            }

            private ObjectNode node(Map<String, String> fields) {
                ObjectNode node = MAPPER.createObjectNode();
                fields.forEach((name, value) -> {
                    if ("DelaySeconds".equals(name)) {
                        node.put(name, Integer.parseInt(value));
                    } else {
                        node.put(name, value);
                    }
                });
                return node;
            }

            private Refusal call(SqsService sqs, String action, String url, ObjectNode request) {
                request.put("QueueUrl", url);
                try {
                    new SqsJsonHandler(sqs, MAPPER).handle(action, request, REGION);
                    return ACCEPTED;
                } catch (AwsException e) {
                    return new Refusal(e.getErrorCode(), e.getMessage());
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
        };

        abstract Refusal send(SqsService sqs, String url, Map<String, String> message);

        abstract Refusal sendBatch(SqsService sqs, String url, List<Map<String, String>> entries);
    }

    /** A group ID and deduplication ID, null for one left out, and what each action refuses them with. */
    private record Case(boolean contentBased, String groupId, String deduplicationId, Refusal single, Refusal batch) {
    }

    private SqsService sqs;

    @BeforeEach
    void setUp() {
        sqs = SqsServiceFactory.createInMemory("http://localhost:4566", new RegionResolver(REGION, "000000000000"));
    }

    /** An empty ID is still present. The empty case and the order against other checks are inferred. */
    static Stream<Arguments> standardQueueIds() {
        return Stream.of(Protocol.values()).flatMap(protocol ->
                Stream.of("order-42", "").map(id -> Arguments.of(protocol, id)));
    }

    @ParameterizedTest
    @MethodSource("standardQueueIds")
    void standardQueueRefusesADeduplicationIdWithOrWithoutAGroup(Protocol protocol, String id) {
        String url = standardQueue();
        for (String group : new String[] {null, "tenant"}) {
            assertEquals(new Refusal(INVALID_VALUE, SqsFifoSendRefusals.standardQueue(id)),
                    protocol.send(sqs, url, message("refused", group, id)));
        }
        assertEquals("MissingParameter", protocol.send(sqs, url, message("", null, id)).code());
        assertEquals(List.of(), bodies(url));
    }

    @ParameterizedTest
    @MethodSource("standardQueueIds")
    void standardQueueRefusesOnlyTheBatchEntryWithADeduplicationId(Protocol protocol, String id) {
        String url = standardQueue();
        Map<String, String> bad = entry("b", message("refused", null, id));
        assertEquals("AWS.SimpleQueueService.BatchEntryIdsNotDistinct",
                protocol.sendBatch(sqs, url, List.of(bad, bad)).code());
        assertEquals(ACCEPTED, protocol.sendBatch(sqs, url, List.of(
                entry("a", message("first", "tenant", null)), bad, entry("c", message("last", null, null)))));
        assertEquals(List.of("first", "last"), bodies(url));
        assertEquals("tenant", sqs.peekMessages(url, REGION).getFirst().getMessageGroupId());
    }

    private String standardQueue() {
        return sqs.createQueue("orders", null, REGION).getQueueUrl();
    }

    static Stream<Arguments> refusedIds() {
        Refusal noDeduplicationId = new Refusal(INVALID_VALUE, MISSING_DEDUPLICATION_ID);
        List<Case> cases = new ArrayList<>(List.of(
                new Case(false, "g", null, noDeduplicationId, noDeduplicationId)));
        for (boolean contentBased : new boolean[] {false, true}) {
            for (String groupId : new String[] {null, ""}) {
                cases.add(new Case(contentBased, groupId, "bad", new Refusal("MissingParameter", MISSING_GROUP_ID),
                        new Refusal(INVALID_VALUE, MISSING_GROUP_ID)));
            }
            for (String id : List.of("", TOO_LONG, "a b", "\u00e9")) {
                cases.add(new Case(contentBased, "g", id, new Refusal(INVALID_VALUE, invalid(DEDUPLICATION, id)),
                        new Refusal(INVALID_VALUE, invalidInBatch(DEDUPLICATION))));
            }
            for (String id : List.of(TOO_LONG, "a b")) {
                cases.add(new Case(contentBased, id, "bad", new Refusal(INVALID_VALUE, invalid(GROUP, id)),
                        new Refusal(INVALID_VALUE, invalidInBatch(GROUP))));
            }
        }
        return cases.stream().flatMap(c -> Stream.of(Protocol.values()).map(protocol -> Arguments.of(protocol, c)));
    }

    @ParameterizedTest
    @MethodSource("refusedIds")
    void aRefusedSendStoresNothing(Protocol protocol, Case refused) {
        String url = fifoQueue(refused.contentBased());

        assertEquals(refused.single(), protocol.send(sqs, url, message("refused", refused.groupId(),
                refused.deduplicationId())));

        assertEquals(List.of(), bodies(url));
    }

    @ParameterizedTest
    @MethodSource("refusedIds")
    void aRefusedEntryFailsTheBatchAndLeavesTheOtherDeduplicationIdsUnused(Protocol protocol, Case refused) {
        String url = fifoQueue(refused.contentBased());
        Map<String, String> first = entry("a", message("first", "g", "d-1"));
        Map<String, String> last = entry("c", message("last", "g", "d-2"));

        assertEquals(refused.batch(), protocol.sendBatch(sqs, url, List.of(first,
                entry("b", message("refused", refused.groupId(), refused.deduplicationId())), last)));
        assertEquals(List.of(), bodies(url));

        assertEquals(ACCEPTED, protocol.sendBatch(sqs, url, List.of(first, last)));
        assertEquals(List.of("first", "last"), bodies(url));
    }

    @ParameterizedTest
    @EnumSource
    void idsOf128CharactersAndOfPunctuationAreKeptAsSent(Protocol protocol) {
        String url = fifoQueue(false);
        String longest = "x".repeat(128);

        assertEquals(ACCEPTED, protocol.send(sqs, url, message("longest", longest, longest)));
        assertEquals(ACCEPTED, protocol.sendBatch(sqs, url,
                List.of(entry("a", message("punctuation", PUNCTUATION, PUNCTUATION)))));

        assertEquals(List.of(longest, PUNCTUATION), sqs.peekMessages(url, REGION).stream()
                .map(Message::getMessageGroupId).toList());
        assertEquals(List.of(longest, PUNCTUATION), sqs.peekMessages(url, REGION).stream()
                .map(Message::getMessageDeduplicationId).toList());
    }

    /** AWS was not recorded refusing a request with two of these faults: this pins the order Floci checks them in. */
    @ParameterizedTest
    @EnumSource
    void theRequestShapeSizeAndDelayAreCheckedBeforeTheIds(Protocol protocol) {
        String url = fifoQueue(false);
        Map<String, String> noIds = message("body", null, null);
        Map<String, String> delayed = new LinkedHashMap<>(noIds);
        delayed.put("DelaySeconds", "5");
        String delayRefusal = "Value 5 for parameter DelaySeconds is invalid. "
                + "Reason: The request include parameter that is not valid for this queue type.";

        assertEquals(new Refusal(INVALID_VALUE, delayRefusal), protocol.send(sqs, url, delayed));
        assertEquals(new Refusal(INVALID_VALUE, delayRefusal),
                protocol.sendBatch(sqs, url, List.of(entry("a", noIds), entry("b", delayed))));
        assertEquals("AWS.SimpleQueueService.EmptyBatchRequest", protocol.sendBatch(sqs, url, List.of()).code());
        assertEquals("AWS.SimpleQueueService.BatchEntryIdsNotDistinct",
                protocol.sendBatch(sqs, url, List.of(entry("a", noIds), entry("a", noIds))).code());
        assertEquals("AWS.SimpleQueueService.TooManyEntriesInBatchRequest", protocol.sendBatch(sqs, url,
                IntStream.range(0, 11).mapToObj(i -> entry("e" + i, noIds)).toList()).code());
        Map<String, String> half = message("b".repeat(600_000), null, null);
        assertEquals("AWS.SimpleQueueService.BatchRequestTooLong",
                protocol.sendBatch(sqs, url, List.of(entry("a", half), entry("b", half))).code());
        assertEquals("One or more parameters are invalid. Reason: Message must be shorter than 1048576 bytes.",
                protocol.send(sqs, url, message("b".repeat(1_048_577), null, null)).message());
    }

    private String fifoQueue(boolean contentBased) {
        return SqsFifoQueues.create(sqs, "orders.fifo",
                Map.of("ContentBasedDeduplication", String.valueOf(contentBased)), REGION).getQueueUrl();
    }

    private List<String> bodies(String url) {
        return sqs.peekMessages(url, REGION).stream().map(Message::getBody).toList();
    }

    private static Map<String, String> message(String body, String groupId, String deduplicationId) {
        Map<String, String> message = new LinkedHashMap<>();
        message.put("MessageBody", body);
        if (groupId != null) {
            message.put(GROUP, groupId);
        }
        if (deduplicationId != null) {
            message.put(DEDUPLICATION, deduplicationId);
        }
        return message;
    }

    private static Map<String, String> entry(String id, Map<String, String> message) {
        Map<String, String> entry = new LinkedHashMap<>(message);
        entry.put("Id", id);
        return entry;
    }
}
