package io.floci.aws.core.common;

import io.floci.aws.services.ses.mime.NestedMime;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.Multipart;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MimeMessagesTest {

    @Test
    void messageWithAsManyPartsAsTheLimitIsParsed() throws IOException {
        Message message = MimeMessages.parse(stream(multipart(MimeMessages.MAX_PART_COUNT)));

        assertEquals(MimeMessages.MAX_PART_COUNT, ((Multipart) message.getBody()).getCount());
    }

    @Test
    void messageWithOnePartOverTheLimitIsRefused() {
        assertThrows(IOException.class, () -> MimeMessages.parse(stream(multipart(MimeMessages.MAX_PART_COUNT + 1))));
    }

    @Test
    void forwardsNestedToTheDepthLimitAreParsed() throws IOException {
        // The innermost text part sits one level below the last forwarded message.
        Message message = MimeMessages.parse(stream(NestedMime.rfc822Layers(MimeMessages.MAX_NESTING_DEPTH - 1)));

        assertEquals("message/rfc822", message.getMimeType());
    }

    @Test
    void forwardsNestedOneLevelDeeperAreRefused() {
        assertThrows(IOException.class,
                () -> MimeMessages.parse(stream(NestedMime.rfc822Layers(MimeMessages.MAX_NESTING_DEPTH))));
    }

    @Test
    void refusalComesBeforeTheRestOfTheMessageIsRead() throws IOException {
        byte[] bytes = multipart(100_000).getBytes(StandardCharsets.US_ASCII);
        CountingStream input = new CountingStream(new ByteArrayInputStream(bytes));

        assertThrows(IOException.class, () -> MimeMessages.parse(input));
        assertTrue(input.read < bytes.length / 10, "read " + input.read + " of " + bytes.length + " bytes");
    }

    private static String multipart(int parts) {
        StringBuilder mime = new StringBuilder("Content-Type: multipart/mixed; boundary=b\r\n\r\n");
        for (int i = 0; i < parts; i++) {
            mime.append("--b\r\nContent-Type: text/plain\r\n\r\nx\r\n");
        }
        return mime.append("--b--\r\n").toString();
    }

    private static InputStream stream(String mime) {
        return new ByteArrayInputStream(mime.getBytes(StandardCharsets.US_ASCII));
    }

    private static final class CountingStream extends FilterInputStream {
        long read;

        CountingStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                read++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                read += n;
            }
            return n;
        }
    }
}
