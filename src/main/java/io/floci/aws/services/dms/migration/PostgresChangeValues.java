package io.floci.aws.services.dms.migration;

import java.util.regex.Pattern;

/**
 * Turns the text PostgreSQL decodes a change's value to into the text the full load stages for the same column, so
 * a row replicated as a change is the row the load would have copied. The decoding session reads in UTC and in ISO
 * date style.
 */
final class PostgresChangeValues {

    private static final Pattern TIME_ZONE_OFFSET = Pattern.compile("[+-]\\d{2}(:\\d{2}(:\\d{2})?)?(?<era> BC)?$");

    private PostgresChangeValues() {
    }

    /** The staged text of {@code text}, a value of {@code column}; {@code null} stays {@code null}. */
    static String staged(SourceColumn column, String text) {
        if (text == null) {
            return null;
        }
        return switch (column.sourceType()) {
            case "bytea" -> text.startsWith("\\x") ? text.substring(2) : text;
            case "money" -> money(text);
            case "timetz" -> withoutOffset(text);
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

    /** {@code $1,234.50} and {@code ($5.00)} as the numbers the load casts the column to. */
    private static String money(String text) {
        boolean negative = text.startsWith("(") || text.startsWith("-");
        String digits = text.replaceAll("[^0-9.]", "");
        return negative ? "-" + digits : digits;
    }
}
