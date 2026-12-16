package io.floci.aws.services.cloudwatch.metrics;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The parameters of a request to CloudWatch's Prometheus-compatible API, "passed in the URL query string for GET
 * requests, or as form-encoded body fields for POST requests". As Prometheus reads them, a POST's body fields come
 * before its URL's, so a single-valued parameter is the body's where both give it and {@code match[]} lists the body's
 * selectors first. As Go's form parser, which Prometheus reads them with, a body is read only when its content type is
 * {@code application/x-www-form-urlencoded}, and one longer than 10 MiB is refused: "http: POST too large".
 */
final class PromQlParameters {

    static final String MATCH = "match[]";
    static final String START = "start";
    static final String END = "end";
    static final String LIMIT = "limit";
    static final String QUERY = "query";
    static final String TIME = "time";
    static final String STEP = "step";
    /**
     * The parameters the API reads. A request's others are dropped as they are read, so a body of many fields the API
     * does not read holds nothing.
     */
    static final Set<String> NAMES = Set.of(MATCH, START, END, LIMIT, QUERY, TIME, STEP);
    /** The longest form body Go's form parser reads: "10 MB is a lot of text". */
    static final int MAX_FORM_BYTES = 10 << 20;

    private static final Pattern DECIMAL =
            Pattern.compile("[+-]?+(?:\\d++(?:\\.\\d*+)?+|\\.\\d++)(?:[eE][+-]?+\\d++)?+");
    /** A duration as Prometheus's {@code model.ParseDuration} reads one: each unit at most once, longest first. */
    private static final Pattern DURATION = Pattern.compile(
            "(?:(\\d++)y)?+(?:(\\d++)w)?+(?:(\\d++)d)?+(?:(\\d++)h)?+(?:(\\d++)m(?!s))?+(?:(\\d++)s)?+(?:(\\d++)ms)?+");
    private static final long[] DURATION_UNIT_MILLIS = {365L * 24 * 3_600_000, 7L * 24 * 3_600_000,
        24L * 3_600_000, 3_600_000, 60_000, 1_000, 1};
    /** The largest Unix time in seconds whose milliseconds a {@code long} holds. */
    private static final double MAX_SECONDS = Long.MAX_VALUE / 1000.0;

    private final Map<String, List<String>> values;

    private PromQlParameters(Map<String, List<String>> values) {
        this.values = values;
    }

    static PromQlParameters of(MultivaluedMap<String, String> query) {
        return of(query, null, null);
    }

