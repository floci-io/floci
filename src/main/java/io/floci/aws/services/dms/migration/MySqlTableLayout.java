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
 * {@code UNSIGNED} flags from {@code COLUMN_TYPE}.
 */
record MySqlTableLayout(Map<Integer, String> columnNamesByIndex,
                        Map<String, List<String>> enumOrSetMembers,
                        Map<String, Boolean> unsignedColumns,
                        Map<String, Charset> columnCharsets) {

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

        MySqlTableLayout build() {
            return new MySqlTableLayout(
                    Map.copyOf(columnNamesByIndex),
                    Map.copyOf(enumOrSetMembers),
                    Map.copyOf(unsignedColumns),
                    Map.copyOf(columnCharsets));
        }
    }
}
