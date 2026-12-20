package io.floci.aws.core.common;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Times and durations as Prometheus's HTTP API reads them in its parameters, in milliseconds: CloudWatch's
 * Prometheus-compatible API reads its requests with them, and Amazon Managed Service for Prometheus's query logging
 * reads the parameters Cortex logged.
 */
public final class PrometheusTimes {

    private static final Pattern DECIMAL =
            Pattern.compile("[+-]?+(?:\\d++(?:\\.\\d*+)?+|\\.\\d++)(?:[eE][+-]?+\\d++)?+");
    /** A duration as Prometheus's {@code model.ParseDuration} reads one: each unit at most once, longest first. */
    private static final Pattern DURATION = Pattern.compile(
            "(?:(\\d++)y)?+(?:(\\d++)w)?+(?:(\\d++)d)?+(?:(\\d++)h)?+(?:(\\d++)m(?!s))?+(?:(\\d++)s)?+(?:(\\d++)ms)?+");
    private static final long[] DURATION_UNIT_MILLIS = {365L * 24 * 3_600_000, 7L * 24 * 3_600_000,
        24L * 3_600_000, 3_600_000, 60_000, 1_000, 1};
    /** The largest Unix time in seconds whose milliseconds a {@code long} holds. */
    private static final double MAX_SECONDS = Long.MAX_VALUE / 1000.0;

    private PrometheusTimes() {
    }

    /**
     * Whether {@code text} is a number as Go's {@code strconv.ParseFloat} reads one, a fraction or exponent included.
     */
    public static boolean isDecimal(String text) {
        return DECIMAL.matcher(text).matches();
    }

    /**
     * A timestamp in milliseconds: a Unix timestamp in seconds, which may have a fraction and is read as a double,
     * or an RFC 3339 timestamp. Empty for anything else, and for one whose milliseconds no {@code long} holds.
     */
    public static OptionalLong timeMillis(String text) {
        if (isDecimal(text)) {
            double seconds = Double.parseDouble(text);
            if (!Double.isFinite(seconds) || Math.abs(seconds) >= MAX_SECONDS) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(Math.round(seconds * 1000));
        }
        try {
            return OptionalLong.of(
                    OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli());
        } catch (DateTimeParseException | ArithmeticException expected) {
            // Neither a number nor an RFC 3339 timestamp, or past what a long holds: no timestamp, which the caller
            // answers as it reads one.
            return OptionalLong.empty();
        }
    }

    /**
     * A duration given in seconds, which may have a fraction, in whole milliseconds as Prometheus truncates its
     * nanoseconds; empty when {@code text} is no number, or its nanoseconds overflow an int64.
     */
    public static OptionalLong secondsDurationMillis(String text) {
        if (!isDecimal(text)) {
            return OptionalLong.empty();
        }
        double nanos = Double.parseDouble(text) * 1e9;
        // 2^63 nanoseconds, the double nearest Long.MAX_VALUE, is past what an int64 holds too.
        if (nanos >= Long.MAX_VALUE || nanos < Long.MIN_VALUE) {
            return OptionalLong.empty();
        }
        return OptionalLong.of((long) nanos / 1_000_000);
    }

    /**
     * A duration such as {@code 1m30s} in milliseconds, as Prometheus's {@code model.ParseDuration} reads it; empty for
     * anything else, the empty text included, and for one no {@code long} holds.
     */
    public static OptionalLong durationMillis(String text) {
        Matcher matcher = DURATION.matcher(text);
        if (text.isEmpty() || !matcher.matches()) {
            return OptionalLong.empty();
        }
        long millis = 0;
        try {
            for (int unit = 0; unit < DURATION_UNIT_MILLIS.length; unit++) {
                String amount = matcher.group(unit + 1);
                if (amount != null) {
                    millis = Math.addExact(millis, Math.multiplyExact(Long.parseLong(amount),
                            DURATION_UNIT_MILLIS[unit]));
                }
            }
        } catch (ArithmeticException | NumberFormatException expected) {
            // Past what a long holds: no duration, which the caller answers as it reads one.
            return OptionalLong.empty();
        }
        return OptionalLong.of(millis);
    }

    /**
     * A range query's {@code step} in milliseconds, as Prometheus reads one: seconds, which may have a fraction, or a
     * duration such as {@code 1m30s}. Empty when it is neither, or overflows.
     */
    public static OptionalLong stepMillis(String text) {
        return isDecimal(text) ? secondsDurationMillis(text) : durationMillis(text);
    }
}