    /** A request's parameters: its form-encoded body's, where it has one, then its URL query string's. */
    static PromQlParameters of(MultivaluedMap<String, String> query, MediaType contentType, InputStream body) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        if (body != null && contentType != null
                && contentType.isCompatible(MediaType.APPLICATION_FORM_URLENCODED_TYPE)) {
            String form = new String(read(body), StandardCharsets.UTF_8);
            int start = 0;
            while (start < form.length()) {
                int end = form.indexOf('&', start);
                String field = form.substring(start, end < 0 ? form.length() : end);
                int equals = field.indexOf('=');
                String key = decode(equals < 0 ? field : field.substring(0, equals));
                if (!field.isEmpty() && NAMES.contains(key)) {
                    String value = equals < 0 ? "" : decode(field.substring(equals + 1));
                    values.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
                }
                start = end < 0 ? form.length() : end + 1;
            }
        }
        if (query != null) {
            query.forEach((key, given) -> {
                if (NAMES.contains(key)) {
                    values.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(given);
                }
            });
        }
        return new PromQlParameters(values);
    }

    private static byte[] read(InputStream body) {
        try {
            byte[] bytes = body.readNBytes(MAX_FORM_BYTES + 1);
            if (bytes.length > MAX_FORM_BYTES) {
                throw PromQlException.badData("error parsing form values: http: POST too large");
            }
            return bytes;
        } catch (IOException e) {
            throw PromQlException.badData("error parsing form values: " + e.getMessage());
        }
    }

    private static String decode(String encoded) {
        try {
            return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw PromQlException.badData("error parsing form values: invalid URL escape in " + quote(encoded));
        }
    }

    /** The first value of a parameter, null when the request does not give it or gives it empty. */
    String first(String name) {
        List<String> given = values.get(name);
        return given == null || given.isEmpty() || given.getFirst().isEmpty() ? null : given.getFirst();
    }

    /**
     * The request's {@code match[]} selectors. With {@code required}, a request giving none is refused as Prometheus
     * refuses it, and with {@code namingMetric} one not selecting a metric by an exact match on its name is too.
     */
    /** How many characters the request's parameters hold, names and values. */
    long characters() {
        long characters = 0;
        for (Map.Entry<String, List<String>> parameter : values.entrySet()) {
            for (String value : parameter.getValue()) {
                characters += parameter.getKey().length() + value.length();
            }
        }
        return characters;
    }

    List<PromQlSelector> selectors(boolean required, boolean namingMetric) {
        List<String> given = values.getOrDefault(MATCH, List.of());
        if (given.isEmpty() && required) {
            throw PromQlException.badData("no match[] parameter provided");
        }
        List<PromQlSelector> selectors = new ArrayList<>(given.size());
        // The request's selectors share one budget for compiling their regular expressions.
        PromQlRegex.Budget regexes = new PromQlRegex.Budget();
        for (String text : given) {
            PromQlSelector selector = PromQlParser.selector(text, regexes);
            if (namingMetric && !selector.namesMetric()) {
                throw PromQlException.badData("selectors without a metric-name equal matcher are not supported: "
                        + quote(text));
            }
            selectors.add(selector);
        }
        return selectors;
    }

    /**
     * A time parameter in milliseconds, as Prometheus reads one: a Unix timestamp in seconds, which may have a
     * fraction and is read as a double, or an RFC 3339 timestamp. Null when the request does not give it and it is
     * not {@code required}; one whose milliseconds no {@code long} holds is refused as no timestamp.
     */
    Long time(String name, boolean required) {
        String text = first(name);
        if (text == null) {
            if (required) {
                throw PromQlException.badData("missing required parameter " + quote(name));
            }
            return null;
        }
        if (DECIMAL.matcher(text).matches()) {
            double seconds = Double.parseDouble(text);
            if (!Double.isFinite(seconds) || Math.abs(seconds) >= MAX_SECONDS) {
                throw unparsableTime(name, text);
            }
            return Math.round(seconds * 1000);
        }
        try {
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli();
        } catch (DateTimeParseException | ArithmeticException e) {
            throw unparsableTime(name, text);
        }
    }

    /**
     * A time parameter a range query requires, as Prometheus reads it: one the request does not give is read as an
     * empty value, which is no timestamp.
     */
    long requiredTime(String name) {
        Long time = time(name, false);
        if (time == null) {
            throw unparsableTime(name, "");
        }
        return time;
    }

    /**
     * The {@code step} of a range query in milliseconds, as Prometheus reads it: seconds, which may have a fraction,
     * or a duration such as {@code 1m30s}; one of no time, or less than a millisecond, is refused.
     */
    long step() {
        String text = first(STEP);
        String given = text == null ? "" : text;
        long millis;
        if (DECIMAL.matcher(given).matches()) {
            double nanos = Double.parseDouble(given) * 1e9;
            // 2^63 nanoseconds, the double nearest Long.MAX_VALUE, is past what an int64 holds too.
            if (nanos >= Long.MAX_VALUE || nanos < Long.MIN_VALUE) {
                throw PromQlException.badData("invalid parameter \"step\": cannot parse " + quote(given)
                        + " to a valid duration. It overflows int64");
            }
            millis = (long) nanos / 1_000_000;
        } else {
            millis = duration(given);
        }
        if (millis <= 0) {
            throw PromQlException.badData("invalid parameter \"step\": zero or negative query resolution step "
                    + "widths are not accepted. Try a positive integer");
        }
        return millis;
    }

    private static long duration(String text) {
        Matcher matcher = DURATION.matcher(text);
        if (text.isEmpty() || !matcher.matches()) {
            throw unparsableDuration(text);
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
        } catch (ArithmeticException | NumberFormatException e) {
            throw unparsableDuration(text);
        }
        return millis;
    }

    private static PromQlException unparsableDuration(String text) {
        return PromQlException.badData("invalid parameter \"step\": cannot parse " + quote(text)
                + " to a valid duration");
    }

    /** The {@code limit} parameter, null when the request does not give it; outside 1 to {@code max} it is refused. */
    Integer limit(int max) {
        String text = first(LIMIT);
        if (text == null) {
            return null;
        }
        int limit;
        try {
            limit = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw PromQlException.badData("invalid parameter \"limit\": cannot parse " + quote(text)
                    + " to a valid integer");
        }
        if (limit < 1 || limit > max) {
            throw PromQlException.badData("invalid parameter \"limit\": must be from 1 to " + max);
        }
        return limit;
    }

    private static PromQlException unparsableTime(String name, String text) {
        return PromQlException.badData("invalid parameter " + quote(name) + ": cannot parse " + quote(text)
                + " to a valid timestamp");
    }

    static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
