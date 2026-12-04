package io.floci.aws.services.cloudwatch.metrics;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * CloudWatch's OTel enrichment of vended metrics: while it runs in an account's Region, each classic datapoint a
 * service publishes there, for a metric the user guide's "Supported resources and metrics" page lists
 * ({@link OTelEnrichmentTable}) and the enrichment's filters keep, is republished as an OpenTelemetry data point that
 * PromQL reads. "The original classic CloudWatch metric is not modified and remains available through existing
 * CloudWatch APIs."
 *
 * <p>The data point is what the guide's "Vended Metrics in PromQL" page describes. Its metric is the OpenTelemetry
 * name the table gives, a Sum or a Histogram as the table says, with Delta temporality: "All enriched instruments use
 * Delta temporality." Its attributes are the datapoint's dimensions, "emitted verbatim as OpenTelemetry data point
 * attributes (the attribute key is the dimension name)". Its resource carries "the resource ARN (cloud.resource_id),
 * cloud provider, region, and account ID", the ARN only where the table supports it, and, with resource tag
 * enrichment, the resource's tags as {@code tag.*} where the table supports them. Its scope is the namespace's, from
 * the table, with the attributes the guide's "Querying vended AWS metrics with PromQL" lists:
 * {@code cloudwatch.solution}, {@code CloudWatchOTelEnrichment}, and {@code cloudwatch.source}, which the guide gives
 * as {@code aws.ec2} for the scope {@code cloudwatch.aws/ec2}, so {@code aws.<service>} for the scope
 * {@code cloudwatch.aws/<service>}.
 *
 * <p>CloudWatch does not say how a classic datapoint becomes a histogram. Floci keeps its sample count, sum, minimum
 * and maximum, as an explicit-bucket histogram of a single bucket, which PromQL reads as it reads one sent over OTLP.
 * Tags are added only while resource tags for telemetry runs, which resource tag enrichment reads them through.
 */
@ApplicationScoped
public class VendedMetricsEnrichment {

    private static final Logger LOG = Logger.getLogger(VendedMetricsEnrichment.class);
    /** The scope a namespace is published under is {@code cloudwatch.aws/<service>}. */
    private static final String SCOPE_PREFIX = "cloudwatch.aws/";
    static final String SOLUTION = "CloudWatchOTelEnrichment";
    private static final int DELTA = 1;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    /** What the rows of one resource share: the scope, and whether the ARN and the tags are added. */
    private record Group(String scope, boolean resourceId, boolean tags) {
    }

    private final OTelEnrichmentService enrichments;
    private final ObservabilityAdminService observabilityAdmin;
    private final OtlpMetricsService otlpMetrics;

    @Inject
    public VendedMetricsEnrichment(OTelEnrichmentService enrichments, ObservabilityAdminService observabilityAdmin,
                                   OtlpMetricsService otlpMetrics) {
        this.enrichments = enrichments;
        this.observabilityAdmin = observabilityAdmin;
        this.otlpMetrics = otlpMetrics;
    }

    /**
     * Republishes the {@code namespace} datapoints a service published for {@code accountId} in {@code region},
     * measuring {@code resource}, while enrichment runs there. A failure is logged and leaves the classic datapoints
     * as they were stored.
     */
    public void enrich(String accountId, String region, String namespace, List<MetricDatum> datums,
                       VendedResource resource) {
        try {
            Optional<OTelEnrichment> running = enrichments.get(accountId, region);
            if (running.isEmpty()) {
                return;
            }
            byte[] request = request(accountId, region, namespace, datums, resource, running.get());
            if (request != null) {
                otlpMetrics.ingestEnriched(accountId, region, UUID.randomUUID().toString(), request);
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Republishing {0} metrics of {1} through OTel enrichment failed; the classic datapoints"
                    + " are kept", namespace, resource.arn());
        }
    }

