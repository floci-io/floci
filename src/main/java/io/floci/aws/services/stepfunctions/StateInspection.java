package io.floci.aws.services.stepfunctions;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * What {@code TestState} shows of a state's input and output processing. The executor reports each step to it while it
 * runs the state. A value no step changed is answered with the text the request gave it in, as AWS does, and any other
 * is written without whitespace.
 */
final class StateInspection {

    private final ObjectMapper mapper;
    private final boolean jsonata;
    private final boolean traced;
    private final boolean secretsRevealed;
    private final Map<JsonNode, String> sent = new IdentityHashMap<>();
    private final ObjectNode data;
    private ObjectNode errorDetails;

    StateInspection(ObjectMapper mapper, boolean jsonata, boolean traced, boolean secretsRevealed) {
        this.mapper = mapper;
        this.jsonata = jsonata;
        this.traced = traced;
        this.secretsRevealed = secretsRevealed;
        this.data = mapper.createObjectNode();
    }

    /** Reads {@code text}, a value of the request, remembering how it was written. */
    JsonNode read(String text) throws JacksonException {
        JsonNode value = mapper.readTree(text);
        sent.put(value, text);
        return value;
    }

    String text(JsonNode value) {
        return sent.getOrDefault(value, value.toString());
    }

    void record(String field, JsonNode value) {
        data.put(field, text(value));
    }

    /** Records the result of a field only the JSONPath query language has, which a JSONata state does not show. */
    void recordJsonPath(String field, JsonNode value) {
        if (!jsonata) {
            record(field, value);
        }
    }

    /** Records a Map's items or batches, which AWS writes one by one. */
    void recordItems(String field, List<JsonNode> items) {
        data.put(field, items.stream().map(JsonNode::toString).collect(Collectors.joining(", ", "[", "]")));
    }

    void recordMapLimits(int maxConcurrency, ToleratedFailures tolerated) {
        data.put("maxConcurrency", maxConcurrency);
        if (tolerated.count() != null) {
            data.put("toleratedFailureCount", tolerated.count());
        }
        if (tolerated.percentage() != null) {
            data.put("toleratedFailurePercentage", tolerated.percentage().doubleValue());
        }
    }

    void recordErrorDetail(String field, int value) {
        if (errorDetails == null) {
            errorDetails = data.putObject("errorDetails");
        }
        errorDetails.put(field, value);
    }

    /** Whether the request and the response of an HTTP Task are shown. */
    boolean isTraced() {
        return traced;
    }

    /** Whether what the connection adds to the request of an HTTP Task is shown with it. */
    boolean areSecretsRevealed() {
        return secretsRevealed;
    }

    void recordHttpRequest(String protocol, String method, String url, List<Map.Entry<String, String>> headers,
                           String body) {
        ObjectNode request = data.putObject("request");
        request.put("protocol", protocol);
        request.put("method", method);
        request.put("url", url);
        request.put("headers", headersText(headers));
        if (body != null) {
            request.put("body", body);
        }
    }

    void recordHttpResponse(String protocol, int statusCode, String statusMessage,
                            List<Map.Entry<String, String>> headers, String body) {
        ObjectNode response = data.putObject("response");
        response.put("protocol", protocol);
        response.put("statusCode", String.valueOf(statusCode));
        response.put("statusMessage", statusMessage == null ? "" : statusMessage);
        response.put("headers", headersText(headers));
        if (body != null) {
            response.put("body", body);
        }
    }

    private static String headersText(List<Map.Entry<String, String>> headers) {
        return headers.stream().map(header -> header.getKey() + ": " + header.getValue())
                .collect(Collectors.joining(", ", "[", "]"));
    }

    ObjectNode data() {
        return data;
    }
}
