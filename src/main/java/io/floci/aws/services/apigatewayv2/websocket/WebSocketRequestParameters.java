package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigatewayv2.proxy.ContextValueResolver;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * A WebSocket integration's {@code RequestParameters}, which map in the REST API way: the key names what the
 * integration request gets, {@code integration.request.header.<name>} or
 * {@code integration.request.querystring.<name>}, and the value where it comes from, a static {@code 'value'},
 * {@code context.<name>}, {@code stageVariables.<name>}, {@code route.request.header.<name>},
 * {@code route.request.querystring.<name>} or {@code route.request.body.<JSONPath>}. They are read from the route's
 * proxy event: the context is its {@code requestContext}, the body its message, and the headers and query string
 * the handshake's, which only the {@code $connect} event carries. A header name matches regardless of case.
 *
 * <p>Any other source, and a source that resolves to nothing, leaves the parameter unset, as a REST API's
 * mapping does.
 */
final class WebSocketRequestParameters {

    private static final String HEADER = "integration.request.header.";
    private static final String QUERYSTRING = "integration.request.querystring.";
    private static final String CONTEXT = "context.";
    private static final String STAGE_VARIABLES = "stageVariables.";
    private static final String BODY = "route.request.body.";
    private static final String ROUTE_HEADER = "route.request.header.";
    private static final String ROUTE_QUERYSTRING = "route.request.querystring.";

    /** The mapped headers, case-insensitive like HTTP header names, and query string parameters. */
    record Mapped(Map<String, String> headers, Map<String, String> querystring) {
    }

    private WebSocketRequestParameters() {
    }

    static Mapped apply(Map<String, String> requestParameters, JsonNode event, Map<String, String> stageVariables,
                        ContextValueResolver valueResolver) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, String> querystring = new LinkedHashMap<>();
        if (requestParameters == null) {
            return new Mapped(headers, querystring);
        }
        for (Map.Entry<String, String> parameter : requestParameters.entrySet()) {
            String destination = parameter.getKey();
            String value = resolve(parameter.getValue(), event, stageVariables, valueResolver);
            if (value == null) {
                continue;
            }
            if (destination.startsWith(HEADER)) {
                headers.put(destination.substring(HEADER.length()), value);
            } else if (destination.startsWith(QUERYSTRING)) {
                querystring.put(destination.substring(QUERYSTRING.length()), value);
            }
        }
        return new Mapped(headers, querystring);
    }

    static String resolve(String source, JsonNode event, Map<String, String> stageVariables,
                          ContextValueResolver valueResolver) {
        if (source == null) {
            return null;
        }
        if (source.length() >= 2 && source.startsWith("'") && source.endsWith("'")) {
            return source.substring(1, source.length() - 1);
        }
        if (source.startsWith(STAGE_VARIABLES)) {
            return stageVariables != null ? stageVariables.get(source.substring(STAGE_VARIABLES.length())) : null;
        }
        if (event == null) {
            return null;
        }
        if (source.startsWith(CONTEXT)) {
            JsonNode value = event.path("requestContext");
            for (String segment : source.substring(CONTEXT.length()).split("\\.")) {
                value = value.path(segment);
            }
            return scalar(value);
        }
        if (source.startsWith(BODY)) {
            return valueResolver.jsonPath(JsonNodes.asText(event.path("body"), null), source.substring(BODY.length()));
        }
        if (source.startsWith(ROUTE_HEADER)) {
            String name = source.substring(ROUTE_HEADER.length());
            for (Map.Entry<String, JsonNode> header : event.path("headers").properties()) {
                if (header.getKey().equalsIgnoreCase(name)) {
                    return scalar(header.getValue());
                }
            }
            return null;
        }
        if (source.startsWith(ROUTE_QUERYSTRING)) {
            return scalar(event.path("queryStringParameters").path(source.substring(ROUTE_QUERYSTRING.length())));
        }
        return null;
    }

    private static String scalar(JsonNode value) {
        return value.isValueNode() && !value.isNull() ? JsonNodes.asText(value) : null;
    }
}
