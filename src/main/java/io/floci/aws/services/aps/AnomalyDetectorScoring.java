package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.aps.RcfSidecarClient.Point;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Scores what a PromQL range query answers with a Random Cut Forest, for an anomaly detector's evaluation and for a
 * preview: the query runs on Cortex as the workspace's tenant, and each series of its matrix is scored on its own by
 * the {@code rcf} sidecar.
 *
 * <p>The forest's first scored point is left out of every series. The forecast it was given was made before the forest
 * had seen a forecast's error, so its range has no width: run through the sidecar, the user guide's
 * PreviewAnomalyDetector example scores its 65th point with a range of a single value, and its 66th with the very range
 * the example's answer starts with, at that point. Every value written or answered is a double, printed as Java prints
 * one, as that answer's values are ({@code "1.7356943E9"}, {@code "0.0"}).
 */
@ApplicationScoped
public class AnomalyDetectorScoring {

    /** The label the preview's series carry, with {@code upper_band}, {@code lower_band} or {@code score}. */
    static final String PREVIEW_LABEL = "anomaly_detector_preview";
    /** The series an evaluation writes, each with the detector's {@code alias} label, as AMP's detectors write them. */
    static final String SCORE = "anomaly_detector:score";
    static final String UPPER_BAND = "anomaly_detector:upper_band";
    static final String LOWER_BAND = "anomaly_detector:lower_band";
    static final String VALUE = "anomaly_detector:value";
    static final String ALIAS_LABEL = "alias";
    private static final String METRIC_NAME = "__name__";

    private final CortexSidecarClient cortex;
    private final RcfSidecarClient rcf;
    private final ObjectMapper mapper;

    /** What Cortex answered a range query: its status and its JSON body, Prometheus' error shape for a text one. */
    record QueryReply(int status, JsonNode body) {
        boolean succeeded() {
            return status == 200 && "success".equals(JsonNodes.asText(body.path("status")));
        }
    }

    /** A series of a range query's matrix: its labels, and its points with a finite value, times in milliseconds. */
    record Series(ObjectNode metric, List<Point> points) {
    }

    @Inject
    public AnomalyDetectorScoring(CortexSidecarClient cortex, RcfSidecarClient rcf, ObjectMapper mapper) {
        this.cortex = cortex;
        this.rcf = rcf;
        this.mapper = mapper;
    }

    /** Runs {@code query} from {@code start} to {@code end} every {@code step}, as the tenant, on the Cortex given. */
    QueryReply rangeQuery(Supplier<String> cortexUrl, String tenant, String query, String start, String end,
                          String step) {
        StringBuilder parameters = new StringBuilder("query=").append(encode(query));
        appendParameter(parameters, "start", start);
        appendParameter(parameters, "end", end);
        appendParameter(parameters, "step", step);
        CortexSidecarClient.Reply reply = cortex.forward(cortexUrl, tenant, "GET", "api/v1/query_range",
                parameters.toString(), name -> List.of(), null);
        return new QueryReply(reply.status(), json(reply.body()));
    }

    /** The series of a successful range query's matrix, in its order. */
    static List<Series> matrix(JsonNode body) {
        List<Series> series = new ArrayList<>();
        for (JsonNode result : body.path("data").path("result")) {
            List<Point> points = new ArrayList<>();
            for (JsonNode value : result.path("values")) {
                double sample = sampleValue(JsonNodes.asText(value.path(1)));
                if (Double.isFinite(sample)) {
                    points.add(new Point(millis(value.path(0)), sample));
                }
            }
            ObjectNode metric = result.path("metric") instanceof ObjectNode labels ? labels : null;
            series.add(new Series(metric, points));
        }
        return series;
    }

