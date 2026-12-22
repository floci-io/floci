package io.floci.aws.services.aps;

import com.google.protobuf.UnknownFieldSet;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.aps.AnomalyDetectorScoring.QueryReply;
import io.floci.aws.services.aps.AnomalyDetectorScoring.Series;
import io.floci.aws.services.aps.RcfSidecarClient.Expected;
import io.floci.aws.services.aps.RcfSidecarClient.Point;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.xerial.snappy.Snappy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnomalyDetectorScoringTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final RcfSidecarClient.Settings DEFAULTS = new RcfSidecarClient.Settings(8, 256, null, null, null,
            null);

    private final CortexSidecarClient cortex = Mockito.mock(CortexSidecarClient.class);
    private final RcfSidecarClient rcf = Mockito.mock(RcfSidecarClient.class);
    private final AnomalyDetectorScoring scoring = new AnomalyDetectorScoring(cortex, rcf, JSON);

    @Test
    void aRangeQueryGoesToCortexAsTheTenantWithItsParametersEncoded() {
        when(cortex.forward(any(), eq("000000000000_ws-1"), eq("GET"), eq("api/v1/query_range"), any(), any(),
                isNull())).thenReturn(reply(200, "{\"status\":\"success\",\"data\":{\"result\":[]}}"));

        QueryReply reply = scoring.rangeQuery(() -> "http://cortex", "000000000000_ws-1", "sum(rate(x{a=\"b&c\"}[5m]))",
                "1735689600", "1735695000", "1m");

        assertTrue(reply.succeeded());
        verify(cortex).forward(any(), eq("000000000000_ws-1"), eq("GET"), eq("api/v1/query_range"),
                eq("query=sum%28rate%28x%7Ba%3D%22b%26c%22%7D%5B5m%5D%29%29&start=1735689600&end=1735695000&step=1m"),
                any(), isNull());
    }

    @Test
    void anAnswerCortexGivesAsTextIsReadAsPrometheusError() {
        when(cortex.forward(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(reply(503, "too many outstanding requests\n"));

        QueryReply reply = scoring.rangeQuery(() -> "http://cortex", "t", "sum(x)", "1", "2", "1");

        assertFalse(reply.succeeded());
        assertEquals(503, reply.status());
        assertEquals("too many outstanding requests", reply.body().path("error").asString());
    }

    @Test
    void theMatrixKeepsEveryFiniteValueInMillisecondsAndLeavesOutNaNAndInfinities() {
        JsonNode body = JSON.readTree("{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":["
                + "{\"metric\":{\"job\":\"api\"},\"values\":[[1735689600,\"1\"],[1735689660.5,\"NaN\"],"
                + "[1735689720.123,\"2.5\"],[1735689780,\"+Inf\"],[1735689840,\"-Inf\"]]}]}}");

        List<Series> series = AnomalyDetectorScoring.matrix(body);

        assertEquals(1, series.size());
        assertEquals("api", series.get(0).metric().path("job").asString());
        assertEquals(List.of(new Point(1735689600000L, 1.0), new Point(1735689720123L, 2.5)), series.get(0).points());
    }

    @Test
    void eachSeriesLosesTheForestsFirstScoredPointAndOneWithNoPointIsNotSent() {
        Series empty = new Series(JSON.createObjectNode(), List.of());
        Series full = new Series(JSON.createObjectNode(), List.of(new Point(1, 1.0), new Point(2, 2.0),
                new Point(3, 3.0)));
        when(rcf.detect(anyList(), eq(DEFAULTS))).thenReturn(List.of(List.of(
                new ScoredPoint(2, 2.0, 0.0, new Expected(2.0, 2.0, 2.0)),
                new ScoredPoint(3, 3.0, 0.5, new Expected(2.5, 2.0, 3.5)))));

        List<List<ScoredPoint>> scored = scoring.score(List.of(empty, full), DEFAULTS);

        assertEquals(List.of(), scored.get(0));
        assertEquals(List.of(new ScoredPoint(3, 3.0, 0.5, new Expected(2.5, 2.0, 3.5))), scored.get(1));
        verify(rcf).detect(List.of(full.points()), DEFAULTS);
    }

    @Test
    void theSidecarIsNotCalledWhenNoSeriesHasAPoint() {
        assertEquals(List.of(List.of()), scoring.score(List.of(new Series(null, List.of())), DEFAULTS));
        verify(rcf, never()).detect(anyList(), any());
    }

    /**
     * The user guide's PreviewAnomalyDetector answer: the original series, then the upper band, lower band and score,
     * labelled {@code anomaly_detector_preview}, from the first point scored, values printed as Java prints a double.
     */
    @Test
    void thePreviewFollowsEachSeriesWithItsBandsAndScoreAsTheUserGuidesExampleAnswers() {
        JsonNode cortexAnswer = JSON.readTree("{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\","
                + "\"result\":[{\"metric\":{},\"values\":[[1735689600,\"1735689600\"]]},"
                + "{\"metric\":{\"job\":\"short\"},\"values\":[[1735689600,\"1\"]]}]},\"warnings\":[\"w\"]}");
        List<List<ScoredPoint>> scored = List.of(
                List.of(new ScoredPoint(1735693500000L, 1735693500.0, 0.0,
                                new Expected(1735693600.0, 1735692800.0, 1735694300.0)),
                        new ScoredPoint(1735693560500L, 1735693560.0, 0.25,
                                new Expected(1735693600.0, 1735692900.0, 1735694500.0))),
                List.of());

        ObjectNode preview = scoring.preview(cortexAnswer, scored);

        assertEquals(JSON.readTree("[\"w\"]"), preview.path("warnings"));
        JsonNode result = preview.path("data").path("result");
        assertEquals(5, result.size());
        assertEquals(cortexAnswer.path("data").path("result").path(0), result.path(0));
        assertEquals("{\"metric\":{\"anomaly_detector_preview\":\"upper_band\"},\"values\":"
                + "[[1735693500,\"1.7356943E9\"],[1735693560.500,\"1.7356945E9\"]]}",
                JSON.writeValueAsString(result.path(1)));
        assertEquals("{\"metric\":{\"anomaly_detector_preview\":\"lower_band\"},\"values\":"
                + "[[1735693500,\"1.7356928E9\"],[1735693560.500,\"1.7356929E9\"]]}",
                JSON.writeValueAsString(result.path(2)));
        assertEquals("{\"metric\":{\"anomaly_detector_preview\":\"score\"},\"values\":"
                + "[[1735693500,\"0.0\"],[1735693560.500,\"0.25\"]]}",
                JSON.writeValueAsString(result.path(3)));
        assertEquals("short", result.path(4).path("metric").path("job").asString(),
                "a series the forest scored nothing of is followed by nothing");
    }

    @Test
    void anEvaluationWritesTheScoreBandsAndValueWithTheSeriesLabelsTheDetectorsLabelsAndItsAlias() {
        ObjectNode metric = JSON.createObjectNode().put("job", "api").put("team", "from-query");
        Series series = new Series(metric, List.of(new Point(1000, 1.0), new Point(2000, 9.0)));
        List<ScoredPoint> scored = List.of(new ScoredPoint(2000, 9.0, 0.8, new Expected(1.5, 1.0, 2.0)));

        List<PrometheusRemoteWrite.Sample> samples = AnomalyDetectorScoring.evaluation(List.of(series),
                List.of(scored), 2000, "latency", Map.of("team", "payments"), false);

        assertEquals(4, samples.size());
        Map<String, String> labels = Map.of("job", "api", "team", "payments", "alias", "latency");
        assertEquals(new PrometheusRemoteWrite.Sample(with(labels, AnomalyDetectorScoring.SCORE), 0.8, 2000),
                samples.get(0));
        assertEquals(new PrometheusRemoteWrite.Sample(with(labels, AnomalyDetectorScoring.UPPER_BAND), 2.0, 2000),
                samples.get(1));
        assertEquals(new PrometheusRemoteWrite.Sample(with(labels, AnomalyDetectorScoring.LOWER_BAND), 1.0, 2000),
                samples.get(2));
        assertEquals(new PrometheusRemoteWrite.Sample(with(labels, AnomalyDetectorScoring.VALUE), 9.0, 2000),
                samples.get(3));
    }

    @Test
    void missingDataIsAnAnomalyOnlyWhenTheDetectorMarksItSo() {
        Series stale = new Series(JSON.createObjectNode().put("job", "api"), List.of(new Point(1000, 1.0)));

        assertEquals(List.of(), AnomalyDetectorScoring.evaluation(List.of(stale), List.of(List.of()), 2000, "a",
                Map.of(), false));
        assertEquals(List.of(new PrometheusRemoteWrite.Sample(Map.of("job", "api", "alias", "a", "__name__",
                AnomalyDetectorScoring.SCORE), 1.0, 2000)), AnomalyDetectorScoring.evaluation(List.of(stale),
                List.of(List.of()), 2000, "a", Map.of(), true));
        assertEquals(List.of(new PrometheusRemoteWrite.Sample(Map.of("alias", "a", "__name__",
                AnomalyDetectorScoring.SCORE), 1.0, 2000)), AnomalyDetectorScoring.evaluation(List.of(), List.of(),
                2000, "a", Map.of(), true), "a query with no series at all is missing data too");
    }

    @Test
    void aSeriesTooShortToTrainTheForestIsWrittenNothing() {
        Series young = new Series(JSON.createObjectNode(), List.of(new Point(2000, 1.0)));

        assertEquals(List.of(), AnomalyDetectorScoring.evaluation(List.of(young), List.of(List.of()), 2000, "a",
                Map.of(), true));
    }

    @Test
    void theSamplesGoToCortexAsARemoteWriteRequest() throws Exception {
        when(cortex.forward(any(), any(), any(), any(), any(), any(), any())).thenReturn(reply(200, ""));
        List<PrometheusRemoteWrite.Sample> samples = List.of(new PrometheusRemoteWrite.Sample(
                Map.of("__name__", AnomalyDetectorScoring.SCORE, "alias", "a"), 0.5, 2000));

        scoring.write(() -> "http://cortex", "000000000000_ws-1", samples);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Function<String, List<String>>> headers = ArgumentCaptor.forClass(Function.class);
        ArgumentCaptor<InputStream> body = ArgumentCaptor.forClass(InputStream.class);
        verify(cortex).forward(any(), eq("000000000000_ws-1"), eq("POST"), eq("api/v1/remote_write"), isNull(),
                headers.capture(), body.capture());
        assertEquals(List.of("application/x-protobuf"), headers.getValue().apply("Content-Type"));
        assertEquals(List.of("snappy"), headers.getValue().apply("Content-Encoding"));
        assertEquals(List.of("0.1.0"), headers.getValue().apply("X-Prometheus-Remote-Write-Version"));
        byte[] sent = body.getValue().readAllBytes();
        assertEquals(List.of(Integer.toString(sent.length)), headers.getValue().apply("Content-Length"));
        assertEquals(1, UnknownFieldSet.parseFrom(Snappy.uncompress(sent)).getField(1).getLengthDelimitedList()
                .size());
    }

    @Test
    void samplesCortexRefusesAreAnError() {
        when(cortex.forward(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(reply(400, "out of order sample\n"));

        AwsException refused = assertThrows(AwsException.class, () -> scoring.write(() -> "http://cortex", "t",
                List.of(new PrometheusRemoteWrite.Sample(Map.of("__name__", "x"), 1, 1))));

        assertEquals("Cortex refused the detector's samples with HTTP 400: out of order sample", refused.getMessage());
    }

    @Test
    void nothingToWriteSendsNothing() {
        scoring.write(() -> "http://cortex", "t", List.of());

        verify(cortex, never()).forward(any(), any(), any(), any(), any(), any(), any());
    }

    private static Map<String, String> with(Map<String, String> labels, String name) {
        Map<String, String> all = new HashMap<>(labels);
        all.put("__name__", name);
        return all;
    }

    private static CortexSidecarClient.Reply reply(int status, String body) {
        return new CortexSidecarClient.Reply(status, Map.of(),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
