package io.floci.aws.services.athena;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * The names of floci-duck's zoned timestamp types: aliases of DuckDB's {@code TIMESTAMP WITH TIME ZONE}, which
 * holds an instant and no zone, that carry in their name the zone a value is shown in. Trino's
 * {@code timestamp with time zone} keeps that zone on each value, so a query's zone travels through DuckDB as
 * the type of the expression that names it.
 *
 * <p>A name is {@code tstz_} and the zone, whose ASCII letters and digits stand as they are and whose other
 * bytes are escaped: {@code _} is {@code __}, {@code /} is {@code _s}, {@code -} is {@code _m}, {@code +} is
 * {@code _p}, {@code :} is {@code _c} and any other byte is {@code _x} and two hex digits. So
 * {@code Asia/Tokyo} is {@code tstz_Asia_sTokyo} and {@code +05:45} is {@code tstz__p05_c45}. DuckDB matches a
 * type name whatever its case, so the prefix and the escapes are read in either; the letters of the zone come
 * back as written. The encoding is floci-duck's, which registers a type for each such name a request holds.
 */
final class ZonedTimestampTypes {

    private static final String PREFIX = "tstz_";
    private static final String OWN_ESCAPES = "_/-+:";

    private ZonedTimestampTypes() {
    }

    /** The type that stands for values shown in {@code zone}. */
    static String aliasFor(String zone) {
        StringBuilder alias = new StringBuilder(PREFIX);
        for (byte b : zone.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (isAsciiLetterOrDigit(c)) {
                alias.append(c);
                continue;
            }
            alias.append(switch (c) {
                case '_' -> "__";
                case '/' -> "_s";
                case '-' -> "_m";
                case '+' -> "_p";
                case ':' -> "_c";
                default -> "_x" + HexFormat.of().toHexDigits(b);
            });
        }
        return alias.toString();
    }

    /** The zone {@code duckType} stands for, or null when it is not a zoned timestamp type. */
    static String zoneOf(String duckType) {
        if (duckType == null || !duckType.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return null;
        }
        byte[] zone = new byte[duckType.length()];
        int length = 0;
        int i = PREFIX.length();
        while (i < duckType.length()) {
            char c = duckType.charAt(i++);
            if (c != '_') {
                if (!isAsciiLetterOrDigit(c)) {
                    return null;
                }
                zone[length++] = (byte) c;
                continue;
            }
            if (i == duckType.length()) {
                return null;
            }
            char escape = duckType.substring(i, i + 1).toLowerCase(Locale.ROOT).charAt(0);
            i++;
            switch (escape) {
                case '_' -> zone[length++] = '_';
                case 's' -> zone[length++] = '/';
                case 'm' -> zone[length++] = '-';
                case 'p' -> zone[length++] = '+';
                case 'c' -> zone[length++] = ':';
                case 'x' -> {
                    int value = hexByte(duckType, i);
                    // A character with a spelling of its own is never written in hex, so a name reads one way.
                    if (value < 0 || isAsciiLetterOrDigit((char) value) || OWN_ESCAPES.indexOf(value) >= 0) {
                        return null;
                    }
                    zone[length++] = (byte) value;
                    i += 2;
                }
                default -> {
                    return null;
                }
            }
        }
        return length == 0 ? null : new String(zone, 0, length, StandardCharsets.UTF_8);
    }

    /** {@code zone} as the zone database spells it, matched in any letter case; empty for a zone this JVM does not know. */
    static Optional<String> databaseSpelling(String zone) {
        return ZoneId.getAvailableZoneIds().stream().filter(zone::equalsIgnoreCase).findFirst();
    }

    private static int hexByte(String text, int at) {
        if (at + 2 > text.length() || !HexFormat.isHexDigit(text.charAt(at))
                || !HexFormat.isHexDigit(text.charAt(at + 1))) {
            return -1;
        }
        return HexFormat.fromHexDigits(text, at, at + 2);
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
    }
}
