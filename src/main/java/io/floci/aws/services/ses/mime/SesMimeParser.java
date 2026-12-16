package io.floci.aws.services.ses.mime;

import io.floci.aws.core.common.MimeMessages;
import org.apache.james.mime4j.dom.Message;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;

/** The lenient MIME parse the send path runs once and shares between header extraction and the content scan. */
public final class SesMimeParser {

    private static final Logger LOG = Logger.getLogger(SesMimeParser.class);

    private SesMimeParser() {
    }

    /**
     * Parses MIME bytes, or returns {@code null} for anything the parser cannot read, a message over
     * the {@link MimeMessages} limits included.
     */
    public static Message parse(byte[] mimeBytes) {
        try {
            return MimeMessages.parse(new ByteArrayInputStream(mimeBytes));
        } catch (Exception | StackOverflowError e) {
            // The caller treats an unparseable message as such, so the reason is only worth a debug
            // line. The nesting limit stops a hostile depth before mime4j, which nests a reader per
            // forwarded message, overflows the stack; the Error is still caught as a backstop.
            LOG.debugv("MIME message could not be parsed: {0}", e.toString());
            return null;
        }
    }
}
