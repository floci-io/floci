package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EventStreamMessages;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Decodes an InvokeModelWithResponseStream body: each {@code chunk} event's {@code bytes} is the
 * base64 of one model-native stream event, which this helper decodes to JSON.
 */
public final class InvokeModelStreamEvents {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The id of an answer a guardrail wrote itself, as AWS was measured answering one. */
    public static final Pattern GUARDRAIL_RESPONSE_ID = Pattern.compile("bedrock-guardrails-[0-9a-f]{8}");

    private InvokeModelStreamEvents() {
    }

    /** One message of the stream: a decoded chunk, or an exception with its payload. */
    public record Event(boolean exception, String type, JsonNode body) {
    }

    /** Feeds each command output line to {@code writer}, numbered from 1 as the command prints them. */
    public static void write(CliStreamWriter writer, String... lines) {
        for (int i = 0; i < lines.length; i++) {
            writer.write(CliProtocol.parse(MAPPER, lines[i], i + 1), i + 1);
        }
    }

    /** Every message of {@code stream}, checking frame CRCs; chunk bodies are base64-decoded. */
    public static List<Event> decode(byte[] stream) {
        return EventStreamMessages.decode(stream).stream().map(InvokeModelStreamEvents::event).toList();
    }

    /** The decoded native events of a stream that holds only chunks. */
    public static List<JsonNode> chunks(byte[] stream) {
        return decode(stream).stream().map(event -> {
            if (event.exception()) {
                throw new AssertionError("unexpected exception frame " + event.type() + ": " + event.body());
            }
            return event.body();
        }).toList();
    }

    /** The {@code type} field of each native event. */
    public static List<String> types(List<JsonNode> chunks) {
        return chunks.stream().map(chunk -> chunk.path("type").stringValue()).toList();
    }

    private static Event event(EventStreamMessages.Message message) {
        JsonNode payload = MAPPER.readTree(message.payload());
        if ("exception".equals(message.headers().get(":message-type"))) {
            return new Event(true, message.headers().get(":exception-type"), payload);
        }
        if (!"chunk".equals(message.headers().get(":event-type")) || payload.size() != 1
                || !payload.path("bytes").isString()) {
            throw new AssertionError("expected a chunk event with only bytes, got " + message.headers() + " " + payload);
        }
        return new Event(false, "chunk", MAPPER.readTree(Base64.getDecoder().decode(payload.path("bytes").stringValue())));
    }
}
