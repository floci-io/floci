package io.floci.aws.services.cloudwatch.metrics;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import io.floci.aws.core.common.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.Base64;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.ToIntFunction;

import static io.floci.aws.services.cloudwatch.metrics.OtlpMetricsValidation.getList;

/**
 * Time series as CloudWatch's PromQL reads OTLP metrics: the labels the user guide's "PromQL querying" page gives each
 * data point, a series being every data point carrying the same labels.
 *
 * <p>The page flattens the OTLP data model into labels by scope: {@code __name__} is the metric's name, a resource
 * attribute is {@code @resource.<key>} and its schema URL {@code @resource.@schema_url}, the instrumentation scope's
 * name, version and schema URL are {@code @instrumentation.@name}, {@code @instrumentation.@version} and
 * {@code @instrumentation.@schema_url} and its attributes {@code @instrumentation.<key>}, a data point attribute is its
 * bare key, and the account and Region the metric was ingested in are {@code @aws.account} and {@code @aws.region}.
 * A data point attribute is also read as {@code @datapoint.<key>}, and the metric name as {@code @datapoint.@name}:
 * "{"http.server.active_requests"} and {"@datapoint.@name"="http.server.active_requests"} are equivalent".
 *
 * <p>A vended metric OTel enrichment republishes carries its resource's tags as {@code tag.*} resource attributes, the
 * user guide's "Supported resources and metrics" page says, which PromQL reads as AWS resource tags,
 * {@code "@aws.tag.Environment"} in the guide's "Querying vended AWS metrics with PromQL". Only a request enrichment
 * wrote is read so, as a caller cannot set an {@code @aws.} label.
 *
 * <p>A label with an empty value is no label, as in Prometheus. An attribute value that is not a string is rendered
 * as the OpenTelemetry Collector renders one as a string: a boolean as {@code true} or {@code false}, an integer in
 * decimal, a double as JavaScript prints a number, bytes in base64, and an array or a key-value list as JSON.
 */
final class PromQlSeries {

    static final String NAME = "__name__";
    /** The label the guide's "Querying histogram metrics" reads a histogram from: {@code histogram}. */
    static final String TYPE = "__type__";
    /** A histogram's aggregation temporality, {@code cumulative} or {@code delta}, as the guide labels it. */
    static final String TEMPORALITY = "__temporality__";
    static final String ACCOUNT = "@aws.account";
    static final String REGION = "@aws.region";
    /** An AWS resource tag of a vended metric, {@code @aws.tag.<key>}. */
    static final String AWS_TAG = "@aws.tag.";
    /** The resource attribute OTel enrichment gives a resource tag, {@code tag.<key>}. */
    static final String TAG_ATTRIBUTE = "tag.";
    static final String RESOURCE = "@resource.";
    static final String RESOURCE_SCHEMA_URL = "@resource.@schema_url";
    static final String SCOPE = "@instrumentation.";
    static final String SCOPE_NAME = "@instrumentation.@name";
    static final String SCOPE_VERSION = "@instrumentation.@version";
    static final String SCOPE_SCHEMA_URL = "@instrumentation.@schema_url";
    static final String DATAPOINT = "@datapoint.";
    static final String DATAPOINT_NAME = "@datapoint.@name";

    /** Label sets in the order Prometheus sorts series: label by label, name then value, a shorter set first. */
    static final Comparator<SortedMap<String, String>> ORDER = PromQlSeries::compareLabels;

    private static final Logger LOG = Logger.getLogger(PromQlSeries.class);
    private static final JsonMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int FLAG_NO_RECORDED_VALUE = 1;
    private static final long NANOS_PER_MILLI = 1_000_000L;

    private PromQlSeries() {
    }

    /**
     * A data point of a stored request: the labels of its series, its time in milliseconds and its value, or, for a
     * histogram sample, its stored histogram, converted only by a reader that keeps it.
     */
    @FunctionalInterface
    interface PointVisitor {
        void point(SortedMap<String, String> labels, long millis, double value, StoredHistogram histogram);
    }