    /**
     * Each series' scored points, in the matrix's order, without the forest's first (see the class's comment). A series
     * too short to train the forest has none; the sidecar is not called when no series has a point.
     */
    List<List<ScoredPoint>> score(List<Series> series, RcfSidecarClient.Settings settings) {
        List<List<Point>> scored = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (int i = 0; i < series.size(); i++) {
            if (!series.get(i).points().isEmpty()) {
                scored.add(series.get(i).points());
                positions.add(i);
            }
        }
        List<List<ScoredPoint>> answers = new ArrayList<>();
        for (int i = 0; i < series.size(); i++) {
            answers.add(List.of());
        }
        if (scored.isEmpty()) {
            return answers;
        }
        List<List<ScoredPoint>> detected = rcf.detect(scored, settings);
        for (int i = 0; i < positions.size(); i++) {
            List<ScoredPoint> points = detected.get(i);
            answers.set(positions.get(i), points.isEmpty() ? List.of() : points.subList(1, points.size()));
        }
        return answers;
    }

    /**
     * The preview's answer: Cortex's, with every series of its matrix followed by the forest's upper band, lower band
     * and score for it, when the forest scored any of its points, each with the series' labels and
     * {@link #PREVIEW_LABEL}.
     */
    ObjectNode preview(JsonNode cortexAnswer, List<List<ScoredPoint>> scored) {
        ObjectNode answer = (ObjectNode) cortexAnswer.deepCopy();
        ArrayNode result = mapper.createArrayNode();
        int i = 0;
        for (JsonNode series : cortexAnswer.path("data").path("result")) {
            result.add(series);
            List<ScoredPoint> points = scored.get(i++);
            if (points.isEmpty()) {
                continue;
            }
            ArrayNode upper = previewSeries(result, series, "upper_band");
            ArrayNode lower = previewSeries(result, series, "lower_band");
            ArrayNode score = previewSeries(result, series, "score");
            for (ScoredPoint point : points) {
                if (point.expected() != null) {
                    addValue(upper, point.timestamp(), point.expected().upper());
                    addValue(lower, point.timestamp(), point.expected().lower());
                }
                addValue(score, point.timestamp(), point.anomalyGrade());
            }
        }
        ((ObjectNode) answer.path("data")).set("result", result);
        return answer;
    }

    private ArrayNode previewSeries(ArrayNode result, JsonNode series, String output) {
        ObjectNode node = result.addObject();
        ObjectNode metric = series.path("metric") instanceof ObjectNode labels ? labels.deepCopy()
                : mapper.createObjectNode();
        metric.put(PREVIEW_LABEL, output);
        node.set("metric", metric);
        return node.putArray("values");
    }

    private static void addValue(ArrayNode values, long timestampMillis, double value) {
        ArrayNode pair = values.addArray();
        if (timestampMillis % 1000 == 0) {
            pair.add(timestampMillis / 1000);
        } else {
            pair.add(BigDecimal.valueOf(timestampMillis, 3));
        }
        pair.add(Double.toString(value));
    }

    /**
     * What an evaluation at {@code endMillis} writes for each series of its query: the forest's score, its upper and
     * lower band, and the series' value at that time, each with the series' labels, the detector's labels and its
     * alias. A series with no value then is written a score of 1 when the detector marks missing data as an anomaly,
     * and nothing otherwise, as is a query with no series at all; a series the forest has not scored at that time, too
     * short to train it, is written nothing.
     */
    static List<PrometheusRemoteWrite.Sample> evaluation(List<Series> series, List<List<ScoredPoint>> scored,
                                                         long endMillis, String alias, Map<String, String> labels,
                                                         boolean markMissingAsAnomaly) {
        List<PrometheusRemoteWrite.Sample> samples = new ArrayList<>();
        if (series.isEmpty() && markMissingAsAnomaly) {
            samples.add(sample(SCORE, null, alias, labels, 1.0, endMillis));
        }
        for (int i = 0; i < series.size(); i++) {
            ObjectNode metric = series.get(i).metric();
            List<Point> points = series.get(i).points();
            boolean present = !points.isEmpty() && points.get(points.size() - 1).timestamp() == endMillis;
            if (!present) {
                if (markMissingAsAnomaly) {
                    samples.add(sample(SCORE, metric, alias, labels, 1.0, endMillis));
                }
                continue;
            }
            List<ScoredPoint> answered = scored.get(i);
            ScoredPoint last = answered.isEmpty() ? null : answered.get(answered.size() - 1);
            if (last == null || last.timestamp() != endMillis) {
                continue;
            }
            samples.add(sample(SCORE, metric, alias, labels, last.anomalyGrade(), endMillis));
            if (last.expected() != null) {
                samples.add(sample(UPPER_BAND, metric, alias, labels, last.expected().upper(), endMillis));
                samples.add(sample(LOWER_BAND, metric, alias, labels, last.expected().lower(), endMillis));
            }
            samples.add(sample(VALUE, metric, alias, labels, last.value(), endMillis));
        }
        return samples;
    }

