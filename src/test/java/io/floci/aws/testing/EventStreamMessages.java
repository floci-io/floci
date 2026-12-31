package io.floci.aws.testing;

import io.floci.aws.core.common.AwsEventStreamDecoder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Splits an AWS event stream into its messages through {@link AwsEventStreamDecoder}, which checks their CRCs. */
public final class EventStreamMessages {

    private EventStreamMessages() {
    }

    public record Message(Map<String, String> headers, byte[] payload) {

        /** The event type of an event message, or the message type of any other. */
        public String type() {
            return headers.getOrDefault(":event-type", headers.get(":message-type"));
        }

        public String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    public static List<Message> decode(byte[] stream) {
        return AwsEventStreamDecoder.decode(stream).stream()
                .map(message -> new Message(message.headers(), message.payload())).toList();
    }

    /** The result of a SelectObjectContent response: the payloads of its Records events, joined. */
    public static String records(List<Message> messages) {
        return messages.stream().filter(message -> "Records".equals(message.type())).map(Message::text)
                .collect(Collectors.joining());
    }
}
