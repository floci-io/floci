package io.floci.aws.services.cloudwatch.metrics.model;

import java.util.List;
import java.util.Map;

/**
 * The OpenTelemetry metrics an AWS service emits to CloudWatch for one of its resources, as ElastiCache emits a
 * replication group node's: the resource's attributes and, per instrumentation scope, its metrics, each a gauge or a
 * cumulative sum of number data points.
 */
public record OtlpResourceMetrics(Map<String, String> resource, List<Scope> scopes) {

    public OtlpResourceMetrics {
        resource = Map.copyOf(resource);
        scopes = List.copyOf(scopes);
    }

    /** An instrumentation scope, its attributes, and the metrics emitted under it. */
    public record Scope(String name, String version, Map<String, String> attributes, List<Metric> metrics) {

        public Scope {
            attributes = Map.copyOf(attributes);
            metrics = List.copyOf(metrics);
        }
    }

    /** A metric: its name, its unit, the OpenTelemetry instrument it is emitted as, and its data points. */
    public record Metric(String name, String unit, Instrument instrument, List<Point> points) {

        public Metric {
            points = List.copyOf(points);
        }
    }

    /**
     * The instruments a metric is emitted as: a counter is a cumulative sum that only increases, an up-down counter
     * one that can also decrease, and a gauge a value sampled at a point in time.
     */
    public enum Instrument {
        COUNTER, UP_DOWN_COUNTER, GAUGE
    }

    /**
     * A data point: its attributes, the time a cumulative sum started accumulating (unused by a gauge), the time it was
     * sampled, and its value.
     */
    public record Point(Map<String, String> attributes, long startTimeUnixNano, long timeUnixNano, double value) {

        public Point {
            attributes = Map.copyOf(attributes);
        }
    }
}
