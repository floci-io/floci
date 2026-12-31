package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.dataformat.cbor.CBORWriteFeature;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every Floci mapper keeps Jackson 2's behaviour, which Jackson 3 changed by default. */
class JacksonConfigTest {

    // Past Jackson 3's default of 500, within Jackson 2's 1000.
    private static final int DEPTH = 900;

    private static List<ObjectMapper> mappers() {
        return List.of(JacksonConfig.jsonMapper(), JacksonConfig.isoDateMapper(),
                JacksonConfig.largePayloadMapperBuilder().build(), JacksonConfig.cborMapper(),
                JacksonConfig.yamlMapper());
    }

    @Test
    void everyMapperReadsAndWritesJackson2NestingDepth() {
        for (ObjectMapper mapper : mappers()) {
            JsonNode nested = nested();
            byte[] written = assertDoesNotThrow(() -> mapper.writeValueAsBytes(nested), mapper.getClass().getName());
            JsonNode read = assertDoesNotThrow(() -> mapper.readTree(written), mapper.getClass().getName());
            assertEquals(nested, read);
        }
    }

    @Test
    void stringsAreLimitedAsJackson2LimitedThemOutsideTheLargePayloadMapper() {
        String large = "\"" + "a".repeat(StreamReadConstraints.DEFAULT_MAX_STRING_LEN / 5 + 1) + "\"";
        assertThrows(RuntimeException.class, () -> JacksonConfig.jsonMapper().readTree(large));
        assertEquals(large.length() - 2,
                JacksonConfig.largePayloadMapperBuilder().build().readTree(large).asString().length());
    }

    @Test
    void theLargePayloadMapperHasNoStringLimitOfItsOwn() {
        assertEquals(Integer.MAX_VALUE, JacksonConfig.largePayloadMapperBuilder().build().tokenStreamFactory()
                .streamReadConstraints().getMaxStringLength());
    }

    @Test
    void jsonIsWrittenAsJackson2WroteIt() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        // Declaration order, not alphabetical; enum names, not toString(); slashes unescaped; a surrogate pair
        // escaped in UTF-8 output; java.time as decimal epoch seconds; trailing zeroes of a decimal kept.
        assertEquals("{\"zeta\":\"a/b \\uD83D\\uDE00\",\"alpha\":\"ONE\",\"at\":1767225600.123000000,\"amount\":1.50}",
                new String(mapper.writeValueAsBytes(new Sample("a/b 😀", Level.ONE,
                        Instant.parse("2026-01-01T00:00:00.123Z"), new BigDecimal("1.50")))));
        assertEquals("{\"zeta\":null,\"alpha\":null,\"at\":\"2026-01-01T00:00:00.123Z\",\"amount\":null}",
                JacksonConfig.isoDateMapper().writeValueAsString(new Sample(null, null,
                        Instant.parse("2026-01-01T00:00:00.123Z"), null)));
    }

    @Test
    void accessorsAreNamedAsJackson2NamedThem() {
        // Jackson 3 keeps a name that starts with two capitals ("ETag"); Jackson 2 lower-cased them. The properties
        // follow the getters in the order the JVM lists them, which it does not fix, so the names are compared as a
        // tree rather than as text.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertEquals(mapper.readTree("{\"etag\":\"x\",\"vpcid\":\"v\"}"),
                mapper.readTree(mapper.writeValueAsString(new Tagged())));
        assertEquals("x", mapper.readValue("{\"etag\":\"x\"}", Tagged.class).getETag());
    }

    @Test
    void jsonIsReadAsJackson2ReadIt() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        // Trailing content after the first value is ignored, and a null primitive is its default.
        assertEquals(1, mapper.readTree("{\"a\":1} trailing").path("a").asInt());
        assertEquals(0, mapper.readValue("{\"value\":null}", Primitive.class).value);
        // Unknown properties fail, as on a plain Jackson 2 ObjectMapper.
        assertThrows(RuntimeException.class, () -> mapper.readValue("{\"other\":1}", Primitive.class));
        // A JsonNode decimal read with USE_BIG_DECIMAL_FOR_FLOATS loses its trailing zeroes.
        assertEquals(new BigDecimal("1.5"), mapper.readerFor(JsonNode.class)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .<JsonNode>readValue("1.50").decimalValue());
    }

    @Test
    void yamlPlainScalarsAreReadByYaml11AsJackson2ReadThem() {
        ObjectMapper yaml = JacksonConfig.yamlMapper();
        JsonNode node = yaml.readTree(String.join("\n", "empty:", "tilde: ~", "yes: yes", "on: On", "no: NO",
                "hex: 0x10", "octal: 010", "underscored: 1_000", "fraction: .5", "quoted: 'yes'", "date: 2026-01-01"));
        assertTrue(node.get("empty").isNull());
        assertTrue(node.get("tilde").isNull());
        assertEquals(true, node.get("yes").booleanValue());
        assertEquals(true, node.get("on").booleanValue());
        assertEquals(false, node.get("no").booleanValue());
        assertEquals(16, node.get("hex").intValue());
        assertEquals(8, node.get("octal").intValue());
        assertEquals(1000, node.get("underscored").intValue());
        assertEquals(0.5, node.get("fraction").doubleValue());
        assertEquals("yes", node.get("quoted").stringValue());
        assertEquals("2026-01-01", node.get("date").stringValue());
    }

    @Test
    void cborIsWrittenAsJackson2WroteIt() {
        // An object is written with an indefinite length; Jackson 2's encoding of a negative BigInteger.
        byte[] bytes = JacksonConfig.cborMapper().writeValueAsBytes(new Primitive());
        assertEquals((byte) 0xBF, bytes[0]);
        assertEquals((byte) 0xFF, bytes[bytes.length - 1]);
        assertFalse(JacksonConfig.cborMapper().tokenStreamFactory().isEnabled(
                CBORWriteFeature.ENCODE_USING_STANDARD_NEGATIVE_BIGINT_ENCODING));
    }

    @Test
    void viewsAndVoidPropertiesFollowJackson2() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertTrue(mapper.isEnabled(MapperFeature.DEFAULT_VIEW_INCLUSION));
        assertFalse(mapper.isEnabled(MapperFeature.ALLOW_VOID_VALUED_PROPERTIES));
    }

    private static JsonNode nested() {
        ArrayNode root = JsonNodeFactory.instance.arrayNode();
        ArrayNode current = root;
        for (int i = 1; i < DEPTH; i++) {
            current = current.addArray();
        }
        current.add("leaf");
        return root;
    }

    enum Level {
        ONE;

        @Override
        public String toString() {
            return "one";
        }
    }

    record Sample(String zeta, Level alpha, Instant at, BigDecimal amount) {
    }

    static class Tagged {
        private String eTag = "x";
        private String vpcId = "v";

        public String getETag() {
            return eTag;
        }

        public void setETag(String eTag) {
            this.eTag = eTag;
        }

        public String getVPCId() {
            return vpcId;
        }

        public void setVPCId(String vpcId) {
            this.vpcId = vpcId;
        }
    }

    static class Primitive {
        public int value;
    }
}
