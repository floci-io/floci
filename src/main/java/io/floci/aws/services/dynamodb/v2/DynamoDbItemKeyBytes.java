package io.floci.aws.services.dynamodb.v2;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The key of an item as bytes that sort like its text and give the text back. Each character
 * is written alone, so that halves of a surrogate pair keep their place.
 */
final class DynamoDbItemKeyBytes {

    private DynamoDbItemKeyBytes() {
    }

    static byte[] of(String key) {
        int length = 0;
        for (int at = 0; at < key.length(); at++) {
            length += lengthOf(key.charAt(at));
        }
        byte[] bytes = new byte[length];
        int to = 0;
        for (int at = 0; at < key.length(); at++) {
            char c = key.charAt(at);
            if (c < 0x80) {
                bytes[to++] = (byte) c;
            } else if (c < 0x800) {
                bytes[to++] = (byte) (0xc0 | c >> 6);
                bytes[to++] = (byte) (0x80 | c & 0x3f);
            } else {
                bytes[to++] = (byte) (0xe0 | c >> 12);
                bytes[to++] = (byte) (0x80 | c >> 6 & 0x3f);
                bytes[to++] = (byte) (0x80 | c & 0x3f);
            }
        }
        return bytes;
    }

    /** The position before or after every key that starts with this hash. */
    static byte[] position(String hash, boolean before) {
        byte[] bytes = of(hash);
        if (before) {
            return bytes;
        }
        byte[] after = Arrays.copyOf(bytes, bytes.length + 1);
        // No character starts with this byte.
        after[bytes.length] = -1;
        return after;
    }

    static String text(byte[] bytes) {
        int at = 0;
        while (at < bytes.length && 0 <= bytes[at]) {
            at++;
        }
        StringBuilder text = new StringBuilder(bytes.length);
        text.append(new String(bytes, 0, at, StandardCharsets.ISO_8859_1));
        while (at < bytes.length) {
            int first = bytes[at++];
            if (0 <= first) {
                text.append((char) first);
            } else if ((first & 0xe0) == 0xc0) {
                text.append((char) ((first & 0x1f) << 6 | bytes[at++] & 0x3f));
            } else {
                text.append((char) ((first & 0x0f) << 12 | (bytes[at++] & 0x3f) << 6 | bytes[at++] & 0x3f));
            }
        }
        return text.toString();
    }

    private static int lengthOf(char c) {
        return c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
    }
}
