package io.floci.aws.core.common;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/** Splits an AWS event stream into its messages, checking the prelude and message CRCs of each. */
public final class AwsEventStreamDecoder {

    private static final int STRING_HEADER = 7;

    private AwsEventStreamDecoder() {
    }

    /** One message, its headers in the order they were written. */
    public record Message(LinkedHashMap<String, String> headers, byte[] payload) {

        /** The event type of an event message, or the message type of any other. */
        public String type() {
            return headers.getOrDefault(":event-type", headers.get(":message-type"));
        }

        public boolean isException() {
            return "exception".equals(headers.get(":message-type"));
        }

        /** The message as {@link AwsEventStreamEncoder} writes it. */
        public byte[] encode() {
            try {
                return AwsEventStreamEncoder.encodeMessage(headers, payload);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public static List<Message> decode(byte[] stream) {
        List<Message> messages = new ArrayList<>();
        int offset = 0;
        try {
            while (offset < stream.length) {
                DataInputStream in = new DataInputStream(
                        new ByteArrayInputStream(stream, offset, stream.length - offset));
                int totalLength = in.readInt();
                int headersLength = in.readInt();
                int preludeCrc = in.readInt();
                requireCrc(stream, offset, 8, preludeCrc, "prelude");
                LinkedHashMap<String, String> headers = new LinkedHashMap<>();
                int headersRead = 0;
                while (headersRead < headersLength) {
                    int nameLength = in.readUnsignedByte();
                    String name = new String(in.readNBytes(nameLength), StandardCharsets.UTF_8);
                    int valueType = in.readUnsignedByte();
                    if (valueType != STRING_HEADER) {
                        throw new IllegalStateException("header " + name + " is not a string: type " + valueType);
                    }
                    int valueLength = in.readUnsignedShort();
                    headers.put(name, new String(in.readNBytes(valueLength), StandardCharsets.UTF_8));
                    headersRead += 1 + nameLength + 1 + 2 + valueLength;
                }
                byte[] payload = in.readNBytes(totalLength - 12 - headersLength - 4);
                int messageCrc = in.readInt();
                requireCrc(stream, offset, totalLength - 4, messageCrc, "message");
                messages.add(new Message(headers, payload));
                offset += totalLength;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Truncated event stream at byte " + offset, e);
        }
        return messages;
    }

    /**
     * An output stream that hands {@code sink} each message once whole, checked as {@link #decode} checks it. A bad
     * prelude fails as soon as it arrives, and closing it with part of a message left fails as truncated.
     */
    public static OutputStream messages(Consumer<Message> sink) {
        return new MessageStream(sink);
    }

    /** Keeps the bytes of the message being written, and decodes each message as its last byte arrives. */
    private static final class MessageStream extends OutputStream {

        private static final int PRELUDE = 12;
        private static final int PRELUDE_AND_CRC = 16;

        private final Consumer<Message> sink;
        private byte[] buffer = new byte[1024];
        private int start;
        private int end;
        private long consumed;
        private boolean preludeChecked;

        MessageStream(Consumer<Message> sink) {
            this.sink = sink;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (end + len > buffer.length) {
                int held = end - start;
                byte[] grown = held + len > buffer.length ? new byte[Math.max(buffer.length * 2, held + len)] : buffer;
                System.arraycopy(buffer, start, grown, 0, held);
                buffer = grown;
                start = 0;
                end = held;
            }
            System.arraycopy(b, off, buffer, end, len);
            end += len;
            forwardWholeMessages();
        }

        /** Fails as {@link #decode} does when part of a message was written and never finished. */
        @Override
        public void close() {
            if (end > start) {
                throw new UncheckedIOException("Truncated event stream at byte " + consumed,
                        new IOException((end - start) + " bytes of an unfinished message"));
            }
        }

        private void forwardWholeMessages() {
            while (end - start >= PRELUDE) {
                int totalLength = readInt(start);
                if (!preludeChecked) {
                    requireCrc(buffer, start, 8, readInt(start + 8), "prelude");
                    if (totalLength < PRELUDE_AND_CRC) {
                        throw new IllegalStateException("Bad event stream message length " + totalLength);
                    }
                    preludeChecked = true;
                }
                if (end - start < totalLength) {
                    return;
                }
                List<Message> decoded = decode(Arrays.copyOfRange(buffer, start, start + totalLength));
                start += totalLength;
                consumed += totalLength;
                preludeChecked = false;
                decoded.forEach(sink);
            }
        }

        private int readInt(int at) {
            return ((buffer[at] & 0xff) << 24) | ((buffer[at + 1] & 0xff) << 16) | ((buffer[at + 2] & 0xff) << 8)
                    | (buffer[at + 3] & 0xff);
        }
    }

    private static void requireCrc(byte[] stream, int offset, int length, int expected, String part) {
        CRC32 crc = new CRC32();
        crc.update(Arrays.copyOfRange(stream, offset, offset + length));
        if ((int) crc.getValue() != expected) {
            throw new IllegalStateException("Bad " + part + " CRC in the message at byte " + offset);
        }
    }
}
