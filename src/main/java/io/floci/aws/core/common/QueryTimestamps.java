package io.floci.aws.core.common;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * The time filter a List request carries in its query string, read the one way by every service
 * that bounds a listing by time. {@link AwsJsonTimestamp} is the counterpart for a timestamp that
 * arrives in a rest-json body, where the member is a number rather than text a caller can mistype.
 *
 * <p>Backup, EMR Serverless and EMR Containers each kept a private copy of this parse. The copies
 * agreed on the shape and on the "must be a timestamp." message, and differed only in the error
 * code they named and in how much of the numeric form they accepted: Backup read whole epoch
 * seconds through {@code Long.parseLong}, which both rejected the fractional seconds an SDK sends
 * and answered a value past an {@code Instant}'s range with a 500, while the two EMR copies scaled a
 * decimal by a thousand. The fractional form covers whole seconds, so that is the form kept here,
 * and the ISO form keeps the offset an SDK sends in place of a trailing {@code Z}.
 */
public final class QueryTimestamps {

    private QueryTimestamps() {
    }

    /**
     * The instant {@code value} names, or {@code null} when the member was absent or blank, which
     * leaves that bound open. A value neither form reads answers {@code errorCode} with a 400
     * naming {@code member}, as each operation's own copy did, and a numeric value too large to be
     * an instant says so rather than failing as a 500 the way {@code Instant.ofEpochSecond} did.
     * Digits finer than a millisecond are dropped, as each EMR copy dropped them; a listing bound
     * does not distinguish them, and refusing them would reject a value those operations accepted.
     */
    public static Instant parse(String errorCode, String member, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeException notIso) {
            try {
                return Instant.ofEpochMilli(new BigDecimal(value).movePointRight(3).toBigInteger().longValueExact());
            } catch (NumberFormatException notEpoch) {
                throw new AwsException(errorCode, member + " must be a timestamp.", 400);
            } catch (ArithmeticException outOfRange) {
                throw new AwsException(errorCode, member + " is outside the timestamp range.", 400);
            }
        }
    }
}
