package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbKeyHashTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void hexOfOnePartitionKeyAttributeHasNoLength() {
        assertEquals("f6558e516275dee248591cc7cee85dae", DynamoDbKeyHash.hex(item("{\"pk\":{\"S\":\"a\"}}"), List.of("pk")));
    }

    @Test
    void hexOfSeveralPartitionKeyAttributesPrefixesEachWithItsLength() {
        JsonNode item = item("{\"g\":{\"S\":\"x\"},\"h\":{\"N\":\"1\"}}");

        assertEquals("b29fd7f34197d0329b55b5356c69fc39", DynamoDbKeyHash.hex(item, List.of("g", "h")));
    }

    @Test
    void hexKeepsAnEmptyAttributeAsAZeroLength() {
        JsonNode item = item("{\"g\":{\"S\":\"x\"},\"h\":{\"S\":\"\"},\"i\":{\"S\":\"abc\"}}");

        assertEquals("edb6d8d3243ed6e071e45bbb818c77e0", DynamoDbKeyHash.hex(item, List.of("g", "h", "i")));
    }

    @Test
    void rangesCoverTheHashSpaceInEqualParts() {
        assertEquals("00000000000000000000000000000000", DynamoDbKeyHash.rangeStart(0, 1));
        assertEquals("ffffffffffffffffffffffffffffffff", DynamoDbKeyHash.rangeEnd(0, 1));
        assertEquals("7fffffffffffffffffffffffffffffff", DynamoDbKeyHash.rangeStart(1, 2));
        assertEquals("7ffffffffffffffffffffffffffffffe", DynamoDbKeyHash.rangeEnd(0, 2));
        assertEquals("3fffffffffffffffffffffffffffffff", DynamoDbKeyHash.rangeStart(1, 4));
        assertEquals("bffffffffffffffffffffffffffffffc", DynamoDbKeyHash.rangeEnd(2, 4));
        assertEquals("ffffffffffffffffffffffffffffffff", DynamoDbKeyHash.rangeEnd(3, 4));
        assertEquals("49249249249249249249249249249248", DynamoDbKeyHash.rangeStart(2, 7));
        assertEquals("6db6db6db6db6db6db6db6db6db6db6b", DynamoDbKeyHash.rangeEnd(2, 7));
        assertEquals("db6db6db6db6db6db6db6db6db6db6d8", DynamoDbKeyHash.rangeStart(6, 7));
    }

    @Test
    void rangeOfFindsTheRangeHoldingAHash() {
        assertEquals(0, DynamoDbKeyHash.rangeOf("00000000000000000000000000000000", 7));
        assertEquals(0, DynamoDbKeyHash.rangeOf("3ffffffffffffffffffffffffffffffe", 4));
        assertEquals(1, DynamoDbKeyHash.rangeOf("3fffffffffffffffffffffffffffffff", 4));
        assertEquals(2, DynamoDbKeyHash.rangeOf("6db6db6db6db6db6db6db6db6db6db6b", 7));
        assertEquals(3, DynamoDbKeyHash.rangeOf("6db6db6db6db6db6db6db6db6db6db6c", 7));
        assertEquals(3, DynamoDbKeyHash.rangeOf("ffffffffffffffffffffffffffffffff", 4));
        assertEquals(0, DynamoDbKeyHash.rangeOf("ffffffffffffffffffffffffffffffff", 1));
    }

    private static JsonNode item(String json) {
        return MAPPER.readTree(json);
    }
}
