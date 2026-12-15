package io.floci.aws.services.cloudwatch.metrics;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cloudwatch.metrics.OtlpDescriptors.keyValue;

/**
 * Stores the OpenTelemetry metrics an AWS service emits to CloudWatch for a customer's resources, as ElastiCache emits
 * its replication groups' metrics, where PromQL reads them with the metrics a caller sends over OTLP. They are written
 * for the resource's account, outside any request, as OTel enrichment writes the metrics it republishes, so a tag
 * attribute among them reads as an AWS resource tag.
 *
 * <p>A counter is a monotonic sum and an up-down counter a sum that is not, both with cumulative temporality, as the
 * OpenTelemetry data model gives these instruments. An exponential histogram has delta temporality, each data point
 * the distribution of the values sampled over its own interval.
 */
@ApplicationScoped
public class VendedOtlpMetrics {

    private static final int DELTA = 1;
    private static final int CUMULATIVE = 2;

    private final OtlpMetricsService otlpMetrics;

    @Inject
    public VendedOtlpMetrics(OtlpMetricsService otlpMetrics) {
        this.otlpMetrics = otlpMetrics;
    }

    /** Stores the metrics of {@code resources}, of {@code accountId} in {@code region}, as one export request. */
    public void publish(String accountId, String region, List<OtlpResourceMetrics> resources) {
        if (!resources.isEmpty()) {
            otlpMetrics.ingestEnriched(accountId, region, UUID.randomUUID().toString(), request(resources));
        }
    }

    static byte[] request(List<OtlpResourceMetrics> resources) {
        DynamicMessage.Builder request = DynamicMessage.newBuilder(OtlpDescriptors.EXPORT_REQUEST);
        for (OtlpResourceMetrics resource : resources) {
            DynamicMessage.Builder resourceMetrics = DynamicMessage.newBuilder(
                            OtlpDescriptors.RESOURCE_METRICS_LIST.getMessageType())
                    .setField(OtlpDescriptors.RESOURCE_FIELD, attributes(DynamicMessage.newBuilder(
                            OtlpDescriptors.RESOURCE_FIELD.getMessageType()), OtlpDescriptors.RESOURCE_ATTRIBUTES,
                            resource.resource()).build());
            for (OtlpResourceMetrics.Scope scope : resource.scopes()) {
                resourceMetrics.addRepeatedField(OtlpDescriptors.SCOPE_METRICS_LIST, scope(scope));
            }
            request.addRepeatedField(OtlpDescriptors.RESOURCE_METRICS_LIST, resourceMetrics.build());
        }
        return request.build().toByteArray();
    }

    private static DynamicMessage scope(OtlpResourceMetrics.Scope scope) {
        DynamicMessage.Builder instrumentation = attributes(DynamicMessage.newBuilder(
                        OtlpDescriptors.SCOPE_FIELD.getMessageType())
                .setField(OtlpDescriptors.SCOPE_NAME, scope.name())
                .setField(OtlpDescriptors.SCOPE_VERSION, scope.version()), OtlpDescriptors.SCOPE_ATTRIBUTES,
                scope.attributes());
        DynamicMessage.Builder scopeMetrics = DynamicMessage.newBuilder(
                        OtlpDescriptors.SCOPE_METRICS_LIST.getMessageType())
                .setField(OtlpDescriptors.SCOPE_FIELD, instrumentation.build());
        for (OtlpResourceMetrics.Metric metric : scope.metrics()) {
            scopeMetrics.addRepeatedField(OtlpDescriptors.METRICS_LIST, metric(metric));
        }
        return scopeMetrics.build();
    }

