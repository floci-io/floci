package io.floci.aws.services.lambda.runtime;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A validated {@code PUT /2022-07-01/telemetry} request.
 *
 * <p>The host of the destination is not kept: it must be {@code sandbox.localdomain} or {@code sandbox}, which both
 * mean the environment itself. {@code port} is 0 for a TCP destination, which Floci does not deliver to.
 *
 * @see <a href="https://docs.aws.amazon.com/lambda/latest/dg/telemetry-api-reference.html">Telemetry API reference</a>
 */
record TelemetrySubscription(String schemaVersion, Set<String> types, int maxItems, int maxBytes, int timeoutMs,
                             int port, String path) {

    private static final Set<String> SCHEMA_VERSIONS = Set.of("2022-07-01", "2022-12-13", "2025-01-29");
    private static final Set<String> TYPES =
            Set.of(TelemetryEvent.PLATFORM, TelemetryEvent.FUNCTION, TelemetryEvent.EXTENSION);
    private static final int MAX_PORT = 65535;

    /** The request breaks a rule of the API; the message names every rule it breaks, as AWS does. */
    static final class InvalidSubscriptionException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidSubscriptionException(String message) {
            super(message);
        }
    }

    boolean overHttp() {
        return port > 0;
    }

    /** What makes two subscriptions of one extension the same: repeating one replaces it. */
    String destination() {
        return port + path;
    }

    static TelemetrySubscription parse(String body) throws InvalidSubscriptionException {
        JsonObject request = decode(body);
        List<String> errors = new ArrayList<>();
        Object schemaVersion = request.getValue("schemaVersion");
        if (!(schemaVersion instanceof String version) || !SCHEMA_VERSIONS.contains(version)) {
            errors.add("schemaVersion should be one of 2022-07-01, 2022-12-13, 2025-01-29");
        }
        URI uri = destinationUri(request.getValue("destination"), errors);
        Set<String> types = types(request.getValue("types"), errors);
        Object bufferingValue = request.getValue("buffering");
        if (bufferingValue != null && !(bufferingValue instanceof JsonObject)) {
            errors.add("buffering should be an object");
        }
        JsonObject buffering = bufferingValue instanceof JsonObject object ? object : new JsonObject();
        int maxItems = bounded(buffering, "maxItems", 1_000, 10_000, 10_000, errors);
        int maxBytes = bounded(buffering, "maxBytes", 262_144, 1_048_576, 262_144, errors);
        int timeoutMs = bounded(buffering, "timeoutMs", 25, 30_000, 1_000, errors);
        if (!errors.isEmpty()) {
            throw new InvalidSubscriptionException(String.join("; ", errors));
        }
        return new TelemetrySubscription(String.valueOf(schemaVersion), types, maxItems, maxBytes, timeoutMs,
                uri == null ? 0 : uri.getPort(), uri == null ? "" : pathOf(uri));
    }

    private static JsonObject decode(String body) throws InvalidSubscriptionException {
        try {
            JsonObject request = new JsonObject(body == null ? "" : body);
            if (request.getMap() != null) {
                return request;
            }
        } catch (DecodeException e) {
            throw new InvalidSubscriptionException("request body is not a valid JSON object");
        }
        throw new InvalidSubscriptionException("request body should not be null");
    }

    private static Set<String> types(Object value, List<String> errors) {
        if (!(value instanceof JsonArray types) || types.isEmpty()) {
            errors.add("types should not be empty");
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (Object type : types) {
            if (type instanceof String name && TYPES.contains(name)) {
                names.add(name);
            } else {
                errors.add("types should only contain platform, function, extension");
                return Set.of();
            }
        }
        return names;
    }

    /** The listener of an HTTP destination, or null for a TCP one and for an invalid one. */
    private static URI destinationUri(Object value, List<String> errors) {
        if (!(value instanceof JsonObject destination)) {
            errors.add("destination should not be empty");
            return null;
        }
        Object protocol = destination.getValue("protocol");
        if ("TCP".equals(protocol)) {
            if (!isWholeBetween(destination.getValue("port"), 1, MAX_PORT)) {
                errors.add("port should be between 1 and 65535");
            }
            return null;
        }
        if (!"HTTP".equals(protocol)) {
            errors.add("protocol should be HTTP or TCP");
            return null;
        }
        if (!(destination.getValue("URI") instanceof String text) || text.isBlank()) {
            errors.add("URI should not be empty");
            return null;
        }
        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            errors.add("URI is not valid");
            return null;
        }
        int before = errors.size();
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            errors.add("URI scheme should be http");
        }
        if (!TelemetrySource.SANDBOX_DOMAIN.equalsIgnoreCase(uri.getHost())
                && !TelemetrySource.SANDBOX_HOST.equalsIgnoreCase(uri.getHost())) {
            errors.add("URI host should be " + TelemetrySource.SANDBOX_DOMAIN);
        }
        if (uri.getPort() == -1) {
            errors.add("URI port is not provided");
        } else if (!isWholeBetween(uri.getPort(), 1, MAX_PORT)) {
            errors.add("URI port should be between 1 and 65535");
        }
        return errors.size() == before ? uri : null;
    }

    private static boolean isWholeBetween(Object value, int min, int max) {
        return (value instanceof Integer || value instanceof Long)
                && ((Number) value).longValue() >= min && ((Number) value).longValue() <= max;
    }

    private static String pathOf(URI uri) {
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    }

    private static int bounded(JsonObject buffering, String name, int min, int max, int fallback,
                               List<String> errors) {
        Object value = buffering.getValue(name);
        if (value == null) {
            return fallback;
        }
        if (!isWholeBetween(value, min, max)) {
            errors.add(name + " should be between " + min + " and " + max);
            return fallback;
        }
        return ((Number) value).intValue();
    }
}
