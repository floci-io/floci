package io.floci.aws.services.sqs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.Queue;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.SqsRedrivePolicies.redrivePolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a consumer reads of a message a redrive policy moved to a dead-letter queue. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsDeadLetterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String COUNT = "ApproximateReceiveCount";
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

    private SqsService sqs;

    @BeforeEach
    void setUp() {
        sqs = SqsServiceFactory.createInMemory("http://localhost:4566", new RegionResolver(REGION, "000000000000"));
    }

    @ParameterizedTest
    @CsvSource({"QUERY,false,1", "QUERY,true,2", "JSON,false,2", "JSON,true,1"})
    void theFirstReadOfADeadLetteredMessageCountsOneMoreThanTheSourceDelivered(
            Protocol protocol, boolean fifo, int maxReceiveCount) throws Exception {
        String dlq = createQueue("dlq", fifo, Map.of());
        String source = createSource("source", fifo, dlq, maxReceiveCount);
        send(source, fifo);

        for (int receive = 1; receive <= maxReceiveCount; receive++) {
            assertRead(protocol, source, receive);
        }
        assertEquals(List.of(), protocol.receive(sqs, source));

        assertRead(protocol, dlq, maxReceiveCount + 1);
        assertRead(protocol, dlq, maxReceiveCount + 2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMessageMovedBackStartsOverAndCanBeDeadLetteredAgain(boolean fifo) throws Exception {
        String dlq = createQueue("dlq", fifo, Map.of());
        String source = createSource("source", fifo, dlq, 1);
        send(source, fifo);
        deadLetter(source);

        moveBack(dlq);

        assertRead(Protocol.JSON, source, 1);
        assertEquals(List.of(), Protocol.JSON.receive(sqs, source));
        assertRead(Protocol.JSON, dlq, 2);
    }

    @Test
    void eachQueueOfAChainDeliversTheMessageUpToItsOwnLimit() throws Exception {
        String last = createQueue("last", false, Map.of());
        String middle = createSource("middle", false, last, 2);
        String first = createSource("first", false, middle, 1);
        send(first, false);
        deadLetter(first);

        assertRead(Protocol.JSON, middle, 2);
        assertRead(Protocol.JSON, middle, 3);
        assertEquals(List.of(), Protocol.JSON.receive(sqs, middle));
        assertRead(Protocol.JSON, last, 4);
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
        }
    }

    private void assertRead(Protocol protocol, String url, int count) throws Exception {
        List<Map<String, String>> received = protocol.receive(sqs, url);
        assertEquals(1, received.size());
        assertEquals(String.valueOf(count), received.getFirst().get(COUNT));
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

    private void send(String url, boolean fifo) {
        sqs.sendMessage(url, "body", 0, fifo ? "group" : null, fifo ? "deduplication" : null, REGION);
    }

    private String createSource(String name, boolean fifo, String dlqUrl, int maxReceiveCount) {
        return createQueue(name, fifo, Map.of("RedrivePolicy", redrivePolicy(arn(dlqUrl), maxReceiveCount)));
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
