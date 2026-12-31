package io.floci.aws.services.lambda.runtime;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * One Telemetry API event: a {@code platform.*} event, or a log line of the function or of an extension.
 *
 * @see <a href="https://docs.aws.amazon.com/lambda/latest/dg/telemetry-schema-reference.html">Event schema</a>
 */
final class TelemetryEvent {

    static final String PLATFORM = "platform";
    static final String FUNCTION = "function";
    static final String EXTENSION = "extension";

    /** Every log line is a string in it, and its escapes make a JSON line no smaller than the object it holds. */
    private static final String LARGEST_SCHEMA = "2022-07-01";
    private static final String FIRST_SCHEMA_WITH_JSON_LOGS = "2022-12-13";
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final Instant time;
    private final String type;
    private final Object record;
    private final String line;

    private TelemetryEvent(Instant time, String type, Object record, String line) {
        this.time = time;
        this.type = type;
        this.record = record;
        this.line = line;
    }

    /** @param name the event's name without its {@code platform.} prefix */
    static TelemetryEvent platform(String name, JsonObject record) {
        return new TelemetryEvent(Instant.now(), PLATFORM + "." + name, record, null);
    }

    /** @param jsonLogs whether the function logs in JSON format, which makes a JSON line an object */
    static TelemetryEvent log(String category, String line, boolean jsonLogs) {
        return new TelemetryEvent(Instant.now(), category, jsonLogs ? structured(line) : line, line);
    }

    static String format(Instant time) {
        return TIME_FORMAT.format(time);
    }

    /** The subscription type that covers this event. */
    String category() {
        return line == null ? PLATFORM : type;
    }

    /** Schema versions before 2022-12-13 carry every log line as a string. */
    String encode(String schemaVersion) {
        boolean asText = line != null && schemaVersion.compareTo(FIRST_SCHEMA_WITH_JSON_LOGS) < 0;
        return new JsonObject()
                .put("time", format(time))
                .put("type", type)
                .put("record", asText ? line : record)
                .encode();
    }

    /** The size of the event in bytes, in the schema version where it is largest. */
    int maxSize() {
        return encode(LARGEST_SCHEMA).getBytes(StandardCharsets.UTF_8).length;
    }

    private static Object structured(String line) {
        if (!line.startsWith("{")) {
            return line;
        }
        try {
            return new JsonObject(line);
        } catch (DecodeException notJson) {
            return line;
        }
    }
}
