package io.floci.aws.services.rdsdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SqlParameterParser;
import io.floci.aws.core.common.SqlParameterParser.ParsedSql;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Translates AWS RDS Data API {@code SqlParameter} bindings into JDBC
 * {@link PreparedStatement} bindings.
 *
 * <p>The Data API uses named placeholders ({@code :name}); JDBC uses positional
 * {@code ?}. {@link #parse(String)} rewrites the SQL to positional form while
 * recording the placeholder order, and {@link #bind} binds each value variant.
 * The rewrite is shared across MySQL, MariaDB, and PostgreSQL. PostgreSQL
 * escape strings and pgjdbc's {@code ??} escape for literal question-mark
 * operators are handled separately from MySQL and MariaDB quoting rules.
 */
final class RdsDataSqlParameters {

    private RdsDataSqlParameters() {
    }

    /**
     * Rewrites {@code :name} placeholders to positional {@code ?} without
     * treating backslash as an escape in ordinary string literals (the PostgreSQL
     * default with {@code standard_conforming_strings} on). {@code E'...'}
     * escape strings still use backslash escapes.
     */
    static ParsedSql parse(String sql) {
        return parse(sql, false);
    }

    /**
     * Rewrites {@code :name} placeholders to positional {@code ?}, skipping over
     * string literals, quoted/backtick identifiers, line and block comments,
     * PostgreSQL {@code ::} casts, and PostgreSQL dollar-quoted strings so a
     * colon inside any of those is left untouched. PostgreSQL question-mark
     * operators are escaped for pgjdbc without changing generated bindings.
     */
    static ParsedSql parse(String sql, boolean backslashEscapes) {
        SqlParameterParser.Options statementOptions = new SqlParameterParser.Options(
                true, backslashEscapes, !backslashEscapes, true, backslashEscapes, !backslashEscapes, false);
        if (SqlParameterParser.isMultiStatement(sql, statementOptions)) {
            throw new AwsException("ValidationException", "Multistatements aren't supported.", 400);
        }
        return SqlParameterParser.parse(sql, backslashEscapes
                ? SqlParameterParser.Options.RDS_MYSQL
                : SqlParameterParser.Options.RDS_POSTGRESQL);
    }

    /**
     * Binds each positional placeholder from {@code order} using the matching
     * {@code SqlParameter} node in {@code parametersByName}.
     *
     * @throws AwsException if a placeholder has no matching parameter value
     */
    static void bind(PreparedStatement statement, List<String> order, Map<String, JsonNode> parametersByName)
            throws SQLException {
        for (int position = 0; position < order.size(); position++) {
            String name = order.get(position);
            JsonNode parameter = parametersByName.get(name);
            if (parameter == null) {
                throw new AwsException("BadRequestException",
                        "SQL statement references parameter :" + name
                                + " but no matching value was supplied.", 400);
            }
            bindValue(statement, position + 1, name, parameter);
        }
    }

    private static void bindValue(PreparedStatement statement, int index, String name, JsonNode parameter)
            throws SQLException {
        JsonNode value = parameter.get("value");
        if (value == null || value.isNull() || JsonNodes.asBoolean(value.path("isNull"), false)) {
            statement.setNull(index, Types.NULL);
            return;
        }
        String typeHint = text(parameter, "typeHint");

        if (value.has("booleanValue")) {
            statement.setBoolean(index, JsonNodes.asBoolean(value.get("booleanValue"), false));
        } else if (value.has("longValue")) {
            statement.setLong(index, JsonNodes.asLong(value.get("longValue"), 0L));
        } else if (value.has("doubleValue")) {
            statement.setDouble(index, JsonNodes.asDouble(value.get("doubleValue"), 0.0));
        } else if (value.has("blobValue")) {
            statement.setBytes(index, blobBytes(name, value.get("blobValue")));
        } else if (value.has("arrayValue")) {
            throw new AwsException("BadRequestException",
                    "arrayValue is not supported for parameter :" + name
                            + " by this local RDS Data API implementation.", 400);
        } else if (value.has("stringValue")) {
            bindString(statement, index, name, JsonNodes.asText(value.get("stringValue")), typeHint);
        } else {
            throw new AwsException("BadRequestException",
                    "Parameter :" + name + " has no supported value field.", 400);
        }
    }

    private static void bindString(PreparedStatement statement, int index, String name, String value, String typeHint)
            throws SQLException {
        String hint = typeHint == null ? "" : typeHint.toUpperCase(Locale.ROOT);
        try {
            switch (hint) {
                case "DECIMAL" -> statement.setBigDecimal(index, new BigDecimal(value));
                case "TIMESTAMP" -> statement.setTimestamp(index, Timestamp.valueOf(value));
                case "DATE" -> statement.setDate(index, Date.valueOf(value));
                case "TIME" -> statement.setTime(index, Time.valueOf(withoutFractionalSeconds(value)));
                case "UUID" -> statement.setObject(index, UUID.fromString(value));
                case "JSON" -> statement.setObject(index, value, Types.OTHER);
                default -> statement.setString(index, value);
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("BadRequestException",
                    "Parameter :" + name + " value \"" + value + "\" is not a valid "
                            + hint + " for the supplied typeHint.", 400);
        }
    }

    /**
     * The AWS RDS Data API documents {@code TIME} as {@code HH:MM:SS[.FFF]} with
     * optional fractional seconds, but {@link Time#valueOf(String)} only accepts
     * {@code HH:mm:ss} and throws on a fractional part. Drop any fractional
     * seconds so a documented-valid value is not falsely rejected.
     */
    private static String withoutFractionalSeconds(String value) {
        int dot = value.indexOf('.');
        return dot < 0 ? value : value.substring(0, dot);
    }

    private static byte[] blobBytes(String name, JsonNode blob) {
        try {
            return blob.binaryValue();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException",
                    "Parameter :" + name + " blobValue is not valid base64: " + e.getMessage(), 400);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
