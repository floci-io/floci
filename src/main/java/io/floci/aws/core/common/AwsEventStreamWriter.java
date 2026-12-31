package io.floci.aws.core.common;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;

/**
 * Frames streaming events (messageStart, contentBlockDelta, ...) as
 * {@code application/vnd.amazon.eventstream} messages and writes each one to the response
 * {@link OutputStream} as soon as it's known, so SDK clients see incremental delivery instead
 * of the whole response landing at once - the same binary framing S3 Select and Kinesis
 * SubscribeToShard build elsewhere in Floci, just written frame-by-frame instead of batched.
 */
public final class AwsEventStreamWriter {

    /** The content type of a response made of the frames this class writes. */
    public static final String MEDIA_TYPE = "application/vnd.amazon.eventstream";

    private AwsEventStreamWriter() {
    }

    /** Writes a normal event frame ({@code :message-type: event}), e.g. messageStart, contentBlockDelta. */
    public static void writeEvent(ObjectMapper mapper, OutputStream out, String eventType, ObjectNode payload) {
        writeFrame(mapper, out, "event", ":event-type", eventType, payload);
    }

    /** Writes a normal event frame whose payload is JSON the caller has already serialized. */
    public static void writeEvent(OutputStream out, String eventType, byte[] jsonPayload) {
        writeFrame(out, "event", ":event-type", eventType, jsonPayload);
    }

    /** Writes a normal event frame whose payload is the bytes of a blob member, sent as they are. */
    public static void writeBlobEvent(OutputStream out, String eventType, byte[] payload) {
        writeFrame(out, "event", ":event-type", eventType, "application/octet-stream", payload);
    }

    /**
     * Writes a modeled-exception frame ({@code :message-type: exception}) - the wire shape real
     * Bedrock uses to report a stream failure after the HTTP 200 response has already been
     * committed. The AWS SDK's generic JSON error unmarshaller reads {@code :exception-type} to
     * pick the matching modeled exception class (e.g. ModelStreamErrorException), the same way
     * it reads {@code x-amzn-ErrorType} for a regular non-streaming error response.
     */
    public static void writeException(ObjectMapper mapper, OutputStream out, String exceptionType, ObjectNode payload) {
        writeFrame(mapper, out, "exception", ":exception-type", exceptionType, payload);
    }

    private static void writeFrame(ObjectMapper mapper, OutputStream out, String messageType, String typeHeaderName,
            String typeValue, ObjectNode payload) {
        byte[] json;
        try {
            json = mapper.writeValueAsBytes(payload);
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
        writeFrame(out, messageType, typeHeaderName, typeValue, json);
    }

    private static void writeFrame(OutputStream out, String messageType, String typeHeaderName, String typeValue,
            byte[] json) {
        writeFrame(out, messageType, typeHeaderName, typeValue, "application/json", json);
    }

    private static void writeFrame(OutputStream out, String messageType, String typeHeaderName, String typeValue,
            String contentType, byte[] payload) {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        headers.put(":message-type", messageType);
        headers.put(typeHeaderName, typeValue);
        headers.put(":content-type", contentType);
        try {
            out.write(AwsEventStreamEncoder.encodeMessage(headers, payload));
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
