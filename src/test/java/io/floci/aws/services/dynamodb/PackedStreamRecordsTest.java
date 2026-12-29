package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackedStreamRecordsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Random random = new Random(7);

    @Test
    void everyFieldOfARecordComesBack() {
        ObjectNode item = (ObjectNode) mapper.readTree("""
                {"pk":{"S":"\\u017elu\\u0165 \\ud83d\\ude80 \\"q\\" \\u0000"},"n":{"N":"1.10"},"big":{"N":"12345678901234567890123456789012345678"},
                 "b":{"B":"AAH/"},"no":{"NULL":true},"t":{"BOOL":false},"l":{"L":[{"M":{}},{"NS":["1","2.0"]}]}}""");
        DynamoDbStreamRecord record = record(5, item);
        record.setOldImage(item.deepCopy().put("extra", 1));
        record.setTtlDeletion(true);

        DynamoDbStreamRecord back = packed(record).getFirst();

        assertEquals(mapper.writeValueAsString(record), mapper.writeValueAsString(back));
        assertEquals(record.getEventId(), back.getEventId());
        assertEquals("1.1", back.getEventVersion());
        assertEquals("REMOVE", back.getEventName());
        assertEquals("aws:dynamodb", back.getEventSource());
        assertEquals("us-east-1", back.getAwsRegion());
        assertEquals(record.getSequenceNumber(), back.getSequenceNumber());
        assertEquals(1_766_650_000L, back.getApproximateCreationDateTime());
        assertEquals(1_766_650_000_005L, back.getCreatedAtMillis());
        assertEquals("NEW_AND_OLD_IMAGES", back.getStreamViewType());
        assertTrue(back.isTtlDeletion());
        assertEquals(record.getKeys(), back.getKeys());
        assertEquals(record.getNewImage(), back.getNewImage());
        assertEquals(record.getOldImage(), back.getOldImage());
    }

    @Test
    void anImageTheRecordLeavesOutStaysOut() {
        DynamoDbStreamRecord back = packed(record(1, null)).getFirst();

        assertNull(back.getNewImage());
        assertNull(back.getOldImage());
    }

    @Test
    void aLoneSurrogateComesBackAsItWas() {
        ObjectNode item = mapper.createObjectNode();
        item.putObject("pk").put("S", "a\ud800b");

        assertEquals("a\ud800b", packed(record(1, item)).getFirst().getNewImage().path("pk").path("S").asString());
    }

    @Test
    void readsLikeTheBufferItWasPackedFromWhileItsHeadIsTrimmed() {
        RingBuffer<DynamoDbStreamRecord> buffer = new RingBuffer<>();
        for (int i = 0; i < 700; i++) {
            ObjectNode item = mapper.createObjectNode();
            item.putObject("pk").put("S", "x".repeat(random.nextInt(1500)));
            buffer.addLast(record(i * 2, item));
        }
        PackedStreamRecords packed = new PackedStreamRecords(buffer, mapper);

        while (true) {
            assertEquals(buffer.size(), packed.size());
            for (int probe = 0; probe < 20; probe++) {
                String from = sequence(random.nextInt(1402));
                assertEquals(buffer.firstIndexWhere(record -> record.getSequenceNumber().compareTo(from) >= 0),
                        packed.firstIndexWhere(record -> record.getSequenceNumber().compareTo(from) >= 0));
                assertEquals(buffer.leadingWhere(record -> record.getSequenceNumber().compareTo(from) < 0),
                        packed.leadingWhere(record -> record.getSequenceNumber().compareTo(from) < 0));
                int start = random.nextInt(buffer.size() + 1);
                int end = start + random.nextInt(buffer.size() - start + 1);
                assertEquals(sequences(buffer.slice(start, end)), sequences(packed.slice(start, end)));
            }
            if (buffer.isEmpty()) {
                break;
            }
            assertEquals(buffer.getFirst().getSequenceNumber(), packed.getFirst().getSequenceNumber());
            assertEquals(buffer.getLast().getSequenceNumber(), packed.getLast().getSequenceNumber());
            int gone = Math.min(buffer.size(), 1 + random.nextInt(120));
            buffer.removeFirst(gone);
            packed.removeFirst(gone);
        }
        assertEquals(0, packed.blockCount());
    }

    @Test
    void trimmingGivesTheMemoryOfAWholeBlockBack() {
        DynamoDbStreamRecord[] records = new DynamoDbStreamRecord[10];
        for (int i = 0; i < records.length; i++) {
            ObjectNode item = mapper.createObjectNode();
            item.putObject("pk").put("S", "x".repeat(PackedStreamRecords.BLOCK_BYTES / 2));
            records[i] = record(i, item);
        }
        PackedStreamRecords packed = packed(records);
        assertEquals(5, packed.blockCount());

        packed.removeFirst(1);
        assertEquals(5, packed.blockCount());
        packed.removeFirst(1);
        assertEquals(4, packed.blockCount());
        assertEquals(8, packed.size());
    }

    @Test
    void positionsPastTheEndAreRefused() {
        PackedStreamRecords packed = packed(record(1, null));

        assertThrows(IndexOutOfBoundsException.class, () -> packed.get(1));
        assertThrows(IndexOutOfBoundsException.class, () -> packed.removeFirst(2));
    }

    private PackedStreamRecords packed(DynamoDbStreamRecord... records) {
        RingBuffer<DynamoDbStreamRecord> buffer = new RingBuffer<>();
        for (DynamoDbStreamRecord record : records) {
            buffer.addLast(record);
        }
        return new PackedStreamRecords(buffer, mapper);
    }

    private DynamoDbStreamRecord record(int sequence, ObjectNode newImage) {
        DynamoDbStreamRecord record = new DynamoDbStreamRecord();
        record.setEventId("event-" + sequence);
        record.setEventVersion("1.1");
        record.setEventName("REMOVE");
        record.setEventSource("aws:dynamodb");
        record.setAwsRegion("us-east-1");
        record.setSequenceNumber(sequence(sequence));
        record.setApproximateCreationDateTime(1_766_650_000L);
        record.setCreatedAtMillis(1_766_650_000_000L + sequence);
        ObjectNode keys = mapper.createObjectNode();
        keys.putObject("pk").put("S", "key-" + sequence);
        record.setKeys(keys);
        record.setNewImage(newImage);
        record.setStreamViewType("NEW_AND_OLD_IMAGES");
        return record;
    }

    private static String sequence(int value) {
        return String.format("%021d", value);
    }

    private static List<String> sequences(List<DynamoDbStreamRecord> records) {
        return records.stream().map(DynamoDbStreamRecord::getSequenceNumber).toList();
    }
}
