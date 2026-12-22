package io.floci.aws.services.dms.migration;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the text PostgreSQL decodes a change's value to into the text the full load stages for the same column, so
 * a row replicated as a change is the row the load would have copied. The decoding session reads in UTC, in ISO
 * date style and with {@code bytea_output = 'hex'}.
 */
final class PostgresChangeValues {

    private static final Pattern TIME_ZONE_OFFSET = Pattern.compile("[+-]\\d{2}(:\\d{2}(:\\d{2})?)?(?<era> BC)?$");
    private static final Pattern TIME_WITH_ZONE = Pattern.compile(
            "(?<time>\\d{2}:\\d{2}:\\d{2})(?<fraction>\\.\\d+)?(?<sign>[+-])(?<hours>\\d{2})(?::(?<minutes>\\d{2}))?"
                    + "(?::(?<seconds>\\d{2}))?");
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder()
            .appendPattern("HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .toFormatter();

    private PostgresChangeValues() {
    }

    /** The staged text of {@code text}, a value of {@code column}; {@code null} stays {@code null}. */
    static String staged(SourceColumn column, String text) {
        if (text == null) {
            return null;
        }
        return switch (column.sourceType()) {
            case "bool" -> "t".equals(text) ? "true" : "f".equals(text) ? "false" : text;
            case "bytea" -> text.startsWith("\\x") ? text.substring(2) : text;
            case "money" -> money(text);
            case "timetz" -> utcTime(text);
            case "timestamp" -> infinity(text, text);
            case "timestamptz" -> infinity(text, withoutOffset(text));
            default -> text;
        };
    }

    private static String infinity(String text, String finite) {
        return switch (text) {
            case "infinity" -> PostgresSourceCatalog.POSITIVE_INFINITY;
            case "-infinity" -> PostgresSourceCatalog.NEGATIVE_INFINITY;
            default -> finite;
        };
    }

    private static String withoutOffset(String text) {
        return TIME_ZONE_OFFSET.matcher(text).replaceFirst(result -> result.group("era") == null ? "" : " BC");
    }

    /** {@code 10:00:00+05:30} as {@code 04:30:00}, which is what {@code AT TIME ZONE 'UTC'} gives the load. */
    private static String utcTime(String text) {
        Matcher time = TIME_WITH_ZONE.matcher(text);
        if (!time.matches()) {
            return withoutOffset(text);
        }
        int offset = Integer.parseInt(time.group("hours")) * 3600
                + (time.group("minutes") == null ? 0 : Integer.parseInt(time.group("minutes")) * 60)
                + (time.group("seconds") == null ? 0 : Integer.parseInt(time.group("seconds")));
        String clock = time.group("time");
        // PostgreSQL accepts 24:00:00 as the end of the day, which LocalTime does not.
        boolean endOfDay = clock.startsWith("24:");
        LocalTime local = LocalTime.parse((endOfDay ? "00" + clock.substring(2) : clock)
                + (time.group("fraction") == null ? "" : time.group("fraction")));
        // A positive offset is ahead of UTC, so UTC is that much earlier.
        int east = "+".equals(time.group("sign")) ? offset : -offset;
        if (endOfDay && east == 0) {
            return "24:00:00";
        }
        return TIME.format(local.minusSeconds(east));
    }

    /** {@code $1,234.50} and {@code ($5.00)} as the numbers the load casts the column to. */
    private static String money(String text) {
        boolean negative = text.startsWith("(") || text.startsWith("-");
        String digits = text.replaceAll("[^0-9.]", "");
        return negative ? "-" + digits : digits;
    }
}
