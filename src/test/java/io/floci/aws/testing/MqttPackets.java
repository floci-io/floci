package io.floci.aws.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MQTT 3.1.1 and 5 packets written by hand, so a test decides exactly which bytes the broker sees, and the RFC 6455 frames
 * that carry them over a hand-written WebSocket.
 */
public final class MqttPackets {

    /** CONNACK, session not present, connection accepted. */
    public static final byte[] CONNACK_ACCEPTED = {0x20, 0x02, 0x00, 0x00};

    private MqttPackets() {
    }

    /** CONNECT, clean session, keep alive 60, no will, no credentials. */
    public static byte[] connect(String clientId) {
        return connect(clientId, null, null);
    }

    /** As above, with a username and a password when they are not null. */
    public static byte[] connect(String clientId, String username, String password) {
        return connect(clientId, 4, username, password, null);
    }

    /** A will: its QoS, topic and message, sent without properties and not retained. */
    public record Will(int qos, String topic, String message) {
    }

    /**
     * CONNECT at protocol level {@code version} (4 for MQTT 3.1.1, 5 for MQTT 5, which then carries empty CONNECT and
     * will properties), clean session, keep alive 60, with a username, a password and a will when they are not null.
     */
    public static byte[] connect(String clientId, int version, String username, String password, Will will) {
        int flags = 0x02 | (username == null ? 0 : 0x80) | (password == null ? 0 : 0x40)
                | (will == null ? 0 : 0x04 | (will.qos() << 3));
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf8(body, "MQTT");
        body.write(version);
        body.write(flags);
        body.write(0x00);
        body.write(0x3c);
        if (version == 5) {
            body.write(0); // No CONNECT properties.
        }
        writeUtf8(body, clientId);
        if (will != null) {
            if (version == 5) {
                body.write(0); // No will properties.
            }
            writeUtf8(body, will.topic());
            writeUtf8(body, will.message());
        }
        if (username != null) {
            writeUtf8(body, username);
        }
        if (password != null) {
            writeUtf8(body, password);
        }
        return packet(0x10, body.toByteArray());
    }

    /** SUBSCRIBE with packet identifier {@code packetId} for one topic filter at QoS 1. */
    public static byte[] subscribe(int packetId, String topicFilter) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(packetId >>> 8);
        body.write(packetId & 0xff);
        writeUtf8(body, topicFilter);
        body.write(0x01);
        return packet(0x82, body.toByteArray());
    }

    /** A packet of the fixed header byte {@code type} around {@code body}, its remaining length encoded. */
    public static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(type);
        int remaining = body.length;
        do {
            int encoded = remaining % 128;
            remaining /= 128;
            if (remaining > 0) {
                encoded |= 128;
            }
            out.write(encoded);
        } while (remaining > 0);
        out.writeBytes(body);
        return out.toByteArray();
    }

    /** A UTF-8 string with its two-byte length. */
    public static void writeUtf8(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(bytes.length >>> 8);
        out.write(bytes.length & 0xff);
        out.writeBytes(bytes);
    }

    /** A final binary frame as a client sends it, masked; the payload is under 64 KiB. */
    public static byte[] maskedBinaryFrame(byte[] payload) {
        byte[] mask = {0x12, 0x34, 0x56, 0x78};
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x82);
        if (payload.length < 126) {
            frame.write(0x80 | payload.length);
        } else {
            frame.write(0x80 | 126);
            frame.write(payload.length >>> 8);
            frame.write(payload.length & 0xff);
        }
        frame.writeBytes(mask);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i % 4]);
        }
        return frame.toByteArray();
    }

    /** The payload of the next frame the server sends, which must be a final binary frame under 126 bytes. */
    public static byte[] readBinaryFramePayload(InputStream in) throws IOException {
        int first = in.read();
        int second = in.read();
        assertEquals(0x82, first, "a final binary frame");
        int length = second & 0x7F;
        byte[] payload = in.readNBytes(length);
        assertEquals(length, payload.length);
        return payload;
    }
}
