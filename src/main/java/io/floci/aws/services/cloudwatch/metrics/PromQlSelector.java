package io.floci.aws.services.cloudwatch.metrics;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudwatch.metrics.PromQlParameters.quote;

/**
 * A PromQL series selector as Prometheus 3 writes one, which CloudWatch's PromQL follows ("CloudWatch uses PromQL based
 * on the Prometheus 3.0 specification. This includes support for UTF-8 metric names and label names"): a metric name,
 * label matchers in braces, or both. A name or label name may be quoted, which a name with a dot has to be
 * ({@code {"http.server.active_requests", "@resource.service.name"="myservice"}}), and a matcher is an exact match
 * ({@code =}), a negated one ({@code !=}), a regular expression match ({@code =~}) or a negated one ({@code !~}).
 *
 * <p>The user guide's PromQL limits refuse a matcher whose value, or whose label name, is longer than 5,000 bytes, with
 * a 400. As in Prometheus, a regular expression matches a whole value, a label the series does not carry matches as
 * the empty string, and a selector all of whose matchers match the empty string is refused, as it would select every
 * series.
 *
 * <p>A regular expression is RE2's, as Prometheus's are: the same syntax, so a backreference or a lookaround is refused
 * as Prometheus refuses it, and matching in time linear in the value, which no pattern can make backtrack.
 */
final class PromQlSelector {

    static final int MAX_MATCHER_BYTES = 5000;

    enum Op {
        EQUAL("="), NOT_EQUAL("!="), MATCH("=~"), NOT_MATCH("!~");

        private final String text;

        Op(String text) {
            this.text = text;
        }

        String text() {
            return text;
        }
    }

    /** One label matcher; {@code pattern} is the anchored regular expression of a regex matcher, null otherwise. */
    record Matcher(String name, Op op, String value, Pattern pattern) {

        static Matcher of(String name, Op op, String value) {
            Pattern pattern = null;
            if (op == Op.MATCH || op == Op.NOT_MATCH) {
                try {
                    pattern = Pattern.compile("^(?:" + value + ")$", Pattern.DOTALL);
                } catch (PatternSyntaxException e) {
                    throw PromQlException.badData("invalid regular expression " + quote(value) + ": "
                            + e.getDescription());
                }
            }
            return new Matcher(name, op, value, pattern);
        }

        /** Whether a label's value, null for a label the series does not carry, matches. */
        boolean matches(String labelValue) {
            String actual = labelValue == null ? "" : labelValue;
            return switch (op) {
                case EQUAL -> actual.equals(value);
                case NOT_EQUAL -> !actual.equals(value);
                case MATCH -> pattern.matcher(actual).matches();
                case NOT_MATCH -> !pattern.matcher(actual).matches();
            };
        }
    }

    private final List<Matcher> matchers;

    private PromQlSelector(List<Matcher> matchers) {
        this.matchers = List.copyOf(matchers);
    }

    List<Matcher> matchers() {
        return matchers;
    }

    /** Whether every matcher matches a series' label set, read with the user guide's aliases. */
    boolean matches(Map<String, String> labels) {
        return matches(labels, () -> { });
    }