    /**
     * A stored histogram data point not yet converted: how many buckets its conversion takes memory for, and the
     * conversion, null when the point carries no sample.
     */
    interface StoredHistogram {

        int buckets();

        PromQlHistogram convert();
    }

    /**
     * The value of label {@code name} in a series' label set, read as the user guide's aliases read it:
     * {@code @datapoint.@name} is the metric name, and {@code @datapoint.<key>} the bare data point attribute. Null for
     * a label the series does not carry.
     */
    static String label(Map<String, String> labels, String name) {
        String value = labels.get(name);
        if (value != null) {
            return value;
        }
        if (DATAPOINT_NAME.equals(name)) {
            return labels.get(NAME);
        }
        if (name.startsWith(DATAPOINT)) {
            String key = name.substring(DATAPOINT.length());
            return isDatapointAttribute(key) ? labels.get(key) : null;
        }
        return null;
    }

    /** Whether a bare label is a data point attribute rather than one of the labels the other scopes give. */
    static boolean isDatapointAttribute(String key) {
        return !key.isEmpty() && !key.startsWith("@") && !key.startsWith("__");
    }

    /**
     * Visits each data point the stored OTLP export requests of an account in a Region carry, a request at a time, with
     * the labels of its series. A gauge's or a sum's number data points are read as float samples, an exponential or
     * explicit-bucket histogram's data points as histogram samples; a data point flagged as having no recorded value
     * carries no sample, nor does a summary's, which the guide does not list among the metric types it stores.
     */
    static void forEachPoint(Iterable<OtlpMetricsService.StoredRequest> requests, String account, String region,
                             PointVisitor visitor) {
        OtlpMetricsDecoder decoder = new OtlpMetricsDecoder();
        for (OtlpMetricsService.StoredRequest stored : requests) {
            DynamicMessage request;
            try {
                request = decoder.decodeProtobuf(stored.bytes());
            } catch (InvalidProtocolBufferException e) {
                LOG.warnv(e, "Skipping a stored OTLP metrics request that no longer parses ({0} bytes)",
                        stored.bytes().length);
                continue;
            }
            for (DynamicMessage resourceMetrics : getList(request, OtlpDescriptors.RESOURCE_METRICS_LIST)) {
                Map<String, String> resourceLabels = new TreeMap<>();
                DynamicMessage resource = (DynamicMessage) resourceMetrics.getField(OtlpDescriptors.RESOURCE_FIELD);
                putResourceAttributes(resourceLabels, getList(resource, OtlpDescriptors.RESOURCE_ATTRIBUTES),
                        stored.enriched());
                put(resourceLabels, RESOURCE_SCHEMA_URL,
                        (String) resourceMetrics.getField(OtlpDescriptors.RESOURCE_METRICS_SCHEMA_URL));
                for (DynamicMessage scopeMetrics : getList(resourceMetrics, OtlpDescriptors.SCOPE_METRICS_LIST)) {
                    Map<String, String> scopeLabels = new TreeMap<>(resourceLabels);
                    DynamicMessage scope = (DynamicMessage) scopeMetrics.getField(OtlpDescriptors.SCOPE_FIELD);
                    putAttributes(scopeLabels, SCOPE, getList(scope, OtlpDescriptors.SCOPE_ATTRIBUTES));
                    put(scopeLabels, SCOPE_NAME, (String) scope.getField(OtlpDescriptors.SCOPE_NAME));
                    put(scopeLabels, SCOPE_VERSION, (String) scope.getField(OtlpDescriptors.SCOPE_VERSION));
                    put(scopeLabels, SCOPE_SCHEMA_URL,
                            (String) scopeMetrics.getField(OtlpDescriptors.SCOPE_METRICS_SCHEMA_URL));
                    put(scopeLabels, ACCOUNT, account);
                    put(scopeLabels, REGION, region);
                    for (DynamicMessage metric : getList(scopeMetrics, OtlpDescriptors.METRICS_LIST)) {
                        readMetric(metric, scopeLabels, visitor);
                    }
                }
            }
        }
    }

