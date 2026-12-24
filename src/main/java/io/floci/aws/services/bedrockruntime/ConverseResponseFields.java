package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamEncoder;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.services.bedrockruntime.backend.BedrockValidationErrors.invalid;

/**
 * Keeps the {@code additionalModelResponseFields} a Converse or ConverseStream request asks for in
 * {@code additionalModelResponseFieldPaths}; the rules are in {@code docs/services/bedrock-runtime.md}.
 */
final class ConverseResponseFields {

    private static final String PATHS = "additionalModelResponseFieldPaths";
    private static final String FIELDS = "additionalModelResponseFields";
    private static final String STOP_SEQUENCE = "/stop_sequence";
    private static final String INVALID_POINTER = "The additionalModelResponseFieldPaths field contains an invalid "
            + "JSON pointer at index %d. Correct the JSON pointer at index %d and try again.";
    /** An event stream message's prelude and trailing CRC: the least a frame's total length can be. */
    private static final int MIN_FRAME_LENGTH = 16;

    private final List<JsonPointer> paths;

    private ConverseResponseFields(List<JsonPointer> paths) {
        this.paths = paths;
    }

    /** The request's paths; one that is not a JSON pointer fails with 400 before any backend runs. */
    static ConverseResponseFields of(JsonNode request) {
        List<JsonPointer> paths = new ArrayList<>();
        JsonNode requested = request.path(PATHS);
        if (requested.isArray()) {
            for (int i = 0; i < requested.size(); i++) {
                paths.add(pointer(requested.get(i), i));
            }
        }
        return new ConverseResponseFields(List.copyOf(paths));
    }

    /** {@code response} with only the requested fields; a requested {@code /stop_sequence} it lacks is null. */
    ObjectNode converse(ObjectNode response) {
        ObjectNode selected = select(response.remove(FIELDS), false);
        if (!selected.isEmpty()) {
            response.set(FIELDS, selected);
        }
        return response;
    }

    /** {@code stream} with only the requested fields on {@code messageStop}, never {@code stop_sequence}. */
    Consumer<OutputStream> stream(Consumer<OutputStream> stream, ObjectMapper mapper) {
        return out -> {
            MessageStopFilter filter = new MessageStopFilter(out, mapper);
            stream.accept(filter);
            filter.writeRest();
        };
    }

    private static JsonPointer pointer(JsonNode path, int index) {
        if (path.isString() && !path.stringValue().isEmpty()) {
            try {
                return JsonPointer.compile(path.stringValue());
            } catch (IllegalArgumentException ignored) {
                // A malformed pointer is answered below, with the same message as any other invalid path.
            }
        }
        throw invalid(String.format(INVALID_POINTER, index, index));
    }

    private ObjectNode select(JsonNode supplied, boolean streamed) {
        ObjectNode selected = JsonNodeFactory.instance.objectNode();
        for (JsonPointer path : paths) {
            boolean stopSequence = STOP_SEQUENCE.equals(path.toString());
            if (streamed && stopSequence) {
                continue;
            }
            JsonNode value = supplied == null ? null : supplied.at(path);
            if (value != null && !value.isMissingNode()) {
                put(selected, path, value.deepCopy());
            } else if (stopSequence) {
                put(selected, path, NullNode.getInstance());
            }
        }
        return selected;
    }

    private static void put(ObjectNode target, JsonPointer path, JsonNode value) {
        ObjectNode parent = target;
        JsonPointer rest = path;
        while (!rest.tail().matches()) {
            String name = rest.getMatchingProperty();
            JsonNode existing = parent.get(name);
            if (existing instanceof ObjectNode child) {
                parent = child;
            } else if (existing != null) {
                return;
            } else {
                parent = parent.putObject(name);
            }
            rest = rest.tail();
        }
        parent.set(rest.getMatchingProperty(), value);
    }

    /** Forwards each event stream frame once it is complete, rewriting only {@code messageStop}. */
    private final class MessageStopFilter extends OutputStream {

        private final OutputStream out;
        private final ObjectMapper mapper;
        /** Bytes not yet forwarded are {@code buffer[start, end)}. */
        private byte[] buffer = new byte[0];
        private int start;
        private int end;

        MessageStopFilter(OutputStream out, ObjectMapper mapper) {
            this.out = out;
            this.mapper = mapper;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            append(bytes, offset, length);
            while (end - start >= Integer.BYTES) {
                int total = ByteBuffer.wrap(buffer, start, Integer.BYTES).getInt();
                if (total < MIN_FRAME_LENGTH || end - start < total) {
                    break;
                }
                out.write(filtered(Arrays.copyOfRange(buffer, start, start + total)));
                start += total;
            }
            if (start == end) {
                start = 0;
                end = 0;
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        /** Passes on bytes that never formed a whole frame, so a truncated stream stays visible to the client. */
        void writeRest() {
            if (start == end) {
                return;
            }
            try {
                out.write(buffer, start, end - start);
                out.flush();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** Appends after the unforwarded bytes, moving them to the front or growing the buffer only when full. */
        private void append(byte[] bytes, int offset, int length) {
            if (buffer.length - end < length) {
                int live = end - start;
                byte[] target = live + length <= buffer.length ? buffer
                        : new byte[Math.max(buffer.length * 2, live + length)];
                System.arraycopy(buffer, start, target, 0, live);
                buffer = target;
                start = 0;
                end = live;
            }
            System.arraycopy(bytes, offset, buffer, end, length);
            end += length;
        }

        private byte[] filtered(byte[] frame) throws IOException {
            AwsEventStreamDecoder.Message message = AwsEventStreamDecoder.decode(frame).getFirst();
            if (message.isException() || !"messageStop".equals(message.type())
                    || !(mapper.readTree(message.payload()) instanceof ObjectNode stop)) {
                return frame;
            }
            JsonNode supplied = stop.remove(FIELDS);
            ObjectNode selected = select(supplied, true);
            if (supplied == null && selected.isEmpty()) {
                return frame;
            }
            if (!selected.isEmpty()) {
                stop.set(FIELDS, selected);
            }
            return AwsEventStreamEncoder.encodeMessage(message.headers(), mapper.writeValueAsBytes(stop));
        }
    }
}
