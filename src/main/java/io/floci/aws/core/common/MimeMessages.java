package io.floci.aws.core.common;

import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Header;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.address.Address;
import org.apache.james.mime4j.dom.address.AddressList;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.field.address.LenientAddressParser;
import org.apache.james.mime4j.message.DefaultMessageBuilder;
import org.apache.james.mime4j.stream.Field;
import org.apache.james.mime4j.stream.MimeConfig;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Parses client-supplied MIME (SES raw messages, EKS user data) within fixed limits on its shape, so a
 * message cannot make the emulator build an unbounded object graph before anything accepts or rejects it.
 *
 * <p>The part limit is SES's quota of 500 MIME parts, which is not adjustable
 * (https://docs.aws.amazon.com/ses/latest/dg/quotas.html). The nesting depth and the message-wide header
 * budgets are mime4j's own defaults, which SES documents no counterpart for, and the line and per-entity
 * header limits keep the values mime4j has always used. All are set explicitly so that a mime4j upgrade
 * does not move them.
 */
public final class MimeMessages {

    /** MIME entities (body parts and embedded messages) in one message, the top level not counted: SES's quota. */
    public static final int MAX_PART_COUNT = 500;

    /** Multiparts and embedded messages nested inside each other. */
    public static final int MAX_NESTING_DEPTH = 64;

    /** Header fields across every entity of the message. */
    public static final int MAX_TOTAL_HEADER_COUNT = 16_384;

    /** Header bytes across every entity of the message. */
    public static final long MAX_TOTAL_HEADER_LENGTH = 1024 * 1024;

    static final MimeConfig CONFIG = MimeConfig.custom()
            .setMaxLineLen(1000)
            .setMaxHeaderCount(1000)
            .setMaxHeaderLen(10_000)
            .setMaxPartCount(MAX_PART_COUNT)
            .setMaxNestingDepth(MAX_NESTING_DEPTH)
            .setMaxTotalHeaderCount(MAX_TOTAL_HEADER_COUNT)
            .setMaxTotalHeaderLen(MAX_TOTAL_HEADER_LENGTH)
            .build();

    private static final Logger LOG = Logger.getLogger(MimeMessages.class);

    private MimeMessages() {
    }

    /**
     * Parses {@code input} leniently. A message over a limit fails with an {@link IOException} (mime4j's
     * {@code MimeIOException}) as soon as the parser reaches the limit, without reading the rest.
     */
    public static Message parse(InputStream input) throws IOException {
        DefaultMessageBuilder builder = new DefaultMessageBuilder();
        builder.setMimeEntityConfig(CONFIG);
        return builder.parseMessage(input);
    }

    /**
     * The trimmed value of the first instance of each header {@code names} gives that the raw message {@code raw} has,
     * in that order, reading its header block alone; none for a blank value, or a message whose header cannot be read.
     * The message may be base64-encoded or plain ({@link #decodeRaw}). SES reads its {@code X-SES-*} headers so: "If
     * you include multiple instances of an X-header, Amazon SES uses only the first instance."
     */
    public static List<String> firstHeaders(String raw, List<String> names) {
        Header header = header(raw, names);
        if (header == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String name : names) {
            String value = headerValue(header, name);
            if (value != null) {
                values.add(value);
            }
        }
        return values;
    }

    /**
     * The trimmed value of every instance of each header {@code names} gives that the raw message {@code raw} has, in
     * that order and each header's in the message's, reading its header block alone as {@link #firstHeaders} does;
     * none for a blank value.
     */
    public static List<String> everyHeader(String raw, List<String> names) {
        Header header = header(raw, names);
        if (header == null) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String name : names) {
            for (Field field : header.getFields(name)) {
                String value = field.getBody() == null ? "" : field.getBody().trim();
                if (!value.isEmpty()) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static Header header(String raw, List<String> names) {
        if (raw == null || raw.isBlank() || names.isEmpty()) {
            return null;
        }
        try {
            DefaultMessageBuilder builder = new DefaultMessageBuilder();
            builder.setMimeEntityConfig(CONFIG);
            return builder.parseHeader(new ByteArrayInputStream(decodeRaw(raw)));
        } catch (Exception e) {
            LOG.debugv("MIME header could not be parsed: {0}", e.toString());
            return null;
        }
    }

    /**
     * The addr-spec of a mailbox, bare ({@code user@example.com}) or behind a display name
     * ({@code "Me" <user@example.com>}), as SES reads the address a send names and sends from: its comments dropped,
     * quoted text kept, then what its last angle-addr outside quotes holds where the mailbox ends with one, else what
     * is left, trimmed either way, so a malformed value stays as it is. An empty angle-addr, the null reverse-path
     * {@code <>}, holds none. An IAM condition key holding a send's address reads it so, as the send does.
     */
    public static String addrSpec(String mailbox) {
        String withoutComments = stripComments(mailbox).text().trim();
        int open = lastUnquotedAngle(withoutComments);
        if (open >= 0 && withoutComments.endsWith(">")) {
            return withoutComments.substring(open + 1, withoutComments.length() - 1).trim();
        }
        return withoutComments;
    }

    /**
     * The display name of the first mailbox of an address list that has one ({@code Me} of
     * {@code "Me" <me@example.com>}), a group's mailboxes aside; null when none has one. The list is read as
     * {@link #addresses} reads it.
     */
    public static String displayName(String value) {
        AddressList list = addressList(value);
        if (list == null) {
            return null;
        }
        for (Address address : list) {
            if (address instanceof Mailbox mailbox && mailbox.getName() != null) {
                return mailbox.getName();
            }
        }
        return null;
    }

    /**
     * The index of the last {@code <} outside a quoted string, so a quoted local part holding a
     * {@code <} is not mistaken for the start of the angle-bracketed address; -1 when there is none.
     */
    public static int lastUnquotedAngle(String mailbox) {
        int open = -1;
        boolean quoted = false;
        for (int i = 0; i < mailbox.length(); i++) {
            char c = mailbox.charAt(i);
            if (quoted && c == '\\') {
                i++;
            } else if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == '<') {
                open = i;
            }
        }
        return open;
    }

    /**
     * Every mailbox each instance of the header lines {@code names} lists in the raw message {@code raw}, in that order
     * and each line's instances in the message's, reading its header block alone as {@link #everyHeader} does: a raw
     * send's recipients, "any address on the To:, CC:, or BCC: lines" ({@link #everyMailbox(Header, String)}). None
     * for a message whose header cannot be read.
     */
    public static List<Mailbox> everyMailbox(String raw, List<String> names) {
        Header header = header(raw, names);
        if (header == null) {
            return List.of();
        }
        List<Mailbox> found = new ArrayList<>();
        for (String name : names) {
            found.addAll(everyMailbox(header, name));
        }
        return found;
    }

    /**
     * Every mailbox each instance of the header line {@code name} lists in {@code header}, in the message's order, each
     * line read as an address list as {@link #mailboxes} reads one. The recipients a raw send naming no
     * {@code Destinations} delivers to and the ones its {@code ses:Recipients} holds, as AWS's emulator of SES reads
     * them for both: every instance of each of its {@code To}, {@code Cc} and {@code Bcc} lines.
     */
    public static List<Mailbox> everyMailbox(Header header, String name) {
        List<Mailbox> found = new ArrayList<>();
        for (Field field : header.getFields(name)) {
            String body = field.getBody() == null ? "" : field.getBody().trim();
            if (!body.isEmpty()) {
                found.addAll(mailboxes(body));
            }
        }
        return found;
    }

    /**
     * The address of every mailbox an address list names, a group's included, in order ({@code a@example.com},
     * {@code b@example.com} of {@code A <a@example.com>, b@example.com}). The list is read with the lenient RFC 5322
     * address parser {@link #parse} reads a message's address fields with, so it names the mailboxes the message's
     * own {@code To} does.
     */
    public static List<String> addresses(String value) {
        return mailboxes(value).stream().map(Mailbox::getAddress).toList();
    }

    /**
     * Every mailbox an address list names, a group's included, in order, read as {@link #addresses} reads the list:
     * a message is sent from the first mailbox of its From line ({@code A <a@example.com>} of
     * {@code A <a@example.com>, b@example.com}), as a raw send reads it.
     */
    public static List<Mailbox> mailboxes(String value) {
        AddressList list = addressList(value);
        return list == null ? List.of() : List.copyOf(list.flatten());
    }

    private static AddressList addressList(String value) {
        try {
            return LenientAddressParser.DEFAULT.parseAddressList(value);
        } catch (RuntimeException e) {
            LOG.debugv("Address list could not be parsed: {0}", e.toString());
            return null;
        }
    }

    /**
     * The trimmed body of the first {@code name} field on {@code entity}, or {@code null} when the
     * field is absent or blank.
     */
    public static String headerValue(Entity entity, String name) {
        return headerValue(entity.getHeader(), name);
    }

    private static String headerValue(Header header, String name) {
        if (header == null) {
            return null;
        }
        Field field = header.getField(name);
        if (field == null || field.getBody() == null) {
            return null;
        }
        String value = field.getBody().trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * Decodes a raw message such as SES's {@code RawMessage.Data} blob, which SDK callers send base64-encoded but
     * which Floci also accepts as plain RFC 5322 text.
     *
     * <p>The alphabet is checked before decoding rather than relying on the decoder to reject
     * plain text: {@link Base64#getMimeDecoder()} skips characters outside the base64 alphabet, so
     * a plain-text message decodes into garbage whenever the remaining alphabet characters happen
     * to form a valid length. A real RFC 5322 message always carries a header separator, which is
     * not in the alphabet, so the check separates the two cases reliably.
     */
    public static byte[] decodeRaw(String data) {
        if (looksBase64Encoded(data)) {
            try {
                return Base64.getMimeDecoder().decode(data);
            } catch (IllegalArgumentException e) {
                LOG.debugv("Raw message looked base64-encoded but did not decode, treating it as plain text");
            }
        }
        return data.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean looksBase64Encoded(String data) {
        boolean sawPayload = false;
        for (int i = 0; i < data.length(); i++) {
            char c = data.charAt(i);
            if (c == '\r' || c == '\n' || c == ' ' || c == '\t' || c == '=') {
                continue;
            }
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '+' || c == '/') {
                sawPayload = true;
                continue;
            }
            return false;
        }
        return sawPayload;
    }

    /**
     * A mailbox with its comments taken out: what is left, quoted text kept as written; the first comment's text; and
     * where, in the mailbox as given, its phrase starts and its last angle bracket outside quotes and comments opens,
     * -1 when it has none.
     */
    public record Stripped(String text, String firstComment, int phraseStart, int lastAngle) {
    }

    /** {@code mailbox} with its comments, nested ones included, taken out, as {@link Stripped} gives it. */
    public static Stripped stripComments(String mailbox) {
        StringBuilder out = new StringBuilder();
        String firstComment = null;
        int commentStart = -1;
        int phraseStart = -1;
        int lastAngle = -1;
        boolean quoted = false;
        int commentDepth = 0;
        for (int i = 0; i < mailbox.length(); i++) {
            char c = mailbox.charAt(i);
            if ((quoted || commentDepth > 0) && c == '\\' && i + 1 < mailbox.length()) {
                if (commentDepth == 0) {
                    out.append(c).append(mailbox.charAt(i + 1));
                }
                i++;
                continue;
            }
            if (commentDepth > 0) {
                if (c == '(') {
                    commentDepth++;
                } else if (c == ')' && --commentDepth == 0 && firstComment == null) {
                    firstComment = mailbox.substring(commentStart, i);
                }
                continue;
            }
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == '(') {
                commentDepth = 1;
                commentStart = i + 1;
                continue;
            } else if (!quoted && c == '<') {
                lastAngle = i;
            }
            if (phraseStart < 0 && !Character.isWhitespace(c)) {
                phraseStart = i;
            }
            out.append(c);
        }
        return new Stripped(out.toString(), firstComment, phraseStart, lastAngle);
    }
}
