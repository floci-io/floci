package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Base64;
import java.util.Random;

/** Key values for tests that compare an order or a range with what the values themselves say. */
final class DynamoDbKeyValueFixture {

    private static final int[] CHARACTERS = {0, '#', '$', '0', 'a', 0xE9, 0xFFEE, 0x1F600};
    private static final byte[] BYTES = {0, 1, 127, -128, -1};

    private DynamoDbKeyValueFixture() {
    }

    static ObjectNode value(String type, String value) {
        return JsonNodeFactory.instance.objectNode().put(type, value);
    }

    /**
     * A short value from a small alphabet, so that equal values and prefixes of each other are common, or sometimes
     * a number of any size. A number has the text DynamoDB returns.
     */
    static JsonNode randomValue(String type, Random random) {
        int length = 1 + random.nextInt(3);
        return value(type, switch (type) {
            case "S" -> random.ints(length, 0, CHARACTERS.length).map(i -> CHARACTERS[i])
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
            case "N" -> {
                BigDecimal number = BigDecimal.valueOf(random.nextInt(60) - 30, random.nextInt(2));
                if (random.nextInt(4) == 0) {
                    number = new BigDecimal(new BigInteger(random.nextInt(115), random))
                            .scaleByPowerOfTen(random.nextInt(210) - 125).multiply(BigDecimal.valueOf(number.signum()));
                }
                yield number.stripTrailingZeros().toPlainString();
            }
            default -> {
                byte[] bytes = new byte[length];
                for (int i = 0; i < length; i++) {
                    bytes[i] = BYTES[random.nextInt(BYTES.length)];
                }
                yield Base64.getEncoder().encodeToString(bytes);
            }
        });
    }
}
