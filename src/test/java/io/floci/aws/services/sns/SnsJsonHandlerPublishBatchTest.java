package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that SnsJsonHandler.handle("PublishBatch", ...) refuses a request it cannot read as a whole.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsJsonHandlerPublishBatchTest {

    private static final String REGION = SnsBatchFixture.REGION;

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final SnsBatchFixture fixture = new SnsBatchFixture();
    private SnsJsonHandler handler;

    @BeforeEach
    void setUp() {
        handler = new SnsJsonHandler(fixture.snsService, objectMapper);
    }

    @Test
    void publishBatch_undecodableBinaryAttribute_refusesTheWholeRequestAndDeliversNothing() {
        String topicArn = fixture.topicWithRawQueue("json-partial-fail");
        ObjectNode request = request(topicArn);
        ArrayNode entries = request.putArray("PublishBatchRequestEntries");
        ObjectNode bad = entries.addObject();
        bad.put("Id", "bad");
        bad.put("Message", "ignored");
        ObjectNode badBlob = bad.putObject("MessageAttributes").putObject("blob");
        badBlob.put("DataType", "Binary");
        badBlob.put("BinaryValue", "Y");
        ObjectNode good = entries.addObject();
        good.put("Id", "good");
        good.put("Message", "valid-message");

        AwsException e = assertThrows(AwsException.class, () -> handler.handle("PublishBatch", request, REGION));

        assertEquals("MalformedInput", e.getErrorCode());
        assertEquals("Invalid Base64 encoding", e.getMessage());
        assertTrue(fixture.receive("json-partial-fail").isEmpty());
    }

    @Test
    void publishBatch_binaryAttributeWithCharactersOutsideTheAlphabet_isDecodedAfterDroppingThem() {
        String topicArn = fixture.topicWithRawQueue("json-lenient");
        ObjectNode request = request(topicArn);
        ObjectNode entry = request.putArray("PublishBatchRequestEntries").addObject();
        entry.put("Id", "e1");
        entry.put("Message", "m");
        ObjectNode blob = entry.putObject("MessageAttributes").putObject("blob");
        blob.put("DataType", "Binary");
        blob.put("BinaryValue", "YW !Jj");

        Response response = handler.handle("PublishBatch", request, REGION);

        assertEquals(200, response.getStatus());
        assertEquals("abc", new String(fixture.receive("json-lenient").get(0).getMessageAttributes().get("blob")
                .getBinaryValue(), StandardCharsets.UTF_8));
    }

    @Test
    void publishBatch_messageStructureOfAnEntry_isApplied() {
        String topicArn = fixture.topicWithRawQueue("json-structure");
        ObjectNode request = request(topicArn);
        ObjectNode entry = request.putArray("PublishBatchRequestEntries").addObject();
        entry.put("Id", "e1");
        entry.put("Message", "{\"default\":\"d\",\"sqs\":\"for sqs\"}");
        entry.put("MessageStructure", "json");

        handler.handle("PublishBatch", request, REGION);

        List<Message> messages = fixture.receive("json-structure");
        assertEquals(1, messages.size());
        assertEquals("for sqs", messages.get(0).getBody());
    }

    @Test
    void publishBatch_entryWithoutId_isReportedByItsPosition() {
        ObjectNode request = request(fixture.topicWithRawQueue("json-no-id"));
        request.putArray("PublishBatchRequestEntries").addObject().put("Message", "m");

        AwsException e = assertThrows(AwsException.class, () -> handler.handle("PublishBatch", request, REGION));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'publishBatchRequestEntries.1.member.id'"
                + " failed to satisfy constraint: Member must not be null", e.getMessage());
    }

    @Test
    void publishBatch_withoutTheList_isAMissingMember() {
        ObjectNode request = request(fixture.topicWithRawQueue("json-no-list"));

        AwsException e = assertThrows(AwsException.class, () -> handler.handle("PublishBatch", request, REGION));

        assertEquals("1 validation error detected: Value null at 'publishBatchRequestEntries'"
                + " failed to satisfy constraint: Member must not be null", e.getMessage());
    }

    @Test
    void publishBatch_withAnEmptyList_isAnEmptyBatchRequest() {
        ObjectNode request = request(fixture.topicWithRawQueue("json-empty-list"));
        request.putArray("PublishBatchRequestEntries");

        AwsException e = assertThrows(AwsException.class, () -> handler.handle("PublishBatch", request, REGION));

        assertEquals("EmptyBatchRequest", e.getErrorCode());
    }

    private ObjectNode request(String topicArn) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("TopicArn", topicArn);
        return request;
    }

}
