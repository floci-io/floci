package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import io.floci.aws.core.common.docker.FlociSidecarManager.Response;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * HTTP client for the Random Cut Forest sidecar's {@code POST /v1/detect}: each series is scored by its own forest,
 * built for the call from the detector's settings, and every point the forest scores comes back with its anomaly
 * grade and the range the forest expected for it.
 */
@ApplicationScoped
public class RcfSidecarClient {
    private final RcfSidecarManager manager;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    /**
     * A detector's Random Cut Forest settings, in the library's terms; a {@code null} tolerance is left at the
     * library's default.
     */
    public record Settings(int shingleSize, int sampleSize, Double ignoreNearExpectedFromAbove,
                           Double ignoreNearExpectedFromBelow, Double ignoreNearExpectedFromAboveByRatio,
                           Double ignoreNearExpectedFromBelowByRatio) {
    }

    /** One sample of a series: a timestamp in milliseconds and its value. */
    public record Point(long timestamp, double value) {
    }

    /**
     * A point the forest scored: its anomaly grade, from 0 for a normal point up to 1, and the value and range the
     * forest forecast for it one step before it arrived; {@code expected} is {@code null} when the forest had no
     * forecast for it.
     */
    public record ScoredPoint(long timestamp, double value, double anomalyGrade, Expected expected) {
    }

    /** The value the forest forecast for a point and the range it expected the point in. */
    public record Expected(double value, double lower, double upper) {
    }

    @Inject
    public RcfSidecarClient(RcfSidecarManager manager, ObjectMapper mapper) {
        this(manager, mapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    RcfSidecarClient(RcfSidecarManager manager, ObjectMapper mapper, HttpClient httpClient) {
        this.manager = manager;
        this.mapper = mapper;
        this.httpClient = httpClient;
    }

    /**
     * Scores each series on its own, and answers the scored points of each in the same order. A series' first points
     * only train its forest and are not in its answer.
     */
    public List<List<ScoredPoint>> detect(List<List<Point>> series, Settings settings) {
        ObjectNode body = mapper.createObjectNode();
        ArrayNode seriesArray = body.putArray("series");
        for (List<Point> points : series) {
            ArrayNode pointArray = seriesArray.addObject().putArray("points");
            for (Point point : points) {
                pointArray.addArray().add(point.timestamp()).add(point.value());
            }
        }
        body.put("shingleSize", settings.shingleSize());
        body.put("sampleSize", settings.sampleSize());
        putIfSet(body, "ignoreNearExpectedFromAbove", settings.ignoreNearExpectedFromAbove());
        putIfSet(body, "ignoreNearExpectedFromBelow", settings.ignoreNearExpectedFromBelow());
        putIfSet(body, "ignoreNearExpectedFromAboveByRatio", settings.ignoreNearExpectedFromAboveByRatio());
        putIfSet(body, "ignoreNearExpectedFromBelowByRatio", settings.ignoreNearExpectedFromBelowByRatio());
        JsonNode answer = post(body);
        List<List<ScoredPoint>> scored = new ArrayList<>();
        for (JsonNode answered : answer.path("series")) {
            List<ScoredPoint> points = new ArrayList<>();
            for (JsonNode point : answered.path("points")) {
                JsonNode expected = point.path("expected");
                points.add(new ScoredPoint(JsonNodes.longValue(point.path("timestamp")),
                        JsonNodes.doubleValue(point.path("value")), JsonNodes.doubleValue(point.path("anomalyGrade")),
                        expected.isObject() ? new Expected(JsonNodes.doubleValue(expected.path("value")),
                                JsonNodes.doubleValue(expected.path("lower")),
                                JsonNodes.doubleValue(expected.path("upper"))) : null));
            }
            scored.add(points);
        }
        if (scored.size() != series.size()) {
            throw new AwsException("InternalServerException", "The Random Cut Forest sidecar answered "
                    + scored.size() + " series for " + series.size() + ".", 500);
        }
        return scored;
    }

    private static void putIfSet(ObjectNode body, String field, Double value) {
        if (value != null) {
            body.put(field, value);
        }
    }

    private JsonNode post(JsonNode body) {
        try {
            Response response = FlociSidecarManager.post(httpClient, mapper, manager.ensureReady(), "/v1/detect", body);
            if (response.status() == 400) {
                throw new AwsException("ValidationException",
                        JsonNodes.asText(response.body().path("error"), "Anomaly detection failed."), 400);
            }
            if (response.status() != 200) {
                throw new AwsException("InternalServerException",
                        "Random Cut Forest sidecar detection failed with HTTP " + response.status() + ".", 500);
            }
            return response.body();
        } catch (AwsException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalServerException", "Random Cut Forest sidecar detection was interrupted.",
                    500);
        } catch (Exception e) {
            throw new AwsException("InternalServerException",
                    "Failed to call the Random Cut Forest sidecar: " + FlociSidecarManager.describe(e), 500);
        }
    }
}
