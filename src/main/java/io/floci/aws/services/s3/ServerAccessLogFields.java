package io.floci.aws.services.s3;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * How the space-delimited fields of a server access log record are written, the same in S3's format and S3 Vectors':
 * {@code -} for one that is unknown or doesn't apply, the time in square brackets, and a header's value in quotes.
 */
public final class ServerAccessLogFields {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("'['dd/MMM/yyyy:HH:mm:ss Z']'", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    private ServerAccessLogFields() {
    }

    public static String time(Instant time) {
        return TIME.format(time);
    }

    /** {@code value}, or {@code -} for none and for one that would split the line, as a space would. */
    public static String field(String value) {
        return value == null || value.isEmpty() || value.chars().anyMatch(Character::isWhitespace) ? "-" : value;
    }

    /** {@code value} in quotes; the guides note it may carry unescaped quotes from the user's input. */
    public static String quoted(String value) {
        return "\"" + (value == null || value.isEmpty() ? "-" : value.replace('\n', ' ').replace('\r', ' ')) + "\"";
    }
}
