package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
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

    static Response error(PromQlException error) {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("status", "error");
        envelope.put("errorType", error.errorType());
        envelope.put("error", error.getMessage());
        return Response.status(error.status()).entity(envelope.toString()).type(MediaType.APPLICATION_JSON_TYPE)
                .build();
    }
}
