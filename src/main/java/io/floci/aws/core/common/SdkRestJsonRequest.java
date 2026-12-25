package io.floci.aws.core.common;

import io.floci.aws.core.common.auth.SigV4Canonicalization;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The call a REST JSON service takes for an SDK action: its method, its path with the query, its headers and its body,
 * written from a request whose members are named as the AWS SDK for Java names them.
 */
record SdkRestJsonRequest(String method, String target, Map<String, List<String>> headers, byte[] body,
                          String signingName) {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Pattern LABEL = Pattern.compile("\\{([^}+]+)(\\+?)}");
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    static boolean writes(JsonNode model, String action) {
        return "rest-json".equals(model.path("metadata").path("protocol").stringValue(null))
                && model.path("operations").has(action);
    }

    static SdkRestJsonRequest of(JsonNode model, String action, JsonNode request) {
        JsonNode metadata = model.path("metadata");
        JsonNode operation = model.path("operations").path(action);
        JsonNode shapes = model.path("shapes");
        JsonNode input = shapes.path(operation.path("input").stringValue(""));
        JsonNode members = input.path("members");
        String payloadMember = input.path("payload").stringValue(null);
        Map<String, String> modelNames = SdkJsonRequest.modelNames(input);

        Map<String, String> labels = new HashMap<>();
        List<String> query = new ArrayList<>();
        Map<String, List<String>> headers = new LinkedHashMap<>();
        ObjectNode body = NODES.objectNode();
        JsonNode payload = null;
        for (Map.Entry<String, JsonNode> given : request.properties()) {
            String name = modelNames.get(given.getKey());
            JsonNode value = given.getValue();
            if (name == null) {
                body.set(given.getKey(), value);
                continue;
            }
            JsonNode member = members.path(name);
            String shape = member.path("shape").stringValue();
            String wireName = member.path("locationName").stringValue(name);
            String location = member.path("location").stringValue("");
            if (name.equals(payloadMember)) {
                payload = value;
            } else if (location.isEmpty()) {
                body.set(wireName, SdkJsonRequest.wire(shapes, shape, value));
            } else if (!value.isNull()) {
                switch (location) {
                    case "uri" -> labels.put(wireName, text(shapes, shape, value, "iso8601"));
                    case "querystring" -> addQuery(query, shapes, shape, wireName, value);
                    case "headers" -> value.properties().forEach(entry -> headers.put(
                            (wireName + entry.getKey()).toLowerCase(Locale.ROOT), List.of(plain(entry.getValue()))));
                    default -> headers.put(wireName.toLowerCase(Locale.ROOT),
                            List.of(headerValue(shapes, member, value)));
                }
            }
        }

        String contentType = "application/json";
        byte[] bytes;
        if (payloadMember == null) {
            bytes = body.isEmpty() && !hasBodyMember(members) ? new byte[0] : utf8(body.toString());
        } else {
            String shape = members.path(payloadMember).path("shape").stringValue();
            String type = type(shapes, shape);
            if ("blob".equals(type) || "string".equals(type)) {
                bytes = payload == null || payload.isNull() ? new byte[0] : utf8(plain(payload));
                contentType = "blob".equals(type) ? "application/octet-stream" : "text/plain";
            } else {
                bytes = utf8(payload == null || payload.isNull()
                        ? "{}" : SdkJsonRequest.wire(shapes, shape, payload).toString());
            }
        }
        if (bytes.length > 0) {
            headers.putIfAbsent("content-type", List.of(contentType));
        }
        return new SdkRestJsonRequest(operation.path("method").stringValue(),
                target(operation.path("uri").stringValue(), labels, query), headers, bytes,
                metadata.path("signingName").stringValue(metadata.path("endpointPrefix").stringValue()));
    }

    private static boolean hasBodyMember(JsonNode members) {
        for (JsonNode member : members) {
            if (!member.has("location")) {
                return true;
            }
        }
        return false;
    }

    private static String target(String uri, Map<String, String> labels, List<String> query) {
        int mark = uri.indexOf('?');
        StringBuilder path = new StringBuilder();
        Matcher label = LABEL.matcher(mark < 0 ? uri : uri.substring(0, mark));
        while (label.find()) {
            String value = labels.get(label.group(1));
            if (value == null || value.isEmpty()) {
                throw new AwsException("ValidationException", "The request has no " + label.group(1) + ".", 400);
            }
            String encoded = label.group(2).isEmpty()
                    ? SigV4Canonicalization.uriEncode(value)
                    : Arrays.stream(value.split("/", -1)).map(SigV4Canonicalization::uriEncode)
                            .collect(Collectors.joining("/"));
            label.appendReplacement(path, Matcher.quoteReplacement(encoded));
        }
        label.appendTail(path);
        List<String> parameters = new ArrayList<>();
        if (mark >= 0) {
            parameters.add(uri.substring(mark + 1));
        }
        parameters.addAll(query);
        return parameters.isEmpty() ? path.toString() : path + "?" + String.join("&", parameters);
    }

    private static void addQuery(List<String> query, JsonNode shapes, String shape, String name, JsonNode value) {
        if (value.isObject()) {
            for (Map.Entry<String, JsonNode> entry : value.properties()) {
                each(entry.getValue()).forEach(item -> query.add(parameter(entry.getKey(), plain(item))));
            }
            return;
        }
        String member = value.isArray() ? shapes.path(shape).path("member").stringValue("string") : shape;
        each(value).forEach(item -> query.add(parameter(name, text(shapes, member, item, "iso8601"))));
    }

    private static List<JsonNode> each(JsonNode value) {
        return value.isArray() ? value.valueStream().toList() : List.of(value);
    }

    private static String parameter(String name, String value) {
        return SigV4Canonicalization.uriEncode(name) + "=" + SigV4Canonicalization.uriEncode(value);
    }

    private static String headerValue(JsonNode shapes, JsonNode member, JsonNode value) {
        String shape = member.path("shape").stringValue();
        if (member.path("jsonvalue").asBoolean(false) || "blob".equals(type(shapes, shape))) {
            return Base64.getEncoder().encodeToString(utf8(plain(value)));
        }
        if (value.isArray()) {
            String item = shapes.path(shape).path("member").stringValue("string");
            return value.valueStream().map(each -> text(shapes, item, each, "rfc822")).collect(Collectors.joining(","));
        }
        return text(shapes, shape, value, "rfc822");
    }

    private static String type(JsonNode shapes, String shape) {
        return shapes.path(shape).path("type").stringValue(shape);
    }

    /** The text of a scalar outside the body, where a timestamp takes the format of its place unless its shape names one. */
    private static String text(JsonNode shapes, String shape, JsonNode value, String timestampFormat) {
        if (!"timestamp".equals(type(shapes, shape)) || !value.isString()) {
            return plain(value);
        }
        Instant instant;
        try {
            instant = OffsetDateTime.parse(value.stringValue()).toInstant();
        } catch (DateTimeParseException e) {
            return value.stringValue();
        }
        return switch (shapes.path(shape).path("timestampFormat").stringValue(timestampFormat)) {
            case "unixTimestamp" -> SdkJsonRequest.epochSeconds(value).toString();
            case "rfc822" -> HTTP_DATE.format(instant);
            default -> DateTimeFormatter.ISO_INSTANT.format(instant);
        };
    }

    private static String plain(JsonNode value) {
        return value.isString() ? value.stringValue() : value.toString();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
