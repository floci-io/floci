package io.floci.aws.services.bedrockruntime;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Splits an event stream body written by {@code AwsEventStreamEncoder} back into frames (string headers only). */
final class EventStreamFrames {

    private static final int PRELUDE_BYTES = 12;
    private static final int STRING_HEADER = 7;

    private EventStreamFrames() {
    }

    /** One frame: its headers, its JSON payload and its bytes as written. */
    record Frame(Map<String, String> headers, byte[] payload, byte[] raw) {

        String eventType() {
            return headers.get(":event-type");
        }

        boolean isException() {
            return "exception".equals(headers.get(":message-type"));
        }

        JsonNode json(ObjectMapper mapper) {
            return mapper.readTree(payload);
        }
    }

    static List<Frame> decode(byte[] body) {
        List<Frame> frames = new ArrayList<>();
        ByteBuffer buffer = ByteBuffer.wrap(body);
        while (buffer.remaining() >= PRELUDE_BYTES) {
            int start = buffer.position();
            int total = buffer.getInt();
            int headersLength = buffer.getInt();
            buffer.getInt();
            Map<String, String> headers = new HashMap<>();
            int headersEnd = buffer.position() + headersLength;
            while (buffer.position() < headersEnd) {
                byte[] name = new byte[buffer.get() & 0xFF];
                buffer.get(name);
                int type = buffer.get();
                if (type != STRING_HEADER) {
                    throw new IllegalStateException("Unexpected event stream header type " + type);
                }
                byte[] value = new byte[buffer.getShort() & 0xFFFF];
                buffer.get(value);
                headers.put(new String(name, StandardCharsets.UTF_8), new String(value, StandardCharsets.UTF_8));
            }
            byte[] payload = new byte[start + total - 4 - headersEnd];
            buffer.get(payload);
            buffer.getInt();
            frames.add(new Frame(headers, payload, Arrays.copyOfRange(body, start, start + total)));
        }
        return frames;
    }
}
