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
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void headerFieldsSpreadAcrossPartsWithinTheMessageBudgetAreParsed() throws IOException {
        // 20 parts of 800 fields: each part is under its own limit of 1,000, the message under 16,384.
        assertEquals(20, ((Multipart) MimeMessages.parse(stream(partsWithHeaders(20, 800, 10))).getBody()).getCount());
    }

    @Test
    void headerFieldsSpreadAcrossPartsOverTheMessageBudgetAreRefused() {
        // 21 parts of 800 fields: still under 1,000 in every part, 16,800 in all.
        assertThrows(IOException.class, () -> MimeMessages.parse(stream(partsWithHeaders(21, 800, 10))));
    }

    @Test
    void headerBytesSpreadAcrossPartsWithinTheMessageBudgetAreParsed() throws IOException {
        // 4 parts of 270 fields of about 900 bytes: about 970 KB, under the 1 MB budget.
        assertEquals(4, ((Multipart) MimeMessages.parse(stream(partsWithHeaders(4, 270, 890))).getBody()).getCount());
    }

    @Test
    void headerBytesSpreadAcrossPartsOverTheMessageBudgetAreRefused() {
        // 4 parts of 300 such fields: about 1.08 MB in all, with no part near its own limits.
        assertThrows(IOException.class, () -> MimeMessages.parse(stream(partsWithHeaders(4, 300, 890))));
    }

    /**
     * The first instance of each header asked for, its name matched in any case, from a raw message base64-encoded
     * or plain: SES "uses only the first instance" of an X-header.
     */
    @Test
    void firstHeadersGivesTheFirstInstanceOfEachHeaderAskedFor() {
        String raw = "x-ses-source-arn: arn:a\r\nX-SES-SOURCE-ARN: arn:b\r\nX-SES-FROM-ARN:  arn:c \r\n"
                + "Subject: s\r\n\r\nbody";
        String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        for (String message : List.of(raw, encoded)) {
            assertEquals(List.of("arn:a", "arn:c"),
                    MimeMessages.firstHeaders(message, List.of("X-SES-SOURCE-ARN", "X-SES-FROM-ARN")));
        }
        assertEquals(List.of("arn:c"),
                MimeMessages.firstHeaders(raw, List.of("X-SES-RETURN-PATH-ARN", "X-SES-FROM-ARN")));
    }

    /** Every instance of each header asked for, in the order asked and each header's in the message's. */
    @Test
    void everyHeaderGivesEveryInstanceOfEachHeaderAskedFor() {
        String raw = "To: a@example.com\r\nCc: c@example.com\r\nTO: b@example.com, d@example.com\r\nTo: \r\n"
                + "Subject: s\r\n\r\nTo: body@example.com";
        String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        for (String message : List.of(raw, encoded)) {
            assertEquals(List.of("a@example.com", "b@example.com, d@example.com", "c@example.com"),
                    MimeMessages.everyHeader(message, List.of("To", "Cc", "Bcc")));
        }
        assertEquals(List.of(), MimeMessages.everyHeader("", List.of("To")));
    }

    /**
     * The addr-spec of a mailbox, as SES reads the address a send names: comments dropped, quoted text kept, then what
     * its last angle-addr outside quotes holds, else what is left, trimmed either way. A bracket inside a comment or a
     * quoted name is no angle-addr, and the null reverse-path holds no address.
     */
    @Test
    void addrSpecIsWhatTheLastAngleAddrOutsideCommentsAndQuotesHolds() {
        assertEquals("me@example.com", MimeMessages.addrSpec(" me@example.com "));
        assertEquals("me@example.com", MimeMessages.addrSpec("\"Me <x>\" < me@example.com >"));
        assertEquals("blocked@example.com",
                MimeMessages.addrSpec("Sender <blocked@example.com> (note <allowed@example.com>)"));
        assertEquals("blocked@example.com", MimeMessages.addrSpec("(<allowed@example.com>) blocked@example.com"));
        assertEquals("a@example.com, b@example.com", MimeMessages.addrSpec("a@example.com, b@example.com"));
        assertEquals("", MimeMessages.addrSpec("<>"));
        assertEquals("", MimeMessages.addrSpec("  "));
    }

    /** The display name of the first mailbox having one, a group's mailboxes aside; none without one. */
    @Test
    void displayNameIsTheFirstMailboxsOwn() {
        assertEquals("Me", MimeMessages.displayName("Me <me@example.com>"));
        assertEquals("Doe, John", MimeMessages.displayName("\"Doe, John\" <j@example.com>"));
        assertEquals("Second", MimeMessages.displayName("a@example.com, Second <b@example.com>"));
        assertEquals("Out", MimeMessages.displayName("Team: In <i@example.com>;, Out <o@example.com>"));
        assertNull(MimeMessages.displayName("me@example.com"));
        assertNull(MimeMessages.displayName(""));
    }

    @Test
    void lastUnquotedAngleSkipsQuotedLessThan() {
        assertEquals(8, MimeMessages.lastUnquotedAngle("Display <\"a<b\"@example.com>"));
        assertEquals(-1, MimeMessages.lastUnquotedAngle("\"a<b\"@example.com"));
        assertEquals(-1, MimeMessages.lastUnquotedAngle("a@example.com"));
    }

    /** Every mailbox an address list names, a group's included, in order. */
    @Test
    void addressesAreEveryMailboxOfTheList() {
        assertEquals(List.of("a@example.com", "b@example.com", "i@example.com"),
                MimeMessages.addresses("A <a@example.com>, b@example.com, Team: In <i@example.com>;"));
        assertEquals(List.of("j@example.com"), MimeMessages.addresses("\"Doe, John\" <j@example.com>"));
        assertEquals(List.of(), MimeMessages.addresses(""));
    }

    /**
     * Only the message's own header block is read: a header of a part, or a blank one, gives nothing, and so does a
     * header block the parser refuses, or no message at all.
     */
    @Test
    void firstHeadersReadsTheHeaderBlockAloneAndGivesNothingItCannotRead() {
        String inPart = "Content-Type: multipart/mixed; boundary=b\r\nX-SES-FROM-ARN:\r\n\r\n--b\r\n"
                + "X-SES-SOURCE-ARN: arn:a\r\n\r\nx\r\n--b--\r\n";
        List<String> names = List.of("X-SES-SOURCE-ARN", "X-SES-FROM-ARN");
        assertEquals(List.of(), MimeMessages.firstHeaders(inPart, names));
        assertEquals(List.of(), MimeMessages.firstHeaders("X-SES-SOURCE-ARN: " + "a".repeat(20_000)
                + "\r\n\r\nbody", names));
        assertEquals(List.of(), MimeMessages.firstHeaders("", names));
        assertEquals(List.of(), MimeMessages.firstHeaders(null, names));
    }

    private static String partsWithHeaders(int parts, int fieldsPerPart, int valueLength) {
        String field = "X-Pad: " + "a".repeat(valueLength) + "\r\n";
        StringBuilder mime = new StringBuilder("Content-Type: multipart/mixed; boundary=b\r\n\r\n");
        for (int i = 0; i < parts; i++) {
            mime.append("--b\r\n").append(field.repeat(fieldsPerPart)).append("Content-Type: text/plain\r\n\r\nx\r\n");
        }
        return mime.append("--b--\r\n").toString();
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
