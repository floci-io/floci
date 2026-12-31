package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.restassured.response.Response;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

public final class CloudWatchTestRequests {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CloudWatchTestRequests() {
    }

    static void deleteAlarmJson(URI endpoint, String scope, String name) {
        try {
            call(endpoint, scope, true, "DeleteAlarms", Map.of("AlarmNames", List.of(name)))
                    .then().statusCode(200);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    static Response call(URI endpoint, String scope, boolean json, String operation, Map<String, ?> body) {
        if (json) {
            return given().port(endpoint.getPort()).header("Authorization", scope)
                    .contentType("application/x-amz-json-1.0")
                    .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                    .body(MAPPER.writeValueAsString(body)).post("/");
        }
        return given().port(endpoint.getPort()).header("Authorization", scope)
                .contentType("application/x-www-form-urlencoded")
                .formParams(queryParameters(operation, body)).post("/");
    }

    /** As above, for a body with nested members, which Query flattens. */
    static Response call(URI endpoint, String scope, boolean json, String operation, ObjectNode body) {
        Map<String, Object> members = new LinkedHashMap<>();
        if (json) {
            body.properties().forEach(member -> members.put(member.getKey(), member.getValue()));
        } else {
            toQuery(body).forEach((name, values) -> members.put(name, values.getFirst()));
        }
        return call(endpoint, scope, json, operation, members);
    }

    /**
     * A GetMetricData request for each of {@code stats} of one metric over 60-second periods, each query's Id its stat
     * in lower case. {@code ScanBy} is left out when it is null.
     */
    public static ObjectNode getMetricData(String namespace, String metricName, Instant start, Instant end,
                                           String scanBy, String... stats) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("StartTime", start.getEpochSecond());
        request.put("EndTime", end.getEpochSecond());
        if (scanBy != null) {
            request.put("ScanBy", scanBy);
        }
        ArrayNode queries = request.putArray("MetricDataQueries");
        for (String stat : stats) {
            ObjectNode metricStat = queries.addObject().put("Id", stat.toLowerCase(Locale.ROOT))
                    .putObject("MetricStat").put("Period", 60).put("Stat", stat);
            metricStat.putObject("Metric").put("Namespace", namespace).put("MetricName", metricName);
        }
        return request;
    }

    /** A ValidationError with {@code message} as either protocol carries it: the code in a header for JSON. */
    static void assertValidationError(Response refused, boolean json, String message) {
        refused.then().statusCode(400);
        assertEquals("ValidationError", json ? refused.header("x-amzn-query-error").split(";")[0]
                : refused.xmlPath().getString("ErrorResponse.Error.Code"));
        assertEquals(message, json ? refused.jsonPath().getString("message")
                : refused.xmlPath().getString("ErrorResponse.Error.Message"));
    }

    /** The texts of the members of the {@code list} inside {@code result}, an element of a Query response. */
    static List<String> members(Element result, String list) {
        NodeList members = ((Element) result.getElementsByTagNameNS("*", list).item(0))
                .getElementsByTagNameNS("*", "member");
        List<String> texts = new ArrayList<>();
        for (int index = 0; index < members.getLength(); index++) {
            texts.add(members.item(index).getTextContent());
        }
        return texts;
    }

    static MultivaluedMap<String, String> toQuery(JsonNode value) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        flatten(value, "", params);
        return params;
    }

    private static void flatten(JsonNode value, String prefix, MultivaluedMap<String, String> params) {
        if (value.isArray()) {
            for (int index = 0; index < value.size(); index++) {
                flatten(value.get(index), prefix + ".member." + (index + 1), params);
            }
        } else if (value.isObject()) {
            for (Map.Entry<String, JsonNode> field : value.properties()) {
                flatten(field.getValue(), prefix.isEmpty() ? field.getKey() : prefix + "." + field.getKey(), params);
            }
        } else {
            params.putSingle(prefix, value.asString());
        }
    }

    private static Map<String, Object> queryParameters(String operation, Map<String, ?> body) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("Action", operation);
        parameters.put("Version", "2010-08-01");
        for (Map.Entry<String, ?> member : body.entrySet()) {
            if (member.getValue() instanceof List<?> items) {
                if (items.isEmpty()) {
                    parameters.put(member.getKey(), "");
                }
                for (int index = 0; index < items.size(); index++) {
                    parameters.put(member.getKey() + ".member." + (index + 1), items.get(index));
                }
            } else {
                parameters.put(member.getKey(), member.getValue());
            }
        }
        return parameters;
    }
}