    private static void readMetric(DynamicMessage metric, Map<String, String> scopeLabels, PointVisitor visitor) {
        String name = (String) metric.getField(OtlpDescriptors.METRIC_NAME);
        FieldDescriptor data = metric.getOneofFieldDescriptor(OtlpDescriptors.METRIC_DATA_ONEOF);
        FieldDescriptor points;
        if (data == OtlpDescriptors.GAUGE_FIELD) {
            points = OtlpDescriptors.GAUGE_DATA_POINTS;
        } else if (data == OtlpDescriptors.SUM_FIELD) {
            points = OtlpDescriptors.SUM_DATA_POINTS;
        } else if (data == OtlpDescriptors.EXPONENTIAL_HISTOGRAM_FIELD) {
            readHistogram(name, (DynamicMessage) metric.getField(data), EXPONENTIAL, scopeLabels, visitor);
            return;
        } else if (data == OtlpDescriptors.HISTOGRAM_FIELD) {
            readHistogram(name, (DynamicMessage) metric.getField(data), EXPLICIT, scopeLabels, visitor);
            return;
        } else {
            return;
        }
        for (DynamicMessage point : getList((DynamicMessage) metric.getField(data), points)) {
            if ((((Integer) point.getField(OtlpDescriptors.NUMBER_POINT_FLAGS)) & FLAG_NO_RECORDED_VALUE) != 0) {
                continue;
            }
            Double value = numberValue(point);
            if (value == null) {
                continue;
            }
            SortedMap<String, String> labels =
                    labels(point, OtlpDescriptors.NUMBER_POINT_ATTRIBUTES, scopeLabels, name);
            long millis = Math.floorDiv((Long) point.getField(OtlpDescriptors.NUMBER_POINT_TIME_UNIX_NANO),
                    NANOS_PER_MILLI);
            visitor.point(labels, millis, value, null);
        }
    }

    /**
     * The fields a histogram's data points are read through, and how a stored data point is converted when a reader
     * keeps it.
     */
    private record HistogramFields(FieldDescriptor temporality, FieldDescriptor points, FieldDescriptor flags,
                                   FieldDescriptor attributes, FieldDescriptor time,
                                   ToIntFunction<DynamicMessage> buckets, Sample sample) {
    }

    /** How a stored histogram data point converts to a native histogram, told whether its histogram is delta. */
    private interface Sample {

        PromQlHistogram convert(DynamicMessage point, boolean delta);
    }

