package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamDecoder.Message;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SageMakerResponseStreamTest {
    private static final Duration LONG = Duration.ofMinutes(8);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void eachPieceOfTheAnswerIsAPayloadPart() throws IOException {
        Pieces answer = new Pieces(false, "{\"outputs\": ", "[\" problem\"]}\n");

        List<Message> messages = write(answer, LONG);

        assertEquals(2, messages.size());
        for (Message message : messages) {
            assertEquals("PayloadPart", message.type());
            assertEquals("application/octet-stream", message.headers().get(":content-type"));
        }
        assertEquals("{\"outputs\": ", text(messages.get(0)));
        assertEquals("[\" problem\"]}\n", text(messages.get(1)));
        assertTrue(answer.closed());
    }

    @Test
    void anEmptyAnswerHasNoParts() throws IOException {
        assertTrue(write(new ByteArrayInputStream(new byte[0]), LONG).isEmpty());
    }

    @Test
    void anAnswerThatBreaksOffEndsWithStreamBroken() throws IOException {
        List<Message> messages = write(new Pieces(true, "half"), LONG);

        assertEquals(2, messages.size());
        assertEquals("half", text(messages.get(0)));
        assertStreamError("StreamBroken", messages.get(1));
    }

    @Test
    void anAnswerThatTakesTooLongEndsWithModelInvocationTimeExceeded() throws IOException {
        List<Message> messages = write(new SilentStream(null), Duration.ofMillis(1));

        assertEquals(1, messages.size());
        assertStreamError("ModelInvocationTimeExceeded", messages.getFirst());
    }

    @Test
    void whatIsReadAsTheTimeRunsOutIsStillSent() throws IOException {
        List<Message> messages = write(new SilentStream("late"), Duration.ofMillis(1));

        assertEquals(2, messages.size());
        assertEquals("late", text(messages.get(0)));
        assertStreamError("ModelInvocationTimeExceeded", messages.get(1));
    }

    @Test
    void aClientThatLeavesClosesTheAnswer() {
        Pieces answer = new Pieces(false, "one", "two");
        OutputStream gone = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("client gone");
            }
        };

        IOException error = assertThrows(IOException.class,
                () -> new SageMakerResponseStream(mapper, answer, LONG).write(gone));

        assertEquals("client gone", error.getMessage());
        assertTrue(answer.closed());
    }

    private List<Message> write(InputStream answer, Duration timeout) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new SageMakerResponseStream(mapper, answer, timeout).write(output);
        return AwsEventStreamDecoder.decode(output.toByteArray());
    }

    private void assertStreamError(String code, Message message) {
        assertTrue(message.isException());
        assertEquals("ModelStreamError", message.headers().get(":exception-type"));
        JsonNode payload = mapper.readTree(message.payload());
        assertEquals(code, payload.path("ErrorCode").asString());
        assertTrue(payload.path("Message").isString());
    }

    private static String text(Message message) {
        return new String(message.payload(), StandardCharsets.UTF_8);
    }

    /** An answer that arrives a piece a read, and then ends or fails. */
    private static final class Pieces extends InputStream {
        private final boolean breaks;
        private final String[] pieces;
        private int next;
        private boolean closed;

        private Pieces(boolean breaks, String... pieces) {
            this.breaks = breaks;
            this.pieces = pieces;
        }

        private boolean closed() {
            return closed;
        }

        @Override
        public int read() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (next == pieces.length) {
                if (breaks) {
                    throw new IOException("connection reset");
                }
                return -1;
            }
            byte[] piece = pieces[next++].getBytes(StandardCharsets.UTF_8);
            System.arraycopy(piece, 0, buffer, offset, piece.length);
            return piece.length;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
