package io.floci.aws.services.aps;

import io.floci.aws.services.aps.PrometheusTextFormat.Sample;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrometheusTextFormatTest {

    @Test
    void theSamplesOfTheNamesAskedForAreReadWithTheirLabelsAndValues() {
        String body = """
                # HELP up Whether the target is up.
                # TYPE up gauge
                up 1
                up{job="a"} 0 1735689600000
                other_total{job="a"} 3
                escaped{path="C:\\\\dir",quote="say \\"hi\\"",line="one\\ntwo",} 2.5e3
                spaced{a="1", b="2"}\t-7
                """;

        List<Sample> samples = PrometheusTextFormat.parse(body, Set.of("up", "escaped", "spaced"));

        assertEquals(List.of(
                new Sample("up", Map.of(), 1),
                new Sample("up", Map.of("job", "a"), 0),
                new Sample("escaped", Map.of("path", "C:\\dir", "quote", "say \"hi\"", "line", "one\ntwo"), 2500),
                new Sample("spaced", Map.of("a", "1", "b", "2"), -7)), samples);
    }

    @Test
    void infinitiesAndNotANumberAreReadALineWhoseLabelsDoNotParseIsSkippedAndAValueThatDoesNotIsNotANumber() {
        String body = """
                m{le="+Inf"} +Inf
                m -Inf
                m NaN
                m{unclosed="x} 1
                m{novalue=} 1
                m{a="1"}
                m twelve
                m 4
                """;

        List<Sample> samples = PrometheusTextFormat.parse(body, Set.of("m"));

        assertEquals(6, samples.size(), samples.toString());
        assertEquals(Map.of("le", "+Inf"), samples.get(0).labels());
        assertEquals(Double.POSITIVE_INFINITY, samples.get(0).value());
        assertEquals(Double.NEGATIVE_INFINITY, samples.get(1).value());
        assertTrue(Double.isNaN(samples.get(2).value()));
        assertEquals(Map.of("a", "1"), samples.get(3).labels());
        assertTrue(Double.isNaN(samples.get(3).value()));
        assertTrue(Double.isNaN(samples.get(4).value()));
        assertEquals(new Sample("m", Map.of(), 4), samples.get(5));
    }
}