    /** The OTLP export request republishing the datapoints {@code enrichment} keeps; null when it keeps none. */
    private byte[] request(String accountId, String region, String namespace, List<MetricDatum> datums,
                           VendedResource resource, OTelEnrichment enrichment) {
        Map<Group, DynamicMessage.Builder> scopes = new LinkedHashMap<>();
        Map<Group, DynamicMessage> resources = new LinkedHashMap<>();
        Boolean tagsOnTelemetry = null;
        for (MetricDatum datum : datums) {
            Set<String> dimensions = datum.getDimensions().stream().map(Dimension::name).collect(Collectors.toSet());
            OTelEnrichmentTable.Row row = OTelEnrichmentTable.row(namespace, datum.getMetricName(), resource.type(),
                    dimensions);
            if (row == null || !inScope(enrichment, namespace, datum.getMetricName())) {
                continue;
            }
            DynamicMessage metric = metric(row, datum);
            if (metric == null) {
                continue;
            }
            Group group = new Group(row.scope(), row.resourceId(), row.tags());
            if (!resources.containsKey(group)) {
                if (tagsOnTelemetry == null && row.tags() && enrichment.enableTagEnrichment()) {
                    tagsOnTelemetry = observabilityAdmin.telemetryEnrichmentRunning(accountId, region);
                }
                boolean tags = row.tags() && enrichment.enableTagEnrichment() && Boolean.TRUE.equals(tagsOnTelemetry);
                resources.put(group, resource(accountId, region, resource, row.resourceId(), tags));
                scopes.put(group, scope(row.scope()));
            }
            scopes.get(group).addRepeatedField(OtlpDescriptors.METRICS_LIST, metric);
        }
        if (scopes.isEmpty()) {
            return null;
        }
        DynamicMessage.Builder request = DynamicMessage.newBuilder(OtlpDescriptors.EXPORT_REQUEST);
        scopes.forEach((group, scopeMetrics) -> request.addRepeatedField(OtlpDescriptors.RESOURCE_METRICS_LIST,
                DynamicMessage.newBuilder(OtlpDescriptors.RESOURCE_METRICS_LIST.getMessageType())
                        .setField(OtlpDescriptors.RESOURCE_FIELD, resources.get(group))
                        .addRepeatedField(OtlpDescriptors.SCOPE_METRICS_LIST, scopeMetrics.build())
                        .build()));
        return request.build().toByteArray();
    }

    /**
     * Whether the filters keep the metric: "CloudWatch applies IncludeFilters first, then subtracts the
     * ExcludeFilters match set from the result", an absent or empty list being permissive, and a selector matching
     * its namespace exactly and every metric in it unless it names some.
     */
    static boolean inScope(OTelEnrichment enrichment, String namespace, String metric) {
        return (enrichment.includeFilters().isEmpty() || matches(enrichment.includeFilters(), namespace, metric))
                && !matches(enrichment.excludeFilters(), namespace, metric);
    }

    private static boolean matches(List<MetricStreamFilter> selectors, String namespace, String metric) {
        for (MetricStreamFilter selector : selectors) {
            List<String> names = selector.getMetricNames();
            if (namespace.equals(selector.getNamespace()) && (names == null || names.isEmpty()
                    || names.contains(metric))) {
                return true;
            }
        }
        return false;
    }

    private static DynamicMessage resource(String accountId, String region, VendedResource resource,
                                           boolean resourceId, boolean tags) {
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(OtlpDescriptors.RESOURCE_FIELD.getMessageType());
        if (resourceId && resource.arn() != null) {
            builder.addRepeatedField(OtlpDescriptors.RESOURCE_ATTRIBUTES, keyValue("cloud.resource_id",
                    resource.arn()));
        }
        builder.addRepeatedField(OtlpDescriptors.RESOURCE_ATTRIBUTES, keyValue("cloud.provider", "aws"));
        builder.addRepeatedField(OtlpDescriptors.RESOURCE_ATTRIBUTES, keyValue("cloud.region", region));
        builder.addRepeatedField(OtlpDescriptors.RESOURCE_ATTRIBUTES, keyValue("cloud.account.id", accountId));
        if (tags) {
            for (Map.Entry<String, String> tag : resource.tags().entrySet()) {
                // A tag without a value would be a label with an empty value, which PromQL holds as no label.
                if (tag.getKey() != null && tag.getValue() != null) {
                    builder.addRepeatedField(OtlpDescriptors.RESOURCE_ATTRIBUTES,
                            keyValue(PromQlSeries.TAG_ATTRIBUTE + tag.getKey(), tag.getValue()));
                }
            }
        }
        return builder.build();
    }

