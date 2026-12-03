package io.floci.aws.services.ses.mime;

import io.floci.aws.core.common.MimeMessages;
import org.apache.james.mime4j.dom.Message;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class SesMimeParserTest {

    @Test
    void readableMessageIsParsed() {
        Message message = SesMimeParser.parse(
                "From: a@example.com\r\nSubject: hello\r\n\r\nbody\r\n".getBytes(StandardCharsets.US_ASCII));

        assertNotNull(message);
        assertEquals("hello", message.getSubject());
    }

    @Test
    void nestingThatOverflowsTheParserIsNullNotAnError() {
        byte[] mime = NestedMime.rfc822Layers(NestedMime.OVERFLOWS_THE_PARSER)
                .getBytes(StandardCharsets.US_ASCII);

        assertNull(SesMimeParser.parse(mime));
    }

    @Test
    void nestingOverTheLimitIsNull() {
        byte[] mime = NestedMime.rfc822Layers(MimeMessages.MAX_NESTING_DEPTH).getBytes(StandardCharsets.US_ASCII);

        assertNull(SesMimeParser.parse(mime));
    }

    @Test
    void morePartsThanTheLimitIsNull() {
        StringBuilder mime = new StringBuilder("Content-Type: multipart/mixed; boundary=b\r\n\r\n");
        for (int i = 0; i <= MimeMessages.MAX_PART_COUNT; i++) {
            mime.append("--b\r\nContent-Type: text/plain\r\n\r\nx\r\n");
        }
        mime.append("--b--\r\n");

        assertNull(SesMimeParser.parse(mime.toString().getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void nullInputIsNull() {
        assertNull(SesMimeParser.parse(null));
    }
}
