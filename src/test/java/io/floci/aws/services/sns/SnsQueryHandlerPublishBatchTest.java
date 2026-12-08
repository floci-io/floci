package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that SnsQueryHandler.handle("PublishBatch", ...) parses per-entry
 * MessageAttributes from the Query-protocol form parameters and propagates
 * them to subscribed SQS queues, matching the behavior of single-entry Publish.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsQueryHandlerPublishBatchTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";

    private SnsService snsService;
    private SqsService sqsService;
    private SnsQueryHandler handler;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        sqsService = SqsServiceFactory.createInMemory(BASE_URL, regionResolver);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, sqsService, null);
        handler = new SnsQueryHandler(snsService);
    }

    @Test
    void publishBatch_forwardsPerEntryMessageAttributesToSubscribedSqsQueue() {
        // Arrange — raw delivery so SQS messages carry the SNS attributes directly
        sqsService.createQueue("batch-attrs-queue", Map.of(), REGION);
        String queueArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":batch-attrs-queue";

        snsService.createTopic("batch-attrs-topic", Map.of(), null, REGION);
        String topicArn = "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":batch-attrs-topic";
        snsService.subscribe(topicArn, "sqs", queueArn, REGION, Map.of("RawMessageDelivery", "true"));

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "e1", "{\"id\":\"a\"}",
                attr("kind", "String", "alpha"),
                attr("id", "String", "id-a"),
                attr("count", "Number", "42"));
        putBatchEntry(params, 2, "e2", "{\"id\":\"b\"}",
                attr("kind", "String", "alpha"),
                attr("id", "String", "id-b"),
                attr("count", "Number", "43"));

        // Act
        Response response = handler.handle("PublishBatch", params, REGION);

        // Assert
        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Successful>"));

        List<Message> messages = sqsService.receiveMessage(
                BASE_URL + "/" + ACCOUNT + "/batch-attrs-queue", 10, 30, 0, REGION);
        assertEquals(2, messages.size());

        for (Message m : messages) {
            Map<String, MessageAttributeValue> attrs = m.getMessageAttributes();
            assertNotNull(attrs);
            assertEquals(3, attrs.size(), "all attributes should be forwarded, got " + attrs.keySet());

            assertEquals("alpha", attrs.get("kind").getStringValue());
            assertEquals("String", attrs.get("kind").getDataType());
            assertEquals("Number", attrs.get("count").getDataType());

            String id = attrs.get("id").getStringValue();
            assertTrue("id-a".equals(id) || "id-b".equals(id));
            assertTrue(m.getBody().contains(id.substring(id.length() - 1)));
        }
    }

    @Test
    void publishBatch_undecodableBinaryAttribute_refusesTheWholeRequestAndDeliversNothing() {
        String topicArn = topicWithRawQueue("partial-fail");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        params.add("PublishBatchRequestEntries.member.1.Id", "bad");
        params.add("PublishBatchRequestEntries.member.1.Message", "ignored");
        params.add("PublishBatchRequestEntries.member.1.MessageAttributes.entry.1.Name", "blob");
        params.add("PublishBatchRequestEntries.member.1.MessageAttributes.entry.1.Value.DataType", "Binary");
        params.add("PublishBatchRequestEntries.member.1.MessageAttributes.entry.1.Value.BinaryValue", "Y");
        putBatchEntry(params, 2, "good", "valid-message");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>MalformedInput</Code>"));
        assertTrue(body.contains("Invalid Base64 encoding"));
        assertTrue(receive("partial-fail").isEmpty());
    }

    @Test
    void publishBatch_binaryAttributeWithCharactersOutsideTheAlphabet_isDecodedAfterDroppingThem() {
        String topicArn = topicWithRawQueue("lenient");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        params.add("PublishBatchRequestEntries.member.1.Id", "e1");
        params.add("PublishBatchRequestEntries.member.1.Message", "m");
        params.add("PublishBatchRequestEntries.member.1.MessageAttributes.entry.1.Name", "blob");
        params.add("PublishBatchRequestEntries.member.1.MessageAttributes.entry.1.Value.DataType", "Binary");
        params.add("PublishBatchRequestEntries.member.1.MessageAttributes.entry.1.Value.BinaryValue",
                "YW !Jj");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(200, response.getStatus());
        assertEquals("abc", new String(receive("lenient").get(0).getMessageAttributes().get("blob")
                .getBinaryValue(), StandardCharsets.UTF_8));
    }

    @Test
    void publishBatch_messageStructureOfAnEntry_isApplied() {
        String topicArn = topicWithRawQueue("structure");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "e1", "{\"default\":\"d\",\"sqs\":\"for sqs\"}");
        params.add("PublishBatchRequestEntries.member.1.MessageStructure", "json");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(200, response.getStatus());
        List<Message> messages = receive("structure");
        assertEquals(1, messages.size());
        assertEquals("for sqs", messages.get(0).getBody());
    }

    @Test
    void publishBatch_entryWithoutId_isReportedByItsPosition() {
        String topicArn = topicWithRawQueue("no-id");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        params.add("PublishBatchRequestEntries.member.1.Message", "m");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>ValidationError</Code>"));
        assertTrue(body.contains("publishBatchRequestEntries.1.member.id"));
    }

    @Test
    void publishBatch_withoutTheList_isAMissingMember() {
        String topicArn = topicWithRawQueue("no-list");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>ValidationError</Code>"));
        assertTrue(body.contains("1 validation error detected: Value null at"));
        assertTrue(body.contains("publishBatchRequestEntries"));
    }

    @Test
    void publishBatch_withAnEmptyList_isAnEmptyBatchRequest() {
        String topicArn = topicWithRawQueue("empty-list");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        params.add("PublishBatchRequestEntries", "");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>EmptyBatchRequest</Code>"));
    }

    private String topicWithRawQueue(String name) {
        sqsService.createQueue(name + "-queue", Map.of(), REGION);
        String queueArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + name + "-queue";
        snsService.createTopic(name + "-topic", Map.of(), null, REGION);
        String topicArn = "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":" + name + "-topic";
        snsService.subscribe(topicArn, "sqs", queueArn, REGION, Map.of("RawMessageDelivery", "true"));
        return topicArn;
    }

    private List<Message> receive(String name) {
        return sqsService.receiveMessage(BASE_URL + "/" + ACCOUNT + "/" + name + "-queue", 10, 30, 0, REGION);
    }

    @Test
    void publishBatch_entryWithoutMessageAttributes_doesNotPolluteOtherEntries() {
        // Arrange
        sqsService.createQueue("mixed-attrs-queue", Map.of(), REGION);
        String queueArn = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":mixed-attrs-queue";

        snsService.createTopic("mixed-attrs-topic", Map.of(), null, REGION);
        String topicArn = "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":mixed-attrs-topic";
        snsService.subscribe(topicArn, "sqs", queueArn, REGION, Map.of("RawMessageDelivery", "true"));

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "with", "with-attrs", attr("marker", "String", "present"));
        putBatchEntry(params, 2, "without", "no-attrs");

        // Act
        handler.handle("PublishBatch", params, REGION);

        // Assert
        List<Message> messages = sqsService.receiveMessage(
                BASE_URL + "/" + ACCOUNT + "/mixed-attrs-queue", 10, 30, 0, REGION);
        assertEquals(2, messages.size());

        for (Message m : messages) {
            if (m.getBody().contains("with-attrs")) {
                assertEquals(1, m.getMessageAttributes().size());
                assertEquals("present", m.getMessageAttributes().get("marker").getStringValue());
            } else {
                assertTrue(m.getMessageAttributes() == null || m.getMessageAttributes().isEmpty());
            }
        }
    }

    private static void putBatchEntry(MultivaluedMap<String, String> params, int idx,
                                      String id, String message, Attr... attrs) {
        String entryPrefix = "PublishBatchRequestEntries.member." + idx;
        params.add(entryPrefix + ".Id", id);
        params.add(entryPrefix + ".Message", message);
        for (int j = 0; j < attrs.length; j++) {
            String attrPrefix = entryPrefix + ".MessageAttributes.entry." + (j + 1);
            params.add(attrPrefix + ".Name", attrs[j].name);
            params.add(attrPrefix + ".Value.DataType", attrs[j].dataType);
            params.add(attrPrefix + ".Value.StringValue", attrs[j].value);
        }
    }

    private static Attr attr(String name, String dataType, String value) {
        return new Attr(name, dataType, value);
    }

    private record Attr(String name, String dataType, String value) {}
}
