package io.floci.aws.services.cloudwatch.metrics;

import com.google.re2j.Pattern;

import java.nio.charset.StandardCharsets;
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
            return of(name, op, value, new PromQlRegex.Budget());
        }

        /** A matcher, its regular expression, if it has one, compiled within the request's {@code regexes}. */
        static Matcher of(String name, Op op, String value, PromQlRegex.Budget regexes) {
            Pattern pattern = null;
            if (op == Op.MATCH || op == Op.NOT_MATCH) {
                try {
                    pattern = PromQlRegex.anchored(value, regexes);
                } catch (IllegalArgumentException e) {
                    throw PromQlException.badData("invalid regular expression " + quote(value) + ": " + e.getMessage());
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

    PromQlSelector(List<Matcher> matchers) {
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

    /** A series selector alone, as {@code match[]} gives one ({@link PromQlParser#selector}). */
    static PromQlSelector parse(String text) {
        return PromQlParser.selector(text);
    }

    /** Refuses a label name or matcher value longer than the user guide's 5,000 bytes. */
    static void checkLength(String what, String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_MATCHER_BYTES) {
            throw PromQlException.badData(what + " exceeds the maximum length of " + MAX_MATCHER_BYTES + " bytes");
        }
    }
}