    private static DynamicMessage metric(OtlpResourceMetrics.Metric metric) {
        if (metric.instrument() == OtlpResourceMetrics.Instrument.EXPONENTIAL_HISTOGRAM) {
            return exponentialHistogram(metric);
        }
        boolean gauge = metric.instrument() == OtlpResourceMetrics.Instrument.GAUGE;
        DynamicMessage.Builder data = DynamicMessage.newBuilder((gauge ? OtlpDescriptors.GAUGE_FIELD
                : OtlpDescriptors.SUM_FIELD).getMessageType());
        for (OtlpResourceMetrics.Point point : metric.points()) {
            DynamicMessage.Builder built = attributes(DynamicMessage.newBuilder(
                            OtlpDescriptors.NUMBER_POINT_TIME_UNIX_NANO.getContainingType())
                    .setField(OtlpDescriptors.NUMBER_POINT_TIME_UNIX_NANO, point.timeUnixNano())
                    .setField(OtlpDescriptors.NUMBER_POINT_AS_DOUBLE, point.value()),
                    OtlpDescriptors.NUMBER_POINT_ATTRIBUTES, point.attributes());
            if (!gauge) {
                built.setField(OtlpDescriptors.NUMBER_POINT_START_TIME_UNIX_NANO, point.startTimeUnixNano());
            }
            data.addRepeatedField(gauge ? OtlpDescriptors.GAUGE_DATA_POINTS : OtlpDescriptors.SUM_DATA_POINTS,
                    built.build());
        }
        if (!gauge) {
            data.setField(OtlpDescriptors.SUM_TEMPORALITY,
                            OtlpDescriptors.SUM_TEMPORALITY.getEnumType().findValueByNumber(CUMULATIVE))
                    .setField(OtlpDescriptors.SUM_IS_MONOTONIC,
                            metric.instrument() == OtlpResourceMetrics.Instrument.COUNTER);
        }
        return DynamicMessage.newBuilder(OtlpDescriptors.METRICS_LIST.getMessageType())
                .setField(OtlpDescriptors.METRIC_NAME, metric.name())
                .setField(OtlpDescriptors.METRIC_UNIT, metric.unit())
                .setField(gauge ? OtlpDescriptors.GAUGE_FIELD : OtlpDescriptors.SUM_FIELD, data.build())
                .build();
    }

    /** Adds each of {@code attributes}, in key order, to the {@code field} of {@code builder}. */
    private static DynamicMessage exponentialHistogram(OtlpResourceMetrics.Metric metric) {
        DynamicMessage.Builder data = DynamicMessage.newBuilder(
                OtlpDescriptors.EXPONENTIAL_HISTOGRAM_FIELD.getMessageType());
        for (OtlpResourceMetrics.Point point : metric.points()) {
            OtlpResourceMetrics.Histogram histogram = point.histogram();
            DynamicMessage.Builder positive = DynamicMessage.newBuilder(
                    OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_OFFSET.getContainingType())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_OFFSET, histogram.offset());
            for (Long count : histogram.bucketCounts()) {
                positive.addRepeatedField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_COUNTS, count);
            }
            DynamicMessage.Builder built = attributes(DynamicMessage.newBuilder(
                            OtlpDescriptors.EXP_HISTOGRAM_POINT_TIME_UNIX_NANO.getContainingType())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_START_TIME_UNIX_NANO, point.startTimeUnixNano())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_TIME_UNIX_NANO, point.timeUnixNano())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_COUNT, histogram.count())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_SUM, histogram.sum())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_SCALE, histogram.scale())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_ZERO_COUNT, histogram.zeroCount())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_POSITIVE, positive.build())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_MIN, histogram.min())
                    .setField(OtlpDescriptors.EXP_HISTOGRAM_POINT_MAX, histogram.max()),
                    OtlpDescriptors.EXP_HISTOGRAM_POINT_ATTRIBUTES, point.attributes());
            data.addRepeatedField(OtlpDescriptors.EXPONENTIAL_HISTOGRAM_DATA_POINTS, built.build());
        }
        data.setField(OtlpDescriptors.EXP_HISTOGRAM_TEMPORALITY,
                OtlpDescriptors.EXP_HISTOGRAM_TEMPORALITY.getEnumType().findValueByNumber(DELTA));
        return DynamicMessage.newBuilder(OtlpDescriptors.METRICS_LIST.getMessageType())
                .setField(OtlpDescriptors.METRIC_NAME, metric.name())
                .setField(OtlpDescriptors.METRIC_UNIT, metric.unit())
                .setField(OtlpDescriptors.EXPONENTIAL_HISTOGRAM_FIELD, data.build())
                .build();
    }

    private static DynamicMessage.Builder attributes(DynamicMessage.Builder builder, FieldDescriptor field,
                                                     Map<String, String> attributes) {
        attributes.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(attribute -> builder.addRepeatedField(field, keyValue(attribute.getKey(),
                        attribute.getValue())));
        return builder;
    }
}
