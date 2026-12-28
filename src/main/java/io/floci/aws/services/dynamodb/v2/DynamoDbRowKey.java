package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbKeyHash;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * The part of an index row's key that only the index needs, as bytes: the hash of its partition key, then its values.
 * The key of the item in the table follows it and makes it unique, but the record of the item has that one already. It
 * sorts like the values in it. Nothing stores it, so its form can change.
 */
final class DynamoDbRowKey {

    static final int HASH_BYTES = DynamoDbKeyHash.HEX_LENGTH / 2;

    // Behind a zero, in this order: the start of a value, the position after all values, and a zero in a value.
    private static final byte VALUE = 1;
    private static final byte AFTER = 2;
    private static final byte ZERO = -1;

    private byte[] bytes;
    private int length = HASH_BYTES;

    DynamoDbRowKey(String hash) {
        bytes = Arrays.copyOf(HexFormat.of().parseHex(hash), 128);
    }

    /** Adds a key value. A missing one sorts before all others. */
    DynamoDbRowKey add(JsonNode value) {
        return add(value == null ? new byte[0] : DynamoDbKeyHash.bytesOf(value));
    }

    DynamoDbRowKey add(byte[] value) {
        if (bytes.length < length + 2 + 2 * value.length) {
            bytes = Arrays.copyOf(bytes, Math.max(2 * bytes.length, length + 2 + 2 * value.length));
        }
        length++;
        bytes[length++] = VALUE;
        for (byte b : value) {
            bytes[length++] = b;
            if (b == 0) {
                bytes[length++] = ZERO;
            }
        }
        return this;
    }

    /** The position before or after every key that starts with the values added so far, this one included. */
    byte[] position(boolean before) {
        byte[] position = Arrays.copyOf(bytes, before ? length : length + 2);
        if (!before) {
            position[length] = 0;
            position[length + 1] = AFTER;
        }
        return position;
    }

    /** Adds the hash that orders the rows with the same values. It is the last part, and has always the same length. */
    byte[] withTie(byte[] hash) {
        int start = length + 2;
        byte[] key = Arrays.copyOf(bytes, start + hash.length);
        key[length] = 0;
        key[length + 1] = VALUE;
        System.arraycopy(hash, 0, key, start, hash.length);
        return key;
    }

    /** The whole key of a row. */
    static byte[] whole(byte[] rowKey, byte[] tableKey) {
        byte[] key = Arrays.copyOf(rowKey, rowKey.length + tableKey.length);
        System.arraycopy(tableKey, 0, key, rowKey.length, tableKey.length);
        return key;
    }

    /** The hash a key starts with. */
    static String hash(byte[] key) {
        return HexFormat.of().formatHex(key, 0, HASH_BYTES);
    }
}
