package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Physical column metadata of a MySQL or MariaDB table needed to decode its binary log {@code ROWS_EVENT} records.
 * Unlike {@link MySqlSourceCatalog}, this keeps every column including {@code INVISIBLE} ones so that binlog row
 * indices match the server's {@code ORDINAL_POSITION}, and records {@code ENUM}/{@code SET} member names and
 * {@code UNSIGNED} flags from {@code COLUMN_TYPE}. Its column count, data types and names are checked against each
 * {@code TABLE_MAP} event, so a row is never decoded with the layout of a table that has changed since.
 *
 * @param dataTypesByIndex the {@code DATA_TYPE} of each column; a column without one matches any binlog type
 */
record MySqlTableLayout(Map<Integer, String> columnNamesByIndex,
                        Map<String, List<String>> enumOrSetMembers,
                        Map<String, Boolean> unsignedColumns,
                        Map<String, Charset> columnCharsets,
                        Map<Integer, String> dataTypesByIndex) {

    MySqlTableLayout(Map<Integer, String> columnNamesByIndex, Map<String, List<String>> enumOrSetMembers,
                     Map<String, Boolean> unsignedColumns, Map<String, Charset> columnCharsets) {
        this(columnNamesByIndex, enumOrSetMembers, unsignedColumns, columnCharsets, Map.of());
    }

    private static final String LAYOUT_SQL = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, ORDINAL_POSITION, "
            + "DATA_TYPE, COLUMN_TYPE, CHARACTER_SET_NAME FROM information_schema.COLUMNS "
            + "WHERE TABLE_SCHEMA NOT IN ('information_schema', 'mysql', 'performance_schema', 'sys') "
            + "ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION";

    /** Reads layouts for every table in {@code tables}. */
    static Map<TableName, MySqlTableLayout> readTableLayouts(Connection connection, Set<TableName> tables)
            throws SQLException {
        if (tables.isEmpty()) {
            return Map.of();
        }
        Map<TableName, Builder> builders = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(LAYOUT_SQL);
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                TableName name = new TableName(result.getString(1), result.getString(2));
                if (!tables.contains(name)) {
                    continue;
                }
                String columnName = result.getString(3);
                int index = result.getInt(4) - 1;
                String dataType = result.getString(5).toLowerCase(Locale.ROOT);
                String columnType = result.getString(6);
                String charsetName = result.getString(7);
                Builder builder = builders.computeIfAbsent(name, ignored -> new Builder());
                builder.columnNamesByIndex.put(index, columnName);
                builder.dataTypesByIndex.put(index, dataType);
                if (columnType != null && columnType.toLowerCase(Locale.ROOT).contains("unsigned")) {
                    builder.unsignedColumns.put(columnName, Boolean.TRUE);
                }
                if ("enum".equals(dataType) || "set".equals(dataType)) {
                    builder.enumOrSetMembers.put(columnName, parseMembers(columnType));
                }
                if (charsetName != null && !charsetName.isBlank()) {
                    builder.columnCharsets.put(columnName, mysqlCharset(charsetName));
                }
            }
        }
        Map<TableName, MySqlTableLayout> layouts = new LinkedHashMap<>();
        for (Map.Entry<TableName, Builder> entry : builders.entrySet()) {
            layouts.put(entry.getKey(), entry.getValue().build());
        }
        return layouts;
    }

    boolean hasColumn(String columnName) {
        return columnNamesByIndex.containsValue(columnName);
    }

    /** The {@code DATA_TYPE} of {@code columnName}, or {@code null} when this layout does not know it. */
    String dataTypeOf(String columnName) {
        for (Map.Entry<Integer, String> column : columnNamesByIndex.entrySet()) {
            if (column.getValue().equals(columnName)) {
                return dataTypesByIndex.get(column.getKey());
            }
        }
        return null;
    }

    /**
     * Whether a {@code TABLE_MAP} event with column {@code binlogTypes}, {@code ENUM} and {@code SET} as such, and {@code binlogNames} unless the source
     * logs none, describes this layout. Names compare without case, as MySQL compares column names.
     */
    boolean matches(int[] binlogTypes, List<String> binlogNames) {
        if (binlogTypes.length != columnNamesByIndex.size()) {
            return false;
        }
        if (!binlogNames.isEmpty() && binlogNames.size() != binlogTypes.length) {
            return false;
        }
        for (int i = 0; i < binlogTypes.length; i++) {
            String name = columnNamesByIndex.get(i);
            if (name == null) {
                return false;
            }
            if (!binlogNames.isEmpty() && !name.equalsIgnoreCase(binlogNames.get(i))) {
                return false;
            }
            String dataType = dataTypesByIndex.get(i);
            if (dataType != null && !binlogTypeMatches(dataType, binlogTypes[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a column of {@code DATA_TYPE} {@code dataType} is logged with binlog column type {@code binlogType}.
     * A type this does not know, such as MariaDB's {@code inet6}, matches any.
     */
    static boolean binlogTypeMatches(String dataType, int binlogType) {
        return switch (dataType) {
            case "tinyint" -> binlogType == MySqlBinlogValues.TYPE_TINY;
            case "smallint" -> binlogType == MySqlBinlogValues.TYPE_SHORT;
            case "mediumint" -> binlogType == MySqlBinlogValues.TYPE_INT24;
            case "int", "integer" -> binlogType == MySqlBinlogValues.TYPE_LONG;
            case "bigint" -> binlogType == MySqlBinlogValues.TYPE_LONGLONG;
            case "float" -> binlogType == MySqlBinlogValues.TYPE_FLOAT;
            case "double", "real" -> binlogType == MySqlBinlogValues.TYPE_DOUBLE;
            case "decimal", "numeric" -> binlogType == MySqlBinlogValues.TYPE_NEWDECIMAL;
            case "bit" -> binlogType == MySqlBinlogValues.TYPE_BIT;
            case "year" -> binlogType == MySqlBinlogValues.TYPE_YEAR;
            case "date" -> binlogType == MySqlBinlogValues.TYPE_DATE;
            case "time" -> binlogType == MySqlBinlogValues.TYPE_TIME2 || binlogType == MySqlBinlogValues.TYPE_TIME;
            case "datetime" -> binlogType == MySqlBinlogValues.TYPE_DATETIME2
                    || binlogType == MySqlBinlogValues.TYPE_DATETIME;
            case "timestamp" -> binlogType == MySqlBinlogValues.TYPE_TIMESTAMP2
                    || binlogType == MySqlBinlogValues.TYPE_TIMESTAMP;
            case "char", "binary" -> binlogType == MySqlBinlogValues.TYPE_STRING;
            case "enum" -> binlogType == MySqlBinlogValues.TYPE_ENUM;
            case "set" -> binlogType == MySqlBinlogValues.TYPE_SET;
            case "varchar", "varbinary" -> binlogType == MySqlBinlogValues.TYPE_VARCHAR;
            case "tinytext", "text", "mediumtext", "longtext", "tinyblob", "blob", "mediumblob", "longblob" ->
                    binlogType == MySqlBinlogValues.TYPE_BLOB;
            case "json" -> binlogType == MySqlBinlogValues.TYPE_JSON || binlogType == MySqlBinlogValues.TYPE_BLOB;
            case "geometry", "point", "linestring", "polygon", "multipoint", "multilinestring", "multipolygon",
                 "geometrycollection", "geomcollection" -> binlogType == MySqlBinlogValues.TYPE_GEOMETRY;
            default -> true;
        };
    }

    boolean isUnsigned(String columnName) {
        return Boolean.TRUE.equals(unsignedColumns.get(columnName));
    }

    List<String> membersOf(String columnName) {
        return enumOrSetMembers.getOrDefault(columnName, List.of());
    }

    Charset charsetOf(String columnName) {
        return columnCharsets.getOrDefault(columnName, StandardCharsets.UTF_8);
    }

    /** Maps a MySQL {@code CHARACTER_SET_NAME} to its Java {@link Charset}, defaulting to UTF-8 when unknown. */
    static Charset mysqlCharset(String mysqlName) {
        if (mysqlName == null || mysqlName.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        String normalized = mysqlName.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "utf8", "utf8mb3", "utf8mb4" -> StandardCharsets.UTF_8;
            case "latin1", "cp1252" -> Charset.forName("windows-1252");
            case "ascii" -> StandardCharsets.US_ASCII;
            case "latin2" -> Charset.forName("ISO-8859-2");
            case "ucs2", "utf16" -> StandardCharsets.UTF_16BE;
            case "utf16le" -> StandardCharsets.UTF_16LE;
            case "utf32" -> Charset.forName("UTF-32BE");
            default -> Charset.isSupported(normalized) ? Charset.forName(normalized) : StandardCharsets.UTF_8;
        };
    }

    /**
     * Parses the single-quoted member list from a MySQL {@code COLUMN_TYPE} such as
     * {@code enum('small','it''s','big')} or {@code set('a','b')}.
     */
    static List<String> parseMembers(String columnType) {
        if (columnType == null) {
            return List.of();
        }
        int open = columnType.indexOf('(');
        int close = columnType.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return List.of();
        }
        String inside = columnType.substring(open + 1, close);
        List<String> members = new ArrayList<>();
        int i = 0;
        while (i < inside.length()) {
            while (i < inside.length() && (inside.charAt(i) == ',' || Character.isWhitespace(inside.charAt(i)))) {
                i++;
            }
            if (i >= inside.length() || inside.charAt(i) != '\'') {
                break;
            }
            i++;
            StringBuilder label = new StringBuilder();
            while (i < inside.length()) {
                char c = inside.charAt(i);
                if (c == '\\' && i + 1 < inside.length()) {
                    label.append(inside.charAt(i + 1));
                    i += 2;
                } else if (c == '\'') {
                    if (i + 1 < inside.length() && inside.charAt(i + 1) == '\'') {
                        label.append('\'');
                        i += 2;
                    } else {
                        i++;
                        break;
                    }
                } else {
                    label.append(c);
                    i++;
                }
            }
            members.add(label.toString());
        }
        return Collections.unmodifiableList(members);
    }

    private static final class Builder {
        final Map<Integer, String> columnNamesByIndex = new LinkedHashMap<>();
        final Map<String, List<String>> enumOrSetMembers = new LinkedHashMap<>();
        final Map<String, Boolean> unsignedColumns = new LinkedHashMap<>();
        final Map<String, Charset> columnCharsets = new LinkedHashMap<>();
        final Map<Integer, String> dataTypesByIndex = new LinkedHashMap<>();

        MySqlTableLayout build() {
            return new MySqlTableLayout(
                    Map.copyOf(columnNamesByIndex),
                    Map.copyOf(enumOrSetMembers),
                    Map.copyOf(unsignedColumns),
                    Map.copyOf(columnCharsets),
                    Map.copyOf(dataTypesByIndex));
        }
    }
}
