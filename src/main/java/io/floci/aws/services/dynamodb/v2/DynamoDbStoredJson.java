package io.floci.aws.services.dynamodb.v2;

import tools.jackson.core.SerializableString;
import tools.jackson.databind.JsonNode;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * JSON that is already in its final bytes. A {@code UTF8JsonGenerator} copies it from its block straight into the
 * answer. It asks a raw value only for its unquoted UTF-8, so the other forms are not supported.
 */
record DynamoDbStoredJson(byte[] block, int offset, int length) implements SerializableString {

    /** Reads it, when it is the value of an attribute. */
    JsonNode value() {
        return DynamoDbItemFormat.value(block, offset, length);
    }

    @Override
    public int appendUnquotedUTF8(byte[] buffer, int at) {
        if (buffer.length - at < length) {
            return -1;
        }
        System.arraycopy(block, offset, buffer, at, length);
        return length;
    }

    @Override
    public byte[] asUnquotedUTF8() {
        return Arrays.copyOfRange(block, offset, offset + length);
    }

    @Override
    public String getValue() {
        return new String(block, offset, length, StandardCharsets.UTF_8);
    }

    @Override
    public int charLength() {
        throw new UnsupportedOperationException();
    }

    @Override
    public char[] asQuotedChars() {
        throw new UnsupportedOperationException();
    }

    @Override
    public byte[] asQuotedUTF8() {
        throw new UnsupportedOperationException();
    }

    @Override
    public int appendQuotedUTF8(byte[] buffer, int at) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int appendQuoted(char[] buffer, int at) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int appendUnquoted(char[] buffer, int at) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int writeQuotedUTF8(OutputStream out) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int writeUnquotedUTF8(OutputStream out) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int putQuotedUTF8(ByteBuffer buffer) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int putUnquotedUTF8(ByteBuffer buffer) {
        throw new UnsupportedOperationException();
    }
}
