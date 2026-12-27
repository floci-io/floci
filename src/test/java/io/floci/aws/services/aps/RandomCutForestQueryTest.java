package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RandomCutForestQueryTest {

    @Test
    void theUserGuidesPreviewExampleGivesItsQueryAndSizes() {
        RandomCutForestQuery query = RandomCutForestQuery.fromPreview("RCF(avg(vector(time())), 8, 256)");

        assertEquals("avg(vector(time()))", query.query());
        assertEquals(new RcfSidecarClient.Settings(8, 256, null, null, null, null), query.settings());
    }

    @Test
    void emptyPositionsKeepTheirDefaultsAsTheUserGuidesRatioExampleLeavesThem() {
        RandomCutForestQuery query = RandomCutForestQuery.fromPreview("RCF(sum(rate(x[5m])),,,,,1.0,1.0)");

        assertEquals("sum(rate(x[5m]))", query.query());
        assertEquals(new RcfSidecarClient.Settings(8, 256, null, null, 1.0, 1.0), query.settings());
    }

    @Test
    void theMinimalSyntaxTakesEveryDefault() {
        assertEquals(new RcfSidecarClient.Settings(8, 256, null, null, null, null),
                RandomCutForestQuery.fromPreview(" RCF(max(up)) ").settings());
    }

    @Test
    void everySettingIsReadInItsPosition() {
        assertEquals(new RcfSidecarClient.Settings(16, 512, 5.0, 2.5, 0.1, 0.2),
                RandomCutForestQuery.fromPreview("RCF(sum(x), 16, 512, 5, 2.5, 0.1, 0.2)").settings());
    }

    @Test
    void aCommaOrParenthesisInsideALabelValueOrBracketIsTheQuerys() {
        RandomCutForestQuery query = RandomCutForestQuery.fromPreview(
                "RCF(sum by (job) (rate(x{path=\"/a,b)\"}[5m])), 4)");

        assertEquals("sum by (job) (rate(x{path=\"/a,b)\"}[5m]))", query.query());
        assertEquals(4, query.settings().shingleSize());
    }

    @Test
    void aCommentInThePreviewQueryIsTheQuerysAndItsCommasAndParenthesesSplitNothing() {
        RandomCutForestQuery query = RandomCutForestQuery.fromPreview(
                "RCF(sum(x) # by (a, b)\n, 4) # shingle 4");

        assertEquals("sum(x) # by (a, b)", query.query());
        assertEquals(4, query.settings().shingleSize());
        assertThrows(RandomCutForestQuery.InvalidException.class,
                () -> RandomCutForestQuery.fromPreview("RCF(sum(x) # closed here)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"avg(vector(time()))", "sum by (job) (rate(x[5m]))", "sum(rate(x[5m])) without (pod)",
        "quantile(0.9, latency)", "COUNT(up)", "stddev ( x )", "group(up) by (job)", "sum(up) # availability",
        "# latency\nsum(x)", "sum by (job) # per job\n(x)", "sum(x # a ( or )\n)"})
    void aQueryWrappedByAnAggregationOperatorIsTaken(String query) {
        assertDoesNotThrow(() -> RandomCutForestQuery.requireAggregation(query));
    }

    @ParameterizedTest
    @ValueSource(strings = {"rate(x[5m])", "sum(x) * 2", "sum_over_time(x[5m])", "topk(3, x)", "sum(x) + sum(y)",
        "count_values(\"v\", x)", "(sum(x))", "sum by (job)", "sum(x", "sum(x # )", "sum(x) # note\n* 2",
        "# sum(x)"})
    void aQueryNotWrappedByOneIsRefused(String query) {
        RandomCutForestQuery.InvalidException refused = assertThrows(RandomCutForestQuery.InvalidException.class,
                () -> RandomCutForestQuery.requireAggregation(query));
        assertThat(refused.getMessage(), containsString("avg, count, group, max, min, quantile, stddev, stdvar or sum"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"avg(x)", "RCF(avg(x)) + 1", "RCF()", "RCF(avg(x),1)", "RCF(avg(x),8,128)",
        "RCF(avg(x),8,2048)", "RCF(avg(x),eight)", "RCF(avg(x),8,256,-1)", "RCF(avg(x),8,256,1,1,1,1,1)",
        "RCF(avg(x{a=\"b)))"})
    void aPreviewQueryOutsideTheFunctionOrItsBoundsIsRefused(String query) {
        assertThrows(RandomCutForestQuery.InvalidException.class, () -> RandomCutForestQuery.fromPreview(query));
    }

    @Test
    void aDetectorsConfigurationGivesItsAmountsAndRatios() {
        RandomCutForestQuery query = RandomCutForestQuery.fromConfiguration(JacksonConfig.jsonMapper().readTree(
                "{\"randomCutForest\":{\"query\":\"avg(x)\",\"shingleSize\":4,\"sampleSize\":300,"
                        + "\"ignoreNearExpectedFromAbove\":{\"amount\":5},"
                        + "\"ignoreNearExpectedFromBelow\":{\"ratio\":0.2}}}"));

        assertEquals(new RcfSidecarClient.Settings(4, 300, 5.0, null, null, 0.2), query.settings());
    }
}