    /**
     * An exponential histogram's data points, as Prometheus's OTLP translator converts them
     * ({@link PromQlHistogram#fromOtlpExponential}); a data point whose scale Prometheus refuses carries no sample.
     */
    private static final HistogramFields EXPONENTIAL = new HistogramFields(OtlpDescriptors.EXP_HISTOGRAM_TEMPORALITY,
            OtlpDescriptors.EXPONENTIAL_HISTOGRAM_DATA_POINTS, OtlpDescriptors.EXP_HISTOGRAM_POINT_FLAGS,
            OtlpDescriptors.EXP_HISTOGRAM_POINT_ATTRIBUTES, OtlpDescriptors.EXP_HISTOGRAM_POINT_TIME_UNIX_NANO,
            point -> ((DynamicMessage) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_POSITIVE))
                    .getRepeatedFieldCount(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_COUNTS)
                    + ((DynamicMessage) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_NEGATIVE))
                    .getRepeatedFieldCount(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_COUNTS),
            (point, delta) -> exponentialSample(point));

    /**
     * An explicit-bucket histogram's data points, converted to exponential histograms as CloudWatch converts them at
     * ingestion ({@link PromQlExplicitHistogram}): the conversion holds the source buckets and the buckets it fills.
     */
    private static final HistogramFields EXPLICIT = new HistogramFields(OtlpDescriptors.HISTOGRAM_TEMPORALITY,
            OtlpDescriptors.HISTOGRAM_DATA_POINTS, OtlpDescriptors.HISTOGRAM_POINT_FLAGS,
            OtlpDescriptors.HISTOGRAM_POINT_ATTRIBUTES, OtlpDescriptors.HISTOGRAM_POINT_TIME_UNIX_NANO,
            point -> 2 * point.getRepeatedFieldCount(OtlpDescriptors.HISTOGRAM_POINT_BUCKET_COUNTS)
                    + PromQlExplicitHistogram.MAX_BUCKETS + 1,
            PromQlSeries::explicitSample);

    /**
     * A histogram's data points as native histograms, each series labelled {@code __type__="histogram"} and with its
     * {@code __temporality__}.
     */
    private static void readHistogram(String name, DynamicMessage histogram, HistogramFields fields,
                                      Map<String, String> scopeLabels, PointVisitor visitor) {
        String temporality = switch (((EnumValueDescriptor) histogram.getField(fields.temporality())).getNumber()) {
            case 1 -> "delta";
            case 2 -> "cumulative";
            default -> null;
        };
        for (DynamicMessage point : getList(histogram, fields.points())) {
            if ((((Integer) point.getField(fields.flags())) & FLAG_NO_RECORDED_VALUE) != 0) {
                continue;
            }
            SortedMap<String, String> labels = labels(point, fields.attributes(), scopeLabels, name);
            labels.put(TYPE, "histogram");
            put(labels, TEMPORALITY, temporality);
            long millis = Math.floorDiv((Long) point.getField(fields.time()), NANOS_PER_MILLI);
            visitor.point(labels, millis, 0, stored(name, point, fields, "delta".equals(temporality)));
        }
    }

    /** A stored histogram point, converted when a reader keeps it. */
    private static StoredHistogram stored(String name, DynamicMessage point, HistogramFields fields, boolean delta) {
        int buckets = fields.buckets().applyAsInt(point);
        return new StoredHistogram() {

            @Override
            public int buckets() {
                return buckets;
            }

            @Override
            public PromQlHistogram convert() {
                try {
                    return fields.sample().convert(point, delta);
                } catch (RuntimeException e) {
                    // A stored point that fails to convert has no sample, rather than failing the query reading it.
                    LOG.warnv(e, "Skipping a stored histogram data point of {0} that does not convert", name);
                    return null;
                }
            }
        };
    }

    private static PromQlHistogram exponentialSample(DynamicMessage point) {
        DynamicMessage positive = (DynamicMessage) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_POSITIVE);
        DynamicMessage negative = (DynamicMessage) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_NEGATIVE);
        return PromQlHistogram.fromOtlpExponential(
                (Integer) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_SCALE),
                unsigned((Long) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_ZERO_COUNT)),
                unsigned((Long) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_COUNT)),
                (Double) point.getField(OtlpDescriptors.EXP_HISTOGRAM_POINT_SUM),
                (Integer) positive.getField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_OFFSET), counts(positive),
                (Integer) negative.getField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_OFFSET), counts(negative));
    }

    private static PromQlHistogram explicitSample(DynamicMessage point, boolean delta) {
        @SuppressWarnings("unchecked")
        List<Double> bounds = (List<Double>) point.getField(OtlpDescriptors.HISTOGRAM_POINT_EXPLICIT_BOUNDS);
        @SuppressWarnings("unchecked")
        List<Long> counts = (List<Long>) point.getField(OtlpDescriptors.HISTOGRAM_POINT_BUCKET_COUNTS);
        double[] boundValues = new double[bounds.size()];
        for (int i = 0; i < boundValues.length; i++) {
            boundValues[i] = bounds.get(i);
        }
        double[] countValues = new double[counts.size()];
        for (int i = 0; i < countValues.length; i++) {
            countValues[i] = unsigned(counts.get(i));
        }
        return PromQlExplicitHistogram.convert(unsigned((Long) point.getField(OtlpDescriptors.HISTOGRAM_POINT_COUNT)),
                (Double) point.getField(OtlpDescriptors.HISTOGRAM_POINT_SUM), boundValues, countValues,
                optional(point, OtlpDescriptors.HISTOGRAM_POINT_MIN),
                optional(point, OtlpDescriptors.HISTOGRAM_POINT_MAX), delta);
    }

    /** An optional double field of a data point, NaN when it is not set. */
    private static double optional(DynamicMessage point, FieldDescriptor field) {
        return point.hasField(field) ? (Double) point.getField(field) : Double.NaN;
    }

    /** A data point's series labels: its attributes, the labels of its scope and resource, and the metric name. */
    private static SortedMap<String, String> labels(DynamicMessage point, FieldDescriptor attributes,
                                                    Map<String, String> scopeLabels, String name) {
        SortedMap<String, String> labels = new TreeMap<>();
        putAttributes(labels, "", getList(point, attributes));
        labels.keySet().removeIf(key -> !isDatapointAttribute(key));
        labels.putAll(scopeLabels);
        put(labels, NAME, name);
        return labels;
    }

    private static long[] counts(DynamicMessage buckets) {
        @SuppressWarnings("unchecked")
        List<Long> counts = (List<Long>) buckets.getField(OtlpDescriptors.EXP_HISTOGRAM_BUCKETS_COUNTS);
        long[] result = new long[counts.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = counts.get(i);
        }
        return result;
    }

    /** An OTLP unsigned 64-bit count, one past a long's range read as itself. */
    private static double unsigned(long value) {
        return value >= 0 ? value : value + 0x1p64;
    }

    private static Double numberValue(DynamicMessage point) {
        if (point.hasField(OtlpDescriptors.NUMBER_POINT_AS_DOUBLE)) {
            return (Double) point.getField(OtlpDescriptors.NUMBER_POINT_AS_DOUBLE);
        }
        if (point.hasField(OtlpDescriptors.NUMBER_POINT_AS_INT)) {
            return ((Long) point.getField(OtlpDescriptors.NUMBER_POINT_AS_INT)).doubleValue();
        }
        return null;
    }

    /**
     * A resource's attributes as {@code @resource.<key>}, but for an enriched request's {@code tag.<key>}, an AWS
     * resource tag, which is {@code @aws.tag.<key>}.
     */
    private static void putResourceAttributes(Map<String, String> labels, List<DynamicMessage> attributes,
                                              boolean enriched) {
        for (DynamicMessage attribute : attributes) {
            String key = (String) attribute.getField(OtlpDescriptors.KV_KEY);
            if (!key.isEmpty()) {
                String name = enriched && key.startsWith(TAG_ATTRIBUTE) && key.length() > TAG_ATTRIBUTE.length()
                        ? AWS_TAG + key.substring(TAG_ATTRIBUTE.length()) : RESOURCE + key;
                put(labels, name, text((DynamicMessage) attribute.getField(OtlpDescriptors.KV_VALUE)));
            }
        }
    }

    private static void putAttributes(Map<String, String> labels, String prefix, List<DynamicMessage> attributes) {
        for (DynamicMessage attribute : attributes) {
            String key = (String) attribute.getField(OtlpDescriptors.KV_KEY);
            if (!key.isEmpty()) {
                put(labels, prefix + key, text((DynamicMessage) attribute.getField(OtlpDescriptors.KV_VALUE)));
            }
        }
    }

    private static void put(Map<String, String> labels, String name, String value) {
        if (value != null && !value.isEmpty()) {
            labels.put(name, value);
        }
    }

    /** An attribute value as a label's text, as the OpenTelemetry Collector renders a value as a string. */
    static String text(DynamicMessage value) {
        FieldDescriptor set = value.getOneofFieldDescriptor(OtlpDescriptors.ANY_VALUE_ONEOF);
        if (set == null) {
            return "";
        }
        Object field = value.getField(set);
        if (set == OtlpDescriptors.STRING_VALUE) {
            return (String) field;
        }
        if (set == OtlpDescriptors.DOUBLE_VALUE) {
            return number((Double) field);
        }
        if (set == OtlpDescriptors.ARRAY_VALUE || set == OtlpDescriptors.KVLIST_VALUE) {
            try {
                return MAPPER.writeValueAsString(json(value));
            } catch (JacksonException e) {
                throw new IllegalStateException("An OTLP attribute value could not be written as JSON", e);
            }
        }
        if (set == OtlpDescriptors.BYTES_VALUE) {
            return Base64.getEncoder().encodeToString(((ByteString) field).toByteArray());
        }
        return String.valueOf(field);
    }

    private static JsonNode json(DynamicMessage value) {
        FieldDescriptor set = value.getOneofFieldDescriptor(OtlpDescriptors.ANY_VALUE_ONEOF);
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        if (set == null) {
            return nodes.nullNode();
        }
        Object field = value.getField(set);
        if (set == OtlpDescriptors.ARRAY_VALUE) {
            ArrayNode array = nodes.arrayNode();
            for (DynamicMessage element : getList((DynamicMessage) field, OtlpDescriptors.ARRAY_VALUES)) {
                array.add(json(element));
            }
            return array;
        }
        if (set == OtlpDescriptors.KVLIST_VALUE) {
            SortedMap<String, JsonNode> entries = new TreeMap<>();
            for (DynamicMessage entry : getList((DynamicMessage) field, OtlpDescriptors.KVLIST_VALUES)) {
                entries.put((String) entry.getField(OtlpDescriptors.KV_KEY),
                        json((DynamicMessage) entry.getField(OtlpDescriptors.KV_VALUE)));
            }
            ObjectNode object = nodes.objectNode();
            entries.forEach(object::set);
            return object;
        }
        if (set == OtlpDescriptors.BOOL_VALUE) {
            return nodes.booleanNode((Boolean) field);
        }
        if (set == OtlpDescriptors.INT_VALUE) {
            return nodes.numberNode((Long) field);
        }
        if (set == OtlpDescriptors.DOUBLE_VALUE) {
            return nodes.numberNode((Double) field);
        }
        return nodes.stringNode(text(value));
    }

    /**
     * A double as JavaScript prints a number, which the OpenTelemetry Collector renders one as: the shortest decimal
     * that reads back as the same double, in plain notation from 1e-7 up to 1e21 and in exponent notation outside it
     * ({@code 1e+21}, {@code 1.5e-7}). {@code NaN}, {@code +Inf} and {@code -Inf} are spelled as Prometheus spells
     * them.
     */
    static String number(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (value == 0) {
            return "0";
        }
        BigDecimal decimal = new BigDecimal(Double.toString(value)).stripTrailingZeros();
        double magnitude = Math.abs(value);
        if (magnitude >= 1e-7 && magnitude < 1e21) {
            return decimal.toPlainString();
        }
        String digits = decimal.unscaledValue().abs().toString();
        int exponent = digits.length() - 1 - decimal.scale();
        String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
        return (value < 0 ? "-" : "") + mantissa + "e" + (exponent < 0 ? "-" : "+") + Math.abs(exponent);
    }

    private static int compareLabels(SortedMap<String, String> left, SortedMap<String, String> right) {
        Iterator<Map.Entry<String, String>> l = left.entrySet().iterator();
        Iterator<Map.Entry<String, String>> r = right.entrySet().iterator();
        while (l.hasNext() && r.hasNext()) {
            Map.Entry<String, String> a = l.next();
            Map.Entry<String, String> b = r.next();
            int byName = a.getKey().compareTo(b.getKey());
            if (byName != 0) {
                return byName;
            }
            int byValue = a.getValue().compareTo(b.getValue());
            if (byValue != 0) {
                return byValue;
            }
        }
        return Boolean.compare(l.hasNext(), r.hasNext());
    }
}
