package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftDataFieldMapperTest {

    private final ObjectMapper om = JacksonConfig.jsonMapper();

    @Test
    void mapsEachJdbcTypeToTheRightFieldVariant() {
        assertEquals(7L, RedshiftDataFieldMapper.toField(om, 7, Types.INTEGER, false).get("longValue").asLong());
        assertEquals(7L, RedshiftDataFieldMapper.toField(om, 7L, Types.BIGINT, false).get("longValue").asLong());
        assertEquals(1.5, RedshiftDataFieldMapper.toField(om, 1.5d, Types.DOUBLE, false).get("doubleValue").asDouble());
        assertTrue(RedshiftDataFieldMapper.toField(om, true, Types.BOOLEAN, false).get("booleanValue").asBoolean());
        assertEquals("12.34",
                RedshiftDataFieldMapper.toField(om, new BigDecimal("12.34"), Types.NUMERIC, false)
                        .get("stringValue").asString());
        assertEquals("hello",
                RedshiftDataFieldMapper.toField(om, "hello", Types.VARCHAR, false).get("stringValue").asString());
        assertTrue(RedshiftDataFieldMapper.toField(om, null, Types.VARCHAR, true).get("isNull").asBoolean());

        ObjectNode blob = RedshiftDataFieldMapper.toField(om, new byte[] {1, 2, 3}, Types.VARBINARY, false);
        assertTrue(blob.has("blobValue"));
    }

    @Test
    void compactsSuperTextTheWayRedshiftWritesIt() {
        assertEquals("[10001,10002,\"abc\"]",
                RedshiftDataFieldMapper.compactSuperText("[10001, 10002, \"abc\"]"));
        assertEquals("{\"a\":[1,2],\"b\":{\"c\":null}}",
                RedshiftDataFieldMapper.compactSuperText("{\"a\": [1, 2], \"b\": {\"c\": null}}"));
        assertEquals("\"a b\\\" c\"", RedshiftDataFieldMapper.compactSuperText("\"a b\\\" c\""));
        assertEquals("1.000", RedshiftDataFieldMapper.compactSuperText("1.000"));
        assertEquals("null", RedshiftDataFieldMapper.compactSuperText("null"));
    }

    @Test
    void serializedSizeIsMonotonic() {
        ArrayNode oneRow = om.createArrayNode();
        oneRow.add(om.createObjectNode().put("stringValue", "abc"));
        long small = RedshiftDataFieldMapper.serializedSize(List.of(oneRow));

        ArrayNode bigRow = om.createArrayNode();
        bigRow.add(om.createObjectNode().put("stringValue", "abcdefghij"));
        long big = RedshiftDataFieldMapper.serializedSize(List.of(oneRow, bigRow));

        assertTrue(big > small);
        assertEquals("abc".getBytes(StandardCharsets.UTF_8).length, small);
    }
}
