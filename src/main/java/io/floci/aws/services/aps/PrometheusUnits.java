package io.floci.aws.services.aps;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Prometheus's durations and sizes, as its configuration files give them. */
final class PrometheusUnits {

    private static final Pattern DURATION = Pattern.compile(
            "(?:(\\d+)y)?(?:(\\d+)w)?(?:(\\d+)d)?(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?(?:(\\d+)ms)?");
    private static final List<Duration> DURATION_UNITS = List.of(Duration.ofDays(365), Duration.ofDays(7),
            Duration.ofDays(1), Duration.ofHours(1), Duration.ofMinutes(1), Duration.ofSeconds(1),
            Duration.ofMillis(1));
    /** One element of a size: digits, a fraction or not, and the unit up to the next digit or point. */
    private static final Pattern SIZE_ELEMENT = Pattern.compile("([0-9]*)(?:\\.([0-9]*))?([^.0-9]*)");
    /** The units alecthomas/units' {@code ParseBase2Bytes} tries first, then the older ones: both base 2. */
    private static final List<Map<String, Double>> SIZE_UNITS = List.of(sizeUnits("iB"), sizeUnits("B"));

    private PrometheusUnits() {
    }

    /**
     * A Prometheus duration ({@code 1m30s}), or null for text Prometheus would not read as one, a duration too long
     * for it among them.
     */
    static Duration duration(String text) {
        if (text == null) {
            return null;
        }
        if (text.equals("0")) {
            return Duration.ZERO;
        }
        Matcher matcher = DURATION.matcher(text);
        if (text.isEmpty() || !matcher.matches()) {
            return null;
        }
        Duration total = Duration.ZERO;
        try {
            for (int unit = 0; unit < DURATION_UNITS.size(); unit++) {
                if (matcher.group(unit + 1) != null) {
                    total = total.plus(DURATION_UNITS.get(unit).multipliedBy(Long.parseLong(matcher.group(unit + 1))));
                }
            }
        } catch (NumberFormatException | ArithmeticException expected) {
            // Past what Prometheus reads too: it refuses the value.
            return null;
        }
        return total;
    }

    /**
     * A Prometheus size as it reads one, with alecthomas/units' {@code ParseBase2Bytes}: a sign or none, then numbers,
     * each with a fraction or not and its unit, summed ({@code 50MB}, {@code 1.5GB}, {@code 1GB512MB}), every unit
     * {@code B} or {@code KiB} to {@code EiB}, or else every one {@code B} or {@code KB} to {@code EB}, both base 2; or
     * {@code 0}. Null for text it would not read as one, a size past what it holds among them.
     */
    static Long bytes(String text) {
        if (text == null) {
            return null;
        }
        for (Map<String, Double> units : SIZE_UNITS) {
            Long size = bytes(text, units);
            if (size != null) {
                return size;
            }
        }
        return null;
    }

    /** {@code ParseUnit} of alecthomas/units with {@code units}: the size, or null where it gives an error. */
    private static Long bytes(String text, Map<String, Double> units) {
        String rest = text;
        boolean negative = false;
        if (!rest.isEmpty() && (rest.charAt(0) == '-' || rest.charAt(0) == '+')) {
            negative = rest.charAt(0) == '-';
            rest = rest.substring(1);
        }
        if (rest.equals("0")) {
            return 0L;
        }
        if (rest.isEmpty()) {
            return null;
        }
        double total = 0;
        Matcher element = SIZE_ELEMENT.matcher(rest);
        int at = 0;
        while (at < rest.length()) {
            element.region(at, rest.length());
            if (!element.lookingAt()) {
                return null;
            }
            String whole = element.group(1);
            String fraction = element.group(2) == null ? "" : element.group(2);
            Double unit = units.get(element.group(3));
            if ((whole.isEmpty() && fraction.isEmpty()) || unit == null
                    || leadingInt(whole) == null || leadingInt(fraction) == null) {
                return null;
            }
            total += (leadingInt(whole) + leadingInt(fraction) / Math.pow(10, fraction.length())) * unit;
            at = element.end();
        }
        if (negative) {
            total = -total;
        }
        return total < -0x1p63 || total > Long.MAX_VALUE ? null : (long) total;
    }

    /** The number {@code digits} give, as {@code leadingInt} of alecthomas/units reads it; null where it overflows. */
    private static Long leadingInt(String digits) {
        long value = 0;
        for (int i = 0; i < digits.length(); i++) {
            if (value >= (Long.MAX_VALUE - 10) / 10) {
                return null;
            }
            value = value * 10 + digits.charAt(i) - '0';
        }
        return value;
    }

    /** {@code MakeUnitMap(suffix, "B", 1024)} of alecthomas/units: B, and K to E with {@code suffix}, base 2. */
    private static Map<String, Double> sizeUnits(String suffix) {
        return Map.of("B", 1d, "K" + suffix, 0x1p10, "M" + suffix, 0x1p20, "G" + suffix, 0x1p30, "T" + suffix, 0x1p40,
                "P" + suffix, 0x1p50, "E" + suffix, 0x1p60);
    }
}