    private static PrometheusRemoteWrite.Sample sample(String name, ObjectNode metric, String alias,
                                                       Map<String, String> labels, double value, long timestampMillis) {
        Map<String, String> all = new LinkedHashMap<>();
        if (metric != null) {
            metric.properties().forEach(label -> all.put(label.getKey(), JsonNodes.asText(label.getValue())));
        }
        if (labels != null) {
            all.putAll(labels);
        }
        all.put(ALIAS_LABEL, alias);
        all.put(METRIC_NAME, name);
        return new PrometheusRemoteWrite.Sample(all, value, timestampMillis);
    }

    /** Writes {@code samples} to the tenant's series on the Cortex given, through its remote write. */
    void write(Supplier<String> cortexUrl, String tenant, List<PrometheusRemoteWrite.Sample> samples) {
        if (samples.isEmpty()) {
            return;
        }
        byte[] body = PrometheusRemoteWrite.encode(samples);
        Map<String, List<String>> headers = Map.of(
                "Content-Type", List.of(PrometheusRemoteWrite.CONTENT_TYPE),
                "Content-Encoding", List.of(PrometheusRemoteWrite.CONTENT_ENCODING),
                "X-Prometheus-Remote-Write-Version", List.of(PrometheusRemoteWrite.VERSION),
                "Content-Length", List.of(Integer.toString(body.length)));
        CortexSidecarClient.Reply reply = cortex.forward(cortexUrl, tenant, "POST", "api/v1/remote_write", null,
                name -> headers.getOrDefault(name, List.of()), new ByteArrayInputStream(body));
        String answer = text(reply.body());
        if (reply.status() / 100 != 2) {
            throw new AwsException("InternalServerException", "Cortex refused the detector's samples with HTTP "
                    + reply.status() + ": " + answer.strip(), 500);
        }
    }

    /** A sample's value as Prometheus prints one: a number, or {@code NaN}, {@code +Inf} or {@code -Inf}. */
    private static double sampleValue(String text) {
        return switch (text) {
            case "+Inf" -> Double.POSITIVE_INFINITY;
            case "-Inf" -> Double.NEGATIVE_INFINITY;
            case "NaN" -> Double.NaN;
            default -> {
                try {
                    yield Double.parseDouble(text);
                } catch (NumberFormatException e) {
                    yield Double.NaN;
                }
            }
        };
    }

    /** A matrix time, seconds that may have a fraction, in milliseconds. */
    private static long millis(JsonNode seconds) {
        return JsonNodes.decimalValue(seconds).movePointRight(3).setScale(0, RoundingMode.HALF_UP)
                .longValueExact();
    }

    private JsonNode json(InputStream body) {
        String text = text(body);
        try {
            return mapper.readTree(text);
        } catch (JacksonException e) {
            ObjectNode error = mapper.createObjectNode();
            error.put("status", "error");
            error.put("errorType", "internal");
            error.put("error", text.strip());
            return error;
        }
    }

    private static String text(InputStream body) {
        try (InputStream in = body) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AwsException("InternalServerException", "Cortex's answer could not be read: " + e.getMessage(),
                    500);
        }
    }

    private static void appendParameter(StringBuilder parameters, String name, String value) {
        if (value != null) {
            parameters.append('&').append(name).append('=').append(encode(value));
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
