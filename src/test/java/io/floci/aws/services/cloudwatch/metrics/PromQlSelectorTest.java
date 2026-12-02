package io.floci.aws.services.cloudwatch.metrics;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromQlSelectorTest {

    private static final SortedMap<String, String> ACTIVE = series(Map.of(
            "__name__", "http.server.active_requests",
            "@resource.service.name", "myservice",
            "@aws.region", "us-east-1",
            "cpu", "cpu0"));

    @Test
    void aQuotedNameAndQuotedLabelNamesSelectAsTheUserGuideWritesThem() {
        PromQlSelector selector = PromQlSelector.parse("{\"http.server.active_requests\", "
                + "\"@resource.service.name\"=\"myservice\", \"@aws.region\"=~\"us-.*\"}");

        assertTrue(selector.matches(ACTIVE));
        assertTrue(selector.namesMetric());
        assertEquals(List.of(
                PromQlSelector.Matcher.of("@resource.service.name", PromQlSelector.Op.EQUAL, "myservice").toString(),
                PromQlSelector.Matcher.of("@aws.region", PromQlSelector.Op.MATCH, "us-.*").toString(),
                PromQlSelector.Matcher.of("__name__", PromQlSelector.Op.EQUAL, "http.server.active_requests")
                        .toString()),
                selector.matchers().stream().map(PromQlSelector.Matcher::toString).toList());
    }

    @Test
    void theNameLabelAndADataPointAliasSelectTheSameSeries() {
        assertTrue(selects("{__name__=\"http.server.active_requests\"}", ACTIVE));
        assertTrue(selects("{\"@datapoint.@name\"=\"http.server.active_requests\"}", ACTIVE));
        assertTrue(PromQlSelector.parse("{\"@datapoint.@name\"=\"http.server.active_requests\"}").namesMetric());
        assertTrue(selects("{\"http.server.active_requests\", \"@datapoint.cpu\"=\"cpu0\"}", ACTIVE));
        assertTrue(selects("{\"http.server.active_requests\", cpu=\"cpu0\"}", ACTIVE));
        // A scoped label is not a data point attribute, so @datapoint. does not reach it.
        assertFalse(selects("{\"http.server.active_requests\", "
                + "\"@datapoint.@resource.service.name\"=\"myservice\"}", ACTIVE));
    }

    @Test
    void aBareMetricNameSelectsWithOrWithoutBraces() {
        SortedMap<String, String> up = series(Map.of("__name__", "up", "job", "api"));
        assertTrue(selects("up", up));
        assertTrue(selects(" up { job = 'api' , } ", up));
        assertTrue(selects("up{job!=\"web\"}", up));
        assertFalse(selects("up{job!~\"a.*\"}", up));
        assertTrue(PromQlSelector.parse("namespace:up:rate5m").namesMetric());
    }

    @Test
    void aRegularExpressionMatchesTheWholeValueAndAnAbsentLabelIsEmpty() {
        assertFalse(selects("{\"http.server.active_requests\", cpu=~\"cpu\"}", ACTIVE));
        assertTrue(selects("{\"http.server.active_requests\", cpu=~\"cpu.\"}", ACTIVE));
        assertTrue(selects("{\"http.server.active_requests\", missing=\"\"}", ACTIVE));
        assertFalse(selects("{\"http.server.active_requests\", missing!=\"\"}", ACTIVE));
        assertTrue(selects("{\"http.server.active_requests\", missing!~\".+\"}", ACTIVE));
    }

    @Test
    void stringsTakeGoEscapesInQuotesAndNoneInBackticks() {
        SortedMap<String, String> escaped = series(Map.of("__name__", "m", "path", "a\"b\\c\n\u00e9\u2603", "raw", "a\\nb"));
        assertTrue(selects("m{path=\"a\\\"b\\\\c\\n\\u00e9\\U00002603\"}", escaped));
        // A hexadecimal or octal escape is a byte of the value's UTF-8, as in Go: \303\251 is é.
        assertTrue(selects("m{path='a\"b\\\\c\\x0a\\303\\251\u2603'}", escaped));
        assertTrue(selects("m{raw=`a\\nb`}", escaped));
    }

    @Test
    void regularExpressionsAreRe2sAsPrometheusMatchesThem() {
        // RE2 matches in linear time, so a pattern that backtracks exponentially in Java's engine answers at once.
        SortedMap<String, String> attack = series(Map.of("__name__", "m", "x", "a".repeat(100_000) + "X"));
        assertFalse(selects("{\"m\", x=~\"((a+)+)+$\"}", attack));
        assertFalse(selects("{\"m\", x=~\"(.*a){12}$\"}", attack));
        assertTrue(selects("{\"m\", x=~\"a+X\"}", attack));
        // As in Prometheus, a backreference or a lookaround is no RE2 syntax, and the dot matches a newline.
        assertBadData("{\"m\", x=~\"(a)\\\\1\"}", "invalid regular expression");
        assertBadData("{\"m\", x=~\"a(?=b)\"}", "invalid regular expression");
        assertTrue(selects("{\"m\", x=~\"a.b\"}", series(Map.of("__name__", "m", "x", "a\nb"))));
    }

    @Test
    void aRegularExpressionGoWouldFindTooLargeIsRefusedBeforeItIsCompiled() {
        PromQlException large = assertThrows(PromQlException.class, () -> assertTimeoutPreemptively(
                Duration.ofSeconds(10), () -> PromQlSelector.parse("{\"m\", x=~\"((a{1000}){1000}){1000}\"}")));
        assertEquals("invalid regular expression \"((a{1000}){1000}){1000}\": expression too large",
                large.getMessage());
        assertBadData("{\"m\", x=~\"" + "(".repeat(1_001) + "a" + ")".repeat(1_001) + "\"}",
                "expression nests too deeply");
        // Each character a quoted block holds counts, as Go counts it.
        assertBadData("{\"m\", x=~\"((\\\\Q" + "a".repeat(4_900) + "\\\\E){1000}){1000}\"}", "expression too large");
        assertTrue(selects("{\"m\", x=~\"\\\\Qa.b\\\\E\"}", series(Map.of("__name__", "m", "x", "a.b"))));
        assertFalse(selects("{\"m\", x=~\"\\\\Qa.b\\\\E\"}", series(Map.of("__name__", "m", "x", "axb"))));
        // An empty group still counts, so repeating it does too, as Go refuses it.
        assertBadData("{\"m\", x=~\"((|){1000}){1000}\"}", "expression too large");
        // Within Go's bounds, counted repeats compile.
        assertTrue(selects("{\"m\", x=~\"(a{2}){3}\"}", series(Map.of("__name__", "m", "x", "aaaaaa"))));
    }

    @Test
    void aPatternIsSizedAsGoSizesItWithUnicodeClassesAtWhatRe2jCopies() {
        assertEquals(3, PromQlRegex.size("()"));
        assertEquals(5, PromQlRegex.size("(|)"));
        assertEquals(3, PromQlRegex.size("a|b"));
        assertEquals(3, PromQlRegex.size("a*"));
        assertEquals(2, PromQlRegex.size("a+?"));
        assertEquals(8, PromQlRegex.size("a{2,5}"));
        assertEquals(3, PromQlRegex.size("a{0,}"));
        assertEquals(4, PromQlRegex.size("a{3,}"));
        assertEquals(1, PromQlRegex.size("(?:a)"));
        assertEquals(1, PromQlRegex.size("(?i)a"));
        assertEquals(3, PromQlRegex.size("(?P<x>a)"));
        assertEquals(1, PromQlRegex.size("[a-z]"));
        assertEquals(PromQlRegex.UNICODE_CLASS_SIZE, PromQlRegex.size("\\pL"));
        assertEquals(1 + PromQlRegex.UNICODE_CLASS_SIZE, PromQlRegex.size("[\\pL]"));
        assertEquals(2 + PromQlRegex.UNICODE_CLASS_SIZE, PromQlRegex.size("[\\p{Greek}]"));
        // A request's Unicode classes spend its budget as the ranges re2j copies into each.
        assertTrue(selects("{\"m\", x=~\"" + "\\\\pL".repeat(700) + "|a\"}",
                series(Map.of("__name__", "m", "x", "a"))));
        assertBadData("{\"m\", x=~\"" + "\\\\pL".repeat(800) + "\"}", "may compile to at most 100000 instructions");
    }

    @Test
    void onlyAnExactMatchOnANonEmptyMetricNameNamesTheMetric() {
        assertFalse(PromQlSelector.parse("{__name__=~\"http.*\"}").namesMetric());
        assertFalse(PromQlSelector.parse("{\"@resource.service.name\"=\"myservice\"}").namesMetric());
        assertFalse(PromQlSelector.parse("{__name__!=\"up\", job=\"api\"}").namesMetric());
    }

    @Test
    void aSelectorPrometheusWouldRefuseIsBadData() {
        assertBadData("", "1:1: parse error: unexpected end of input");
        assertBadData("{}", "vector selector must contain at least one non-empty matcher");
        assertBadData("{job=\"\"}", "vector selector must contain at least one non-empty matcher");
        assertBadData("up{\"down\"}", "metric name must not be set twice: \"up\" or \"down\"");
        assertBadData("up{__name__=\"down\"}", "metric name must not be set twice: \"up\" or \"down\"");
        assertBadData("{\"up\", \"down\"}", "metric name must not be set twice: \"up\" or \"down\"");
        assertBadData("up{job=\"api\"", "unexpected end of input inside braces");
        assertBadData("up{job=\"api}", "unterminated quoted string");
        assertBadData("up{job=api}", "expected a quoted string as the value of label \"job\"");
        assertBadData("up{job}", "unexpected character after label name \"job\"");
        assertBadData("up{job=\"a\" env=\"b\"}", "expected comma or closing brace inside braces");
        assertBadData("up{job=\"\\q\"}", "unknown escape sequence \"\\\\q\"");
        assertBadData("up{job=~\"(\"}", "invalid regular expression \"(\"");
        assertBadData("up job", "unexpected character: \"j\"");
    }

    @Test
    void aMatcherValueOrLabelNameOverFiveThousandBytesIsRefused() {
        String atLimit = "a".repeat(PromQlSelector.MAX_MATCHER_BYTES);
        PromQlSelector.parse("{\"m\", job=\"" + atLimit + "\"}");
        PromQlSelector.parse("{\"m\", \"" + atLimit + "\"=\"v\"}");
        // The limit is in bytes: 2,501 two-byte characters are over it.
        assertBadData("{\"m\", job=\"" + "\u00e9".repeat(2501) + "\"}",
                "label matcher value exceeds the maximum length of 5000 bytes");
        assertBadData("{\"m\", \"" + atLimit + "a\"=\"v\"}", "label name exceeds the maximum length of 5000 bytes");
        assertBadData("{\"m\", job=~\"" + atLimit + "a\"}",
                "label matcher value exceeds the maximum length of 5000 bytes");
    }

    private static boolean selects(String selector, Map<String, String> series) {
        return PromQlSelector.parse(selector).matches(series);
    }

    private static void assertBadData(String selector, String message) {
        PromQlException error = assertThrows(PromQlException.class, () -> PromQlSelector.parse(selector));
        assertEquals(400, error.status());
        assertEquals("bad_data", error.errorType());
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    private static SortedMap<String, String> series(Map<String, String> labels) {
        return new TreeMap<>(labels);
    }
}
