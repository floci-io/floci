package io.floci.aws.services.sns;

import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.ParallelLocks;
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

    private static final String REGION = SnsBatchFixture.REGION;

    private final SnsBatchFixture fixture = new SnsBatchFixture();
    private SnsQueryHandler handler;

    @BeforeEach
    void setUp() {
        handler = new SnsQueryHandler(fixture.snsService);
    }

    @Test
    void publishBatch_forwardsPerEntryMessageAttributesToSubscribedSqsQueue() {
        // Arrange — raw delivery so SQS messages carry the SNS attributes directly
        String topicArn = fixture.topicWithRawQueue("batch-attrs");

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

        List<Message> messages = fixture.receive("batch-attrs");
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
        String topicArn = fixture.topicWithRawQueue("partial-fail");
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
        assertTrue(fixture.receive("partial-fail").isEmpty());
    }

    @Test
    void publishBatch_binaryAttributeWithCharactersOutsideTheAlphabet_isDecodedAfterDroppingThem() {
        String topicArn = fixture.topicWithRawQueue("lenient");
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
        assertEquals("abc", new String(fixture.receive("lenient").get(0).getMessageAttributes().get("blob")
                .getBinaryValue(), StandardCharsets.UTF_8));
    }

    @Test
    void publishBatch_messageStructureOfAnEntry_isApplied() {
        String topicArn = fixture.topicWithRawQueue("structure");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "e1", "{\"default\":\"d\",\"sqs\":\"for sqs\"}");
        params.add("PublishBatchRequestEntries.member.1.MessageStructure", "json");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(200, response.getStatus());
        List<Message> messages = fixture.receive("structure");
        assertEquals(1, messages.size());
        assertEquals("for sqs", messages.get(0).getBody());
    }

    @Test
    void publishBatch_entryWithoutId_isReportedByItsPosition() {
        String topicArn = fixture.topicWithRawQueue("no-id");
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
    void publishBatch_entryWithoutFields_refusesTheWholeRequestAndDeliversNothing() {
        String topicArn = fixture.topicWithRawQueue("no-fields");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "e1", "m");
        params.add("PublishBatchRequestEntries.member.2", "");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>ValidationError</Code>"));
        assertTrue(body.contains("publishBatchRequestEntries.2.member.id"));
        assertTrue(fixture.receive("no-fields").isEmpty());
    }

    @Test
    void publishBatch_skippedEntryIndex_isAnEntryWithoutFields() {
        String topicArn = fixture.topicWithRawQueue("gap");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "e1", "m");
        putBatchEntry(params, 3, "e3", "m");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>ValidationError</Code>"));
        assertTrue(body.contains("2 validation errors detected"));
        assertTrue(body.contains("publishBatchRequestEntries.2.member.id"));
        assertTrue(body.contains("publishBatchRequestEntries.2.member.message"));
        assertTrue(fixture.receive("gap").isEmpty());
    }

    @Test
    void publishBatch_tooSparseEntryIndexes_isMalformedInput() {
        String topicArn = fixture.topicWithRawQueue("sparse");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "e1", "m");
        putBatchEntry(params, 12, "e12", "m");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>MalformedInput</Code>"));
        assertTrue(body.contains("Excessively sparse input would skip 11 list elements"));
        assertTrue(fixture.receive("sparse").isEmpty());
    }

    @Test
    void publishBatch_withoutTheList_isAMissingMember() {
        String topicArn = fixture.topicWithRawQueue("no-list");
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
        String topicArn = fixture.topicWithRawQueue("empty-list");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        params.add("PublishBatchRequestEntries", "");

        Response response = handler.handle("PublishBatch", params, REGION);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>EmptyBatchRequest</Code>"));
    }

    @Test
    void publishBatch_entryWithoutMessageAttributes_doesNotPolluteOtherEntries() {
        // Arrange
        String topicArn = fixture.topicWithRawQueue("mixed-attrs");

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", topicArn);
        putBatchEntry(params, 1, "with", "with-attrs", attr("marker", "String", "present"));
        putBatchEntry(params, 2, "without", "no-attrs");

        // Act
        handler.handle("PublishBatch", params, REGION);

        // Assert
        List<Message> messages = fixture.receive("mixed-attrs");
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