    private static DynamicMessage.Builder scope(String scope) {
        DynamicMessage.Builder instrumentation = DynamicMessage.newBuilder(OtlpDescriptors.SCOPE_FIELD.getMessageType())
                .setField(OtlpDescriptors.SCOPE_NAME, scope)
                .addRepeatedField(OtlpDescriptors.SCOPE_ATTRIBUTES, keyValue("cloudwatch.source",
                        "aws." + (scope.startsWith(SCOPE_PREFIX) ? scope.substring(SCOPE_PREFIX.length()) : scope)))
                .addRepeatedField(OtlpDescriptors.SCOPE_ATTRIBUTES, keyValue("cloudwatch.solution", SOLUTION));
        return DynamicMessage.newBuilder(OtlpDescriptors.SCOPE_METRICS_LIST.getMessageType())
                .setField(OtlpDescriptors.SCOPE_FIELD, instrumentation.build());
    }

    /** The datapoint as a Sum or Histogram metric of one data point; null for a histogram of no sample. */
    private static DynamicMessage metric(OTelEnrichmentTable.Row row, MetricDatum datum) {
        long time = datum.getTimestamp() * NANOS_PER_SECOND;
        DynamicMessage.Builder metric = DynamicMessage.newBuilder(OtlpDescriptors.METRICS_LIST.getMessageType())
                .setField(OtlpDescriptors.METRIC_NAME, row.otelName());
        if (row.histogram()) {
            long count = Math.round(datum.getSampleCount());
            if (count <= 0) {
                return null;
            }
            DynamicMessage.Builder point = DynamicMessage.newBuilder(
                            OtlpDescriptors.HISTOGRAM_DATA_POINTS.getMessageType())
                    .setField(OtlpDescriptors.HISTOGRAM_POINT_TIME_UNIX_NANO, time)
                    .setField(OtlpDescriptors.HISTOGRAM_POINT_COUNT, count)
                    .setField(OtlpDescriptors.HISTOGRAM_POINT_SUM, datum.getSum())
                    .setField(OtlpDescriptors.HISTOGRAM_POINT_MIN, datum.getMinimum())
                    .setField(OtlpDescriptors.HISTOGRAM_POINT_MAX, datum.getMaximum())
                    .addRepeatedField(OtlpDescriptors.HISTOGRAM_POINT_BUCKET_COUNTS, count);
            attributes(point, OtlpDescriptors.HISTOGRAM_POINT_ATTRIBUTES, datum);
            metric.setField(OtlpDescriptors.HISTOGRAM_FIELD,
                    DynamicMessage.newBuilder(OtlpDescriptors.HISTOGRAM_FIELD.getMessageType())
                            .setField(OtlpDescriptors.HISTOGRAM_TEMPORALITY,
                                    OtlpDescriptors.HISTOGRAM_TEMPORALITY.getEnumType().findValueByNumber(DELTA))
                            .addRepeatedField(OtlpDescriptors.HISTOGRAM_DATA_POINTS, point.build())
                            .build());
        } else {
            DynamicMessage.Builder point = DynamicMessage.newBuilder(OtlpDescriptors.SUM_DATA_POINTS.getMessageType())
                    .setField(OtlpDescriptors.NUMBER_POINT_TIME_UNIX_NANO, time)
                    .setField(OtlpDescriptors.NUMBER_POINT_AS_DOUBLE, datum.getSum());
            attributes(point, OtlpDescriptors.NUMBER_POINT_ATTRIBUTES, datum);
            metric.setField(OtlpDescriptors.SUM_FIELD,
                    DynamicMessage.newBuilder(OtlpDescriptors.SUM_FIELD.getMessageType())
                            .setField(OtlpDescriptors.SUM_TEMPORALITY,
                                    OtlpDescriptors.SUM_TEMPORALITY.getEnumType().findValueByNumber(DELTA))
                            .addRepeatedField(OtlpDescriptors.SUM_DATA_POINTS, point.build())
                            .build());
        }
        return metric.build();
    }

    private static void attributes(DynamicMessage.Builder point, FieldDescriptor field, MetricDatum datum) {
        for (Dimension dimension : datum.getDimensions()) {
            point.addRepeatedField(field, keyValue(dimension.name(), dimension.value()));
        }
    }

    private static DynamicMessage keyValue(String key, String value) {
        return DynamicMessage.newBuilder(OtlpDescriptors.KV_KEY.getContainingType())
                .setField(OtlpDescriptors.KV_KEY, key)
                .setField(OtlpDescriptors.KV_VALUE, DynamicMessage.newBuilder(
                                OtlpDescriptors.STRING_VALUE.getContainingType())
                        .setField(OtlpDescriptors.STRING_VALUE, value)
                        .build())
                .build();
    }
}
