package io.floci.aws.core.common;

import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.message.DefaultMessageBuilder;
import org.apache.james.mime4j.stream.MimeConfig;

import java.io.IOException;
import java.io.InputStream;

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
}
