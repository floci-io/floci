package io.floci.aws.services.aps;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads Prometheus's text exposition format, in which Cortex serves its own metrics on {@code /metrics}: each sample's
 * metric name, labels and value, for the metric names asked for. Comments, timestamps and the samples of other names
 * are skipped. A line whose name and labels do not parse is skipped too, so a malformed sample costs only itself; one
 * whose value does not parse is read as not a number, so a reader still knows the series it is of.
 */
final class PrometheusTextFormat {

    /** A sample: its metric name, its labels and its value. */
    record Sample(String name, Map<String, String> labels, double value) {
    }

    private PrometheusTextFormat() {
    }

    static List<Sample> parse(String body, Set<String> names) {
        List<Sample> samples = new ArrayList<>();
        body.lines().forEach(line -> {
            int nameEnd = nameEnd(line);
            if (nameEnd > 0 && names.contains(line.substring(0, nameEnd))) {
                Sample sample = sample(line, nameEnd);
                if (sample != null) {
                    samples.add(sample);
                }
            }
        });
        return samples;
    }

    // Where the metric name ends: at its labels or at the blank before its value. A comment has no name.
    private static int nameEnd(String line) {
        if (line.startsWith("#")) {
            return -1;
        }
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '{' || c == ' ' || c == '\t') {
                return i;
            }
        }
        return -1;
    }

    private static Sample sample(String line, int nameEnd) {
        Map<String, String> labels = new LinkedHashMap<>();
        int i = nameEnd;
        if (line.charAt(i) == '{') {
            i = labels(line, i + 1, labels);
            if (i < 0) {
                return null;
            }
        }
        String[] rest = line.substring(i).trim().split("[ \t]+");
        return new Sample(line.substring(0, nameEnd), labels, value(rest[0]));
    }

    // Reads the labels from just after the opening brace, and gives the position after the closing one, or -1.
    private static int labels(String line, int start, Map<String, String> labels) {
        int i = start;
        while (true) {
            i = skipBlanks(line, i);
            if (i >= line.length()) {
                return -1;
            }
            if (line.charAt(i) == '}') {
                return i + 1;
            }
            int equals = line.indexOf('=', i);
            if (equals < 0 || equals + 1 >= line.length() || line.charAt(equals + 1) != '"') {
                return -1;
            }
            String name = line.substring(i, equals).trim();
            StringBuilder value = new StringBuilder();
            i = equals + 2;
            boolean closed = false;
            while (i < line.length() && !closed) {
                char c = line.charAt(i++);
                if (c == '"') {
                    closed = true;
                } else if (c == '\\' && i < line.length()) {
                    char escaped = line.charAt(i++);
                    value.append(escaped == 'n' ? '\n' : escaped);
                } else {
                    value.append(c);
                }
            }
            if (!closed || name.isEmpty()) {
                return -1;
            }
            labels.put(name, value.toString());
            i = skipBlanks(line, i);
            if (i < line.length() && line.charAt(i) == ',') {
                i++;
            }
        }
    }

    private static int skipBlanks(String line, int start) {
        int i = start;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static double value(String text) {
        return switch (text) {
            case "+Inf" -> Double.POSITIVE_INFINITY;
            case "-Inf" -> Double.NEGATIVE_INFINITY;
            case "NaN" -> Double.NaN;
            default -> {
                try {
                    yield Double.parseDouble(text);
                } catch (NumberFormatException ignored) {
                    // Not a number, as the class says of a value that does not parse.
                    yield Double.NaN;
                }
            }
        };
    }
}
