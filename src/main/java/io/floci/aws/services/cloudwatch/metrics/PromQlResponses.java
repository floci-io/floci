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
                if (!result.warnings().isEmpty()) {
                    json.writeArrayPropertyStart("warnings");
                    for (String warning : result.warnings()) {
                        json.writeString(warning);
                    }
                    json.writeEndArray();
                }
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
                writePoint(json, millis, PromQlCalls.format(scalar.value()));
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
                    json.writeName("value");
                    writePoint(json, millis, PromQlCalls.format(sample.value()));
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
                    json.writeArrayPropertyStart("values");
                    for (int i = 0; i < series.size(); i++) {
                        writePoint(json, series.millis()[i], PromQlCalls.format(series.values()[i]));
                    }
                    json.writeEndArray();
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