    /** As {@link #matches(Map)}, running {@code beforeEach} before each matcher it evaluates. */
    boolean matches(Map<String, String> labels, Runnable beforeEach) {
        for (Matcher matcher : matchers) {
            beforeEach.run();
            if (!matcher.matches(PromQlSeries.label(labels, matcher.name()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the selector selects a metric by name, with an exact match on it: the metric name, {@code __name__} or
     * its alias {@code @datapoint.@name}, which GetSeries and QueryMetrics require ("Selectors without a metric-name
     * equal matcher are not supported").
     */
    boolean namesMetric() {
        return matchers.stream().anyMatch(matcher -> matcher.op() == Op.EQUAL && !matcher.value().isEmpty()
                && (PromQlSeries.NAME.equals(matcher.name()) || PromQlSeries.DATAPOINT_NAME.equals(matcher.name())));
    }

    static PromQlSelector parse(String text) {
        return new Parser(text).selector();
    }

    /** Refuses a label name or matcher value longer than the user guide's 5,000 bytes. */
    static void checkLength(String what, String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_MATCHER_BYTES) {
            throw PromQlException.badData(what + " exceeds the maximum length of " + MAX_MATCHER_BYTES + " bytes");
        }
    }

    private static final class Parser {

        private final String text;
        private int position;
        private String metricName;
        private boolean braces;
        private final List<Matcher> matchers = new ArrayList<>();

        Parser(String text) {
            this.text = text;
        }

        PromQlSelector selector() {
            skipSpace();
            if (position < text.length() && isMetricNameStart(text.charAt(position))) {
                setMetricName(identifier(true));
                skipSpace();
            }
            if (position < text.length() && text.charAt(position) == '{') {
                position++;
                braces = true;
                matchers();
            }
            skipSpace();
            if (position < text.length()) {
                throw error("unexpected character: " + quote(String.valueOf(text.charAt(position))));
            }
            if (metricName == null && !braces) {
                throw error("unexpected end of input");
            }
            if (metricName != null) {
                for (Matcher matcher : matchers) {
                    if (PromQlSeries.NAME.equals(matcher.name())) {
                        throw error("metric name must not be set twice: " + quote(metricName) + " or "
                                + quote(matcher.value()));
                    }
                }
                matchers.add(Matcher.of(PromQlSeries.NAME, Op.EQUAL, metricName));
            }
            if (matchers.stream().allMatch(matcher -> matcher.matches(""))) {
                throw error("vector selector must contain at least one non-empty matcher");
            }
            return new PromQlSelector(matchers);
        }

        private void matchers() {
            while (true) {
                skipSpace();
                if (position >= text.length()) {
                    throw error("unexpected end of input inside braces");
                }
                char next = text.charAt(position);
                if (next == '}') {
                    position++;
                    return;
                }
                if (isQuote(next)) {
                    String name = string();
                    skipSpace();
                    if (atOperator()) {
                        matcher(name);
                    } else {
                        setMetricName(name);
                    }
                } else if (isLabelNameStart(next)) {
                    String name = identifier(false);
                    skipSpace();
                    if (!atOperator()) {
                        throw error("unexpected character after label name " + quote(name));
                    }
                    matcher(name);
                } else {
                    throw error("unexpected character inside braces: " + quote(String.valueOf(next)));
                }
                skipSpace();
                if (position >= text.length()) {
                    throw error("unexpected end of input inside braces");
                }
                if (text.charAt(position) == ',') {
                    position++;
                } else if (text.charAt(position) != '}') {
                    throw error("expected comma or closing brace inside braces");
                }
            }
        }

        private void matcher(String name) {
            Op op = operator();
            skipSpace();
            if (position >= text.length() || !isQuote(text.charAt(position))) {
                throw error("expected a quoted string as the value of label " + quote(name));
            }
            String value = string();
            checkLength("label name", name);
            checkLength("label matcher value", value);
            matchers.add(Matcher.of(name, op, value));
        }

        private void setMetricName(String name) {
            if (metricName != null) {
                throw error("metric name must not be set twice: " + quote(metricName) + " or " + quote(name));
            }
            checkLength("metric name", name);
            metricName = name;
        }

        private boolean atOperator() {
            return position < text.length() && (text.charAt(position) == '=' || text.startsWith("!=", position)
                    || text.startsWith("!~", position));
        }

        private Op operator() {
            for (Op op : List.of(Op.MATCH, Op.NOT_MATCH, Op.NOT_EQUAL, Op.EQUAL)) {
                if (text.startsWith(op.text(), position)) {
                    position += op.text().length();
                    return op;
                }
            }
            throw error("expected a label matching operator");
        }

        private String identifier(boolean metric) {
            int start = position;
            while (position < text.length()) {
                char c = text.charAt(position);
                if (!(isLabelNameStart(c) || (c >= '0' && c <= '9') || (metric && c == ':'))) {
                    break;
                }
                position++;
            }
            return text.substring(start, position);
        }

        /**
         * A quoted string: Go's escapes in double or single quotes, none in backticks. A hexadecimal or octal escape is
         * one byte of the string's UTF-8, as in Go, so the octal escapes of bytes 303 and 251 spell {@code é}.
         */
        private String string() {
            char quote = text.charAt(position++);
            ByteArrayOutputStream value = new ByteArrayOutputStream();
            int start = position;
            while (true) {
                if (position >= text.length()) {
                    throw error("unterminated quoted string");
                }
                char c = text.charAt(position);
                if (c == quote || (quote != '`' && c == '\\')) {
                    value.writeBytes(text.substring(start, position).getBytes(StandardCharsets.UTF_8));
                    position++;
                    if (c == quote) {
                        return value.toString(StandardCharsets.UTF_8);
                    }
                    escape(quote, value);
                    start = position;
                    continue;
                }
                if (quote != '`' && c == '\n') {
                    throw error("unterminated quoted string");
                }
                position++;
            }
        }

        private void escape(char quote, ByteArrayOutputStream value) {
            if (position >= text.length()) {
                throw error("unterminated quoted string");
            }
            char c = text.charAt(position++);
            switch (c) {
                case 'a' -> value.write(0x07);
                case 'b' -> value.write('\b');
                case 'f' -> value.write('\f');
                case 'n' -> value.write('\n');
                case 'r' -> value.write('\r');
                case 't' -> value.write('\t');
                case 'v' -> value.write(0x0b);
                case '\\' -> value.write('\\');
                case 'x' -> value.write(digits(2, 16));
                case 'u' -> value.writeBytes(Character.toString(codePoint(digits(4, 16)))
                        .getBytes(StandardCharsets.UTF_8));
                case 'U' -> value.writeBytes(Character.toString(codePoint(digits(8, 16)))
                        .getBytes(StandardCharsets.UTF_8));
                default -> {
                    if (c == quote) {
                        value.write(c);
                    } else if (c >= '0' && c <= '7') {
                        position--;
                        int octal = digits(3, 8);
                        if (octal > 255) {
                            throw error("octal escape value > 255: " + octal);
                        }
                        value.write(octal);
                    } else {
                        throw error("unknown escape sequence " + quote("\\" + c));
                    }
                }
            }
        }

        private int digits(int count, int radix) {
            if (position + count > text.length()) {
                throw error("unterminated escape sequence");
            }
            try {
                int parsed = Integer.parseUnsignedInt(text.substring(position, position + count), radix);
                position += count;
                return parsed;
            } catch (NumberFormatException e) {
                throw error("illegal character in escape sequence");
            }
        }

        private int codePoint(int value) {
            if (!Character.isValidCodePoint(value) || (value >= 0xD800 && value <= 0xDFFF)) {
                throw error("escape sequence is an invalid Unicode code point");
            }
            return value;
        }

        private void skipSpace() {
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
        }

        private PromQlException error(String message) {
            return PromQlException.badData("1:" + (position + 1) + ": parse error: " + message);
        }

        private static boolean isQuote(char c) {
            return c == '"' || c == '\'' || c == '`';
        }

        private static boolean isLabelNameStart(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
        }

        private static boolean isMetricNameStart(char c) {
            return isLabelNameStart(c) || c == ':';
        }
    }
}
