package io.floci.aws.core.common;

import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Header;
import org.apache.james.mime4j.dom.Message;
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
        if (raw == null || raw.isBlank() || names.isEmpty()) {
            return List.of();
        }
        Header header;
        try {
            DefaultMessageBuilder builder = new DefaultMessageBuilder();
            builder.setMimeEntityConfig(CONFIG);
            header = builder.parseHeader(new ByteArrayInputStream(decodeRaw(raw)));
        } catch (Exception e) {
            LOG.debugv("MIME header could not be parsed: {0}", e.toString());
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
}
