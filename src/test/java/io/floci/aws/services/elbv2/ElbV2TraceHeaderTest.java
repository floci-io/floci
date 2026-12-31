package io.floci.aws.services.elbv2;

import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.TestPatterns.XRAY_TRACE_ID_PATTERN;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

class ElbV2TraceHeaderTest {

    private static final String ROOT = "Root=1-67891233-abcdef012345678912345678";
    private static final String OLD_SELF = "1-67891233-000000000000000000000000";

    @Test
    void absentHeaderGetsARootField() {
        assertThat(ElbV2TraceHeader.next("", false), matchesPattern("Root=" + XRAY_TRACE_ID_PATTERN));
    }

    @Test
    void rootFieldGetsASelfFieldInFrontOfIt() {
        assertThat(ElbV2TraceHeader.next(ROOT, false), matchesPattern("Self=" + XRAY_TRACE_ID_PATTERN + ";" + ROOT));
    }

    @Test
    void customFieldsArePreserved() {
        assertThat(ElbV2TraceHeader.next(ROOT + ";CalledFrom=app", false),
                matchesPattern("Self=" + XRAY_TRACE_ID_PATTERN + ";" + ROOT + ";CalledFrom=app"));
    }

    @Test
    void existingSelfFieldIsUpdatedInPlace() {
        String updated = ElbV2TraceHeader.next("Self=" + OLD_SELF + ";" + ROOT, false);

        assertThat(updated, matchesPattern("Self=" + XRAY_TRACE_ID_PATTERN + ";" + ROOT));
        assertThat(updated, not(matchesPattern(".*" + OLD_SELF + ".*")));
    }

    @Test
    void customFieldsWithoutARootGetARootField() {
        assertThat(ElbV2TraceHeader.next("CalledFrom=app", false),
                matchesPattern("Root=" + XRAY_TRACE_ID_PATTERN + ";CalledFrom=app"));
    }

    @Test
    void oversizedRequestIsRewrittenToARootField() {
        assertThat(ElbV2TraceHeader.next(ROOT + ";CalledFrom=app", true),
                matchesPattern("Root=" + XRAY_TRACE_ID_PATTERN));
    }

    @Test
    void updateMeasuresTheRequestHeaders() {
        MultiMap small = MultiMap.caseInsensitiveMultiMap().add("x-amzn-trace-id", ROOT);
        ElbV2TraceHeader.update(small);
        assertThat(small.get(ElbV2TraceHeader.NAME), matchesPattern("Self=" + XRAY_TRACE_ID_PATTERN + ";" + ROOT));

        MultiMap large = MultiMap.caseInsensitiveMultiMap()
                .add("x-amzn-trace-id", ROOT)
                .add("X-Large", "x".repeat(8 * 1024));
        ElbV2TraceHeader.update(large);
        assertThat(large.get(ElbV2TraceHeader.NAME), matchesPattern("Root=" + XRAY_TRACE_ID_PATTERN));
    }
}
