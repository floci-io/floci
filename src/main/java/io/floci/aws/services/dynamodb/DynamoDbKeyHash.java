package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The hash DynamoDB places and orders keys by: MD5 over "Outliers" and the bytes of the key values. */
final class DynamoDbKeyHash {

    private static final byte[] SALT = "Outliers".getBytes(StandardCharsets.US_ASCII);
    private static final int TERMINATED_BELOW_PAIRS = 20;
    private static final BigInteger MAX_HASH = BigInteger.TWO.pow(128).subtract(BigInteger.ONE);
    static final int HEX_LENGTH = 32;

    private DynamoDbKeyHash() {
    }

    /**
     * Orders items tied on an index key. DynamoDB hashes the table key attributes the index key does
     * not hold, partition key first, as one concatenation.
     */
    static Comparator<JsonNode> indexTieOrder(TableDefinition table, DynamoDbAccessPath accessPath) {
        List<String> hashed = indexTieKeyNames(table, accessPath);
        Map<JsonNode, byte[]> hashes = new IdentityHashMap<>();
        return Comparator.comparing(item -> hashes.computeIfAbsent(item, ignored -> of(item, hashed)),
                Arrays::compareUnsigned);
    }

    static List<String> indexTieKeyNames(TableDefinition table, DynamoDbAccessPath accessPath) {
        List<String> hashed = new ArrayList<>();
        Set<String> indexKeys = accessPath.keyAttributeNames();
        if (!indexKeys.contains(table.getPartitionKeyName())) {
            hashed.add(table.getPartitionKeyName());
        }
        if (table.getSortKeyName() != null && !indexKeys.contains(table.getSortKeyName())) {
            hashed.add(table.getSortKeyName());
        }
        return hashed;
    }

    /** DynamoDB gives an on-demand table and its indexes 4 partitions, and a table provisioned at 1 unit 1. */
    static int partitionCount(TableDefinition table) {
        return "PAY_PER_REQUEST".equals(table.getBillingMode()) ? 4 : 1;
    }

    /**
     * The hash of a partition key as 32 lowercase hex digits, so that text order is hash order. A partition
     * key of several attributes hashes each one behind its 4-byte length.
     */
    static String hex(JsonNode item, List<String> partitionKeyNames) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(SALT);
        for (String name : partitionKeyNames) {
            JsonNode value = item.get(name);
            if (value != null) {
                byte[] valueBytes = bytesOf(value);
                if (1 < partitionKeyNames.size()) {
                    bytes.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(valueBytes.length).array());
                }
                bytes.writeBytes(valueBytes);
            }
        }
        return HexFormat.of().formatHex(Digests.md5(bytes.toByteArray()));
    }

    /** The hash space is cut in equal ranges of floor((2^128 - 1) / ranges), the last one taking the rest. */
    static String rangeStart(int range, int ranges) {
        return hexOf(step(ranges).multiply(BigInteger.valueOf(range)));
    }

    static String rangeEnd(int range, int ranges) {
        if (range == ranges - 1) {
            return hexOf(MAX_HASH);
        }
        return hexOf(step(ranges).multiply(BigInteger.valueOf(range + 1L)).subtract(BigInteger.ONE));
    }

    static int rangeOf(String hash, int ranges) {
        return Math.min(new BigInteger(hash, 16).divide(step(ranges)).intValue(), ranges - 1);
    }

    private static BigInteger step(int ranges) {
        return MAX_HASH.divide(BigInteger.valueOf(ranges));
    }

    private static String hexOf(BigInteger hash) {
        String digits = hash.toString(16);
        return "0".repeat(HEX_LENGTH - digits.length()) + digits;
    }

    static byte[] of(JsonNode item, List<String> keyNames) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(SALT);
        for (String name : keyNames) {
            JsonNode value = item.get(name);
            if (value != null) {
                bytes.writeBytes(bytesOf(value));
            }
        }
        return Digests.md5(bytes.toByteArray());
    }

    static byte[] bytesOf(JsonNode value) {
        if (value.has("S")) {
            return JsonNodes.asText(value.get("S")).getBytes(StandardCharsets.UTF_8);
        }
        if (value.has("B")) {
            String text = JsonNodes.asText(value.get("B"));
            try {
                return Base64.getDecoder().decode(text);
            } catch (IllegalArgumentException ignored) {
                // Earlier versions stored B keys that are not base64.
                return text.getBytes(StandardCharsets.UTF_8);
            }
        }
        if (value.has("N")) {
            String text = JsonNodes.asText(value.get("N"));
            try {
                return numberBytes(new BigDecimal(text));
            } catch (NumberFormatException ignored) {
                // A stored item can hold an N that is not a number: an import takes one beside another type.
                return text.getBytes(StandardCharsets.UTF_8);
            }
        }
        return new byte[0];
    }

    // A number is hashed in the layout of an Oracle NUMBER: an exponent byte, then two decimal digits
    // per byte. A negative number inverts both and ends with 102 when it has fewer than 20 digit bytes.
    static byte[] numberBytes(BigDecimal number) {
        if (number.signum() == 0) {
            return new byte[] {(byte) 0x80};
        }
        boolean negative = number.signum() < 0;
        BigDecimal magnitude = number.abs().stripTrailingZeros();
        String digits = magnitude.unscaledValue().toString();
        int digitsBeforePoint = digits.length() - magnitude.scale();
        if (Math.floorMod(digitsBeforePoint, 2) != 0) {
            digits = "0" + digits;
            digitsBeforePoint++;
        }
        if (digits.length() % 2 != 0) {
            digits = digits + "0";
        }
        int pairs = digits.length() / 2;
        boolean terminated = negative && pairs < TERMINATED_BELOW_PAIRS;
        byte[] bytes = new byte[1 + pairs + (terminated ? 1 : 0)];
        int exponent = digitsBeforePoint / 2 - 64;
        bytes[0] = (byte) (negative ? ~exponent : exponent);
        for (int i = 0; i < pairs; i++) {
            int pair = Integer.parseInt(digits, 2 * i, 2 * i + 2, 10);
            bytes[1 + i] = (byte) (negative ? 101 - pair : pair + 1);
        }
        if (terminated) {
            bytes[bytes.length - 1] = 102;
        }
        return bytes;
    }
}
