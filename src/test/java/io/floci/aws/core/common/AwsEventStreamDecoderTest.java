package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link AwsEventStreamDecoder#messages} handing over each message once its last byte is written. */
class AwsEventStreamDecoderTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static byte[] frames(String... texts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String text : texts) {
            AwsEventStreamWriter.writeEvent(MAPPER, out, "contentBlockDelta",
                    MAPPER.createObjectNode().put("text", text));
        }
        return out.toByteArray();
    }

    private static List<String> texts(List<AwsEventStreamDecoder.Message> messages) {
        return messages.stream().map(message -> MAPPER.readTree(message.payload()).path("text").stringValue()).toList();
    }

    @Test
    void aMessageWrittenByteByByteIsHandedOverOnceItsLastByteArrives() throws IOException {
        byte[] frame = frames("Hello");
        List<AwsEventStreamDecoder.Message> received = new ArrayList<>();
        OutputStream stream = AwsEventStreamDecoder.messages(received::add);

        for (int i = 0; i < frame.length - 1; i++) {
            stream.write(frame[i]);
        }
        assertTrue(received.isEmpty());
        stream.write(frame[frame.length - 1]);

        assertEquals(List.of("Hello"), texts(received));
        assertEquals("contentBlockDelta", received.getFirst().type());
    }

    @Test
    void messagesSplitAndJoinedAcrossWritesAreEachHandedOverOnce() throws IOException {
        byte[] stream = frames("one", "two", "three");
        List<AwsEventStreamDecoder.Message> received = new ArrayList<>();
        OutputStream messages = AwsEventStreamDecoder.messages(received::add);

        messages.write(stream, 0, 7);
        messages.write(stream, 7, stream.length - 10);
        messages.write(stream, stream.length - 3, 3);

        assertEquals(List.of("one", "two", "three"), texts(received));
        assertEquals(texts(AwsEventStreamDecoder.decode(stream)), texts(received));
    }

    @Test
    void aCorruptedMessageIsRefusedAsDecodeRefusesIt() {
        byte[] frame = frames("Hello");
        frame[frame.length - 1] ^= 1;
        OutputStream messages = AwsEventStreamDecoder.messages(message -> { });

        assertThrows(IllegalStateException.class, () -> messages.write(frame));
    }

    @Test
    void closingWithPartOfAMessageLeftFailsAsTruncated() throws IOException {
        byte[] stream = frames("one", "two");
        List<AwsEventStreamDecoder.Message> received = new ArrayList<>();
        OutputStream messages = AwsEventStreamDecoder.messages(received::add);
        int firstLength = frames("one").length;

        messages.write(stream, 0, stream.length - 1);
        UncheckedIOException truncated = assertThrows(UncheckedIOException.class, messages::close);

        assertEquals(List.of("one"), texts(received));
        assertEquals("Truncated event stream at byte " + firstLength, truncated.getMessage());
    }

    @Test
    void closingAfterWholeMessagesSucceeds() throws IOException {
        OutputStream messages = AwsEventStreamDecoder.messages(message -> { });

        messages.write(frames("one"));
        messages.close();
    }

    @Test
    void aCorruptedLengthFailsAsSoonAsThePreludeArrives() {
        byte[] frame = frames("Hello");
        frame[3] ^= 1;
        OutputStream messages = AwsEventStreamDecoder.messages(message -> { });

        assertThrows(IllegalStateException.class, () -> messages.write(frame, 0, 12));
    }
}
