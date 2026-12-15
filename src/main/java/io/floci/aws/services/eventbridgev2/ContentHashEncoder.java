package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.Digests;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Builds the bytes a content hash covers, each part with its length so no two inputs share an encoding.
 */
final class ContentHashEncoder {
    private final ByteArrayOutputStream encoded = new ByteArrayOutputStream();

    ContentHashEncoder bytes(byte[] value) {
        count(value.length);
        encoded.writeBytes(value);
        return this;
    }

    /** A null value has the length -1, so it differs from every string. */
    ContentHashEncoder text(String value) {
        if (value == null) {
            return count(-1);
        }
        return bytes(value.getBytes(StandardCharsets.UTF_8));
    }

    ContentHashEncoder count(int value) {
        encoded.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
        return this;
    }

    String sha256Hex() {
        return Digests.sha256Hex(encoded.toByteArray());
    }
}
