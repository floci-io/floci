package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Maps a JDBC value onto the Redshift Data API {@code Field} union: exactly one
 * of {@code stringValue}, {@code longValue}, {@code doubleValue},
 * {@code booleanValue}, {@code blobValue}, or {@code isNull}.
 */
final class RedshiftDataFieldMapper {

    private static final Logger LOG = Logger.getLogger(RedshiftDataFieldMapper.class);

    private RedshiftDataFieldMapper() {
    }

    static ObjectNode toField(ObjectMapper om, Object value, int sqlType, boolean wasNull) {
        ObjectNode field = om.createObjectNode();
        if (wasNull || value == null) {
            field.put("isNull", true);
            return field;
        }
        switch (sqlType) {
            case Types.BIT, Types.BOOLEAN -> field.put("booleanValue", toBoolean(value));
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT ->
                    field.put("longValue", coerceNumber(value).longValue());
            case Types.REAL, Types.FLOAT, Types.DOUBLE ->
                    field.put("doubleValue", coerceNumber(value).doubleValue());
            case Types.NUMERIC, Types.DECIMAL -> field.put("stringValue", toPlainString(value));
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> field.put("blobValue", toBytes(value));
            default -> field.put("stringValue", value.toString());
        }
        return field;
    }

    static List<ArrayNode> rows(ObjectMapper om, ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int columns = meta.getColumnCount();
        boolean[] isSuper = new boolean[columns + 1];
        for (int i = 1; i <= columns; i++) {
            isSuper[i] = "jsonb".equals(meta.getColumnTypeName(i));
        }
        List<ArrayNode> materialised = new ArrayList<>();
        while (rs.next()) {
            ArrayNode row = om.createArrayNode();
            for (int i = 1; i <= columns; i++) {
                Object value = rs.getObject(i);
                ObjectNode field = toField(om, value, meta.getColumnType(i), rs.wasNull());
                if (isSuper[i] && field.has("stringValue")) {
                    field.put("stringValue", compactSuperText(JsonNodes.asText(field.get("stringValue"))));
                }
                row.add(field);
            }
            materialised.add(row);
        }
        return materialised;
    }

    /**
     * The text Redshift returns for a {@code SUPER} value, which reaches the driver as the {@code jsonb} text of a
     * domain over {@code jsonb}: the same document without the spacing {@code jsonb} prints, as {@code JSON_SERIALIZE}
     * writes it. Only space outside a string literal is separator, so dropping it leaves numbers and text as they are.
     */
    static String compactSuperText(String jsonbText) {
        StringBuilder compact = new StringBuilder(jsonbText.length());
        boolean inString = false;
        for (int i = 0; i < jsonbText.length(); i++) {
            char c = jsonbText.charAt(i);
            if (inString && c == '\\' && i + 1 < jsonbText.length()) {
                compact.append(c).append(jsonbText.charAt(++i));
                continue;
            }
            if (c == '"') {
                inString = !inString;
            }
            if (inString || c != ' ') {
                compact.append(c);
            }
        }
        return compact.toString();
    }

    static long serializedSize(List<ArrayNode> rows) {
        long total = 0;
        for (ArrayNode row : rows) {
            for (Iterator<JsonNode> it = row.values().iterator(); it.hasNext(); ) {
                JsonNode field = it.next();
                if (field.has("stringValue")) {
                    total += JsonNodes.asText(field.get("stringValue")).getBytes(StandardCharsets.UTF_8).length;
                } else if (field.has("blobValue")) {
                    total += JsonNodes.asText(field.get("blobValue")).length();
                } else if (field.has("longValue")) {
                    total += Long.toString(JsonNodes.asLong(field.get("longValue"), 0L)).length();
                } else if (field.has("doubleValue")) {
                    total += Double.toString(JsonNodes.asDouble(field.get("doubleValue"), 0.0)).length();
                } else if (field.has("booleanValue")) {
                    total += Boolean.toString(JsonNodes.asBoolean(field.get("booleanValue"), false)).length();
                }
            }
        }
        return total;
    }

    private static boolean toBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.longValue() != 0;
        }
        return Boolean.parseBoolean(value.toString());
    }

    private static Number coerceNumber(Object value) {
        if (value instanceof Number n) {
            return n;
        }
        return new BigDecimal(value.toString());
    }

    private static String toPlainString(Object value) {
        if (value instanceof BigDecimal d) {
            return d.toPlainString();
        }
        return value.toString();
    }

    private static byte[] toBytes(Object value) {
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        if (value instanceof Blob blob) {
            try {
                return blob.getBytes(1, Math.toIntExact(blob.length()));
            } catch (SQLException e) {
                LOG.warnv("Could not read blob value for a Redshift Data API field, returning empty bytes: {0}",
                        e.getMessage());
                return new byte[0];
            }
        }
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }
}
