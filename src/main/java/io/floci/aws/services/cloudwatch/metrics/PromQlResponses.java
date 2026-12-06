package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The Prometheus JSON envelope CloudWatch's Prometheus-compatible API answers with: {@code status}, {@code data} and,
 * where a result was truncated, {@code warnings}; or {@code status}, {@code errorType} and {@code error}. A result is
 * written to the response as it is serialized, with no copy of it as a JSON tree or a string.
 */
final class PromQlResponses {

    private static final JsonMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .disable(StreamWriteFeature.AUTO_CLOSE_TARGET).build();

    private PromQlResponses() {
    }

    static Response success(Object data, List<String> warnings) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("status", "success");
        envelope.put("data", data);
        if (!warnings.isEmpty()) {
            envelope.put("warnings", warnings);
        }
        StreamingOutput body = output -> MAPPER.writeValue(output, envelope);
        return Response.ok(new GenericEntity<>(body, StreamingOutput.class), MediaType.APPLICATION_JSON_TYPE).build();
    }

    /**
     * A query's result: {@code resultType} and {@code result}, a sample's time in seconds with three decimals, as the
     * user guide's sample response writes it ({@code 1780000000.000}), and its value as Prometheus writes one. The
     * result is closed once written.
     */
    static Response query(PromQlQueries.Result result) {
        // The query's memory charge is given back once its result has been written, however slowly it is read.
        StreamingOutput body = output -> {
            try (result; JsonGenerator json = MAPPER.createGenerator(output)) {
                json.writeStartObject();
                json.writeStringProperty("status", "success");
                json.writeObjectPropertyStart("data");
                writeValue(json, result.value(), result.millis());
                json.writeEndObject();
                writeStrings(json, "warnings", result.warnings());
                writeStrings(json, "infos", result.infos());
                json.writeEndObject();
            }
        };
        return Response.ok(new GenericEntity<>(body, StreamingOutput.class), MediaType.APPLICATION_JSON_TYPE).build();
    }

    private static void writeValue(JsonGenerator json, PromQlValue value, long millis) {
        switch (value) {
            case PromQlValue.Scalar scalar -> {
                json.writeStringProperty("resultType", "scalar");
                json.writeName("result");
                writePoint(json, millis, PromQlCalls.formatJson(scalar.value()));
            }
            case PromQlValue.Text text -> {
                json.writeStringProperty("resultType", "string");
                json.writeName("result");
                writePoint(json, millis, text.value());
            }
            case PromQlValue.Vector vector -> {
                json.writeStringProperty("resultType", "vector");
                json.writeArrayPropertyStart("result");
                for (PromQlValue.Sample sample : vector.samples()) {
                    json.writeStartObject();
                    writeMetric(json, sample.labels());
                    if (sample.histogram() != null) {
                        json.writeName("histogram");
                        writeHistogramPoint(json, millis, sample.histogram());
                    } else {
                        json.writeName("value");
                        writePoint(json, millis, PromQlCalls.formatJson(sample.value()));
                    }
                    json.writeEndObject();
                }
                json.writeEndArray();
            }
            case PromQlValue.Matrix matrix -> {
                json.writeStringProperty("resultType", "matrix");
                json.writeArrayPropertyStart("result");
                for (PromQlValue.Series series : matrix.series()) {
                    json.writeStartObject();
                    writeMetric(json, series.labels());
                    // A series' float samples under values and its histogram samples under histograms, each only
                    // when it has some, as Prometheus writes a series.
                    if (series.size() > 0) {
                        json.writeArrayPropertyStart("values");
                        for (int i = 0; i < series.size(); i++) {
                            writePoint(json, series.millis()[i], PromQlCalls.formatJson(series.values()[i]));
                        }
                        json.writeEndArray();
                    }
                    if (series.histograms().length > 0) {
                        json.writeArrayPropertyStart("histograms");
                        for (int i = 0; i < series.histograms().length; i++) {
                            writeHistogramPoint(json, series.histogramMillis()[i], series.histograms()[i]);
                        }
                        json.writeEndArray();
                    }
                    json.writeEndObject();
                }
                json.writeEndArray();
            }
        }
    }

    private static void writeMetric(JsonGenerator json, Map<String, String> labels) {
        json.writeObjectPropertyStart("metric");
        for (Map.Entry<String, String> label : labels.entrySet()) {
            json.writeStringProperty(label.getKey(), label.getValue());
        }
        json.writeEndObject();
    }

    private static void writeStrings(JsonGenerator json, String name, List<String> values) {
        if (!values.isEmpty()) {
            json.writeArrayPropertyStart(name);
            for (String value : values) {
                json.writeString(value);
            }
            json.writeEndArray();
        }
    }

    /**
     * A histogram sample as Prometheus's API writes one: {@code [time, {"count": ..., "sum": ..., "buckets": [[rule,
     * lower, upper, count], ...]}]}, its buckets with a count lowest first and no buckets field without any.
     */
    private static void writeHistogramPoint(JsonGenerator json, long millis, PromQlHistogram histogram) {
        json.writeStartArray();
        json.writeNumber(seconds(millis));
        json.writeStartObject();
        json.writeStringProperty("count", PromQlCalls.formatJson(histogram.count()));
        json.writeStringProperty("sum", PromQlCalls.formatJson(histogram.sum()));
        boolean[] started = {false};
        histogram.forEachBucket((rule, lower, upper, count) -> {
            if (!started[0]) {
                json.writeArrayPropertyStart("buckets");
                started[0] = true;
            }
            json.writeStartArray();
            json.writeNumber(rule);
            json.writeString(PromQlCalls.formatJson(lower));
            json.writeString(PromQlCalls.formatJson(upper));
            json.writeString(PromQlCalls.formatJson(count));
            json.writeEndArray();
        });
        if (started[0]) {
            json.writeEndArray();
        }
        json.writeEndObject();
        json.writeEndArray();
    }

    private static void writePoint(JsonGenerator json, long millis, String value) {
        json.writeStartArray();
        json.writeNumber(seconds(millis));
        json.writeString(value);
        json.writeEndArray();
    }

    /** Milliseconds as seconds with three decimals: {@code 1780000000.000}. */
    static String seconds(long millis) {
        String sign = millis < 0 ? "-" : "";
        long magnitude = Math.abs(millis);
        // ASCII digits whatever the default locale.
        return sign + (magnitude / 1000) + "." + String.format(Locale.ROOT, "%03d", magnitude % 1000);
    }

    static Response error(PromQlException error) {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("status", "error");
        envelope.put("errorType", error.errorType());
        envelope.put("error", error.getMessage());
        return Response.status(error.status()).entity(envelope.toString()).type(MediaType.APPLICATION_JSON_TYPE)
                .build();
    }
}
