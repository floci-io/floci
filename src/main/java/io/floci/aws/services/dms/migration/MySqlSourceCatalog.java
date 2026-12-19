package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads what a full load needs from a MySQL or MariaDB source: the tables and views the task's table mappings select,
 * with their columns in order, and their rows as CSV. A MySQL database is a DMS schema.
 *
 * <p>Invisible columns are left out, as DMS leaves them out. Rows are streamed from the server one at a time and
 * written as text the way the PostgreSQL source writes them: binary strings and spatial values in hex, a
 * {@code BIT(1)} as {@code true} or {@code false}, a {@code TIMESTAMP} in UTC and a {@code DATETIME} as stored. A
 * zero date such as {@code 0000-00-00}, which Redshift cannot hold, is written as {@code NULL}, as the guide says DMS
 * records it.
 */
public final class MySqlSourceCatalog {

    static final String CATALOG_SQL = "SELECT c.TABLE_SCHEMA, c.TABLE_NAME, t.TABLE_TYPE, c.COLUMN_NAME, "
            + "c.IS_NULLABLE, c.DATA_TYPE, c.COLUMN_TYPE, c.CHARACTER_MAXIMUM_LENGTH, c.NUMERIC_PRECISION, "
            + "c.NUMERIC_SCALE, c.DATETIME_PRECISION, c.EXTRA, COALESCE(k.ORDINAL_POSITION, 0) "
            + "FROM information_schema.COLUMNS c "
            + "JOIN information_schema.TABLES t ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME "
            + "LEFT JOIN information_schema.KEY_COLUMN_USAGE k ON k.TABLE_SCHEMA = c.TABLE_SCHEMA "
            + "AND k.TABLE_NAME = c.TABLE_NAME AND k.COLUMN_NAME = c.COLUMN_NAME AND k.CONSTRAINT_NAME = 'PRIMARY' "
            + "WHERE c.TABLE_SCHEMA NOT IN ('information_schema', 'mysql', 'performance_schema', 'sys') "
            + "ORDER BY c.TABLE_SCHEMA, c.TABLE_NAME, c.ORDINAL_POSITION";

    /**
     * The types whose zero dates are written as {@code NULL}, so their columns accept {@code NULL} on the target even
     * when declared {@code NOT NULL}: a permissive {@code sql_mode} lets such a column hold a zero date.
     */
    private static final Set<String> ZERO_DATE_TYPES = Set.of("date", "datetime", "timestamp");

    /** Set on the session before a read, so a {@code TIMESTAMP} is written in UTC. */
    static final String UTC_TIME_ZONE = "SET time_zone = '+00:00'";

    /** One row of {@link #CATALOG_SQL}: a column of a table or view. */
    record CatalogRow(String schema, String table, String tableType, String column, boolean nullable,
                      String dataType, String columnType, long length, long precision, long scale,
                      long datetimePrecision, String extra, int primaryKeyPosition) {
    }

    private MySqlSourceCatalog() {
    }

    /** The tables and views {@code mappings} select, highest {@code load-order} first. */
    public static List<SourceTable> readTables(Connection connection, TableMappings mappings) throws SQLException {
        List<CatalogRow> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(CATALOG_SQL);
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                rows.add(new CatalogRow(result.getString(1), result.getString(2), result.getString(3),
                        result.getString(4), "YES".equalsIgnoreCase(result.getString(5)), result.getString(6),
                        result.getString(7), result.getLong(8), result.getLong(9), result.getLong(10),
                        result.getLong(11), result.getString(12), result.getInt(13)));
            }
        }
        return selectedTables(rows, mappings);
    }

    /**
     * Writes the rows of {@code table} to {@code out} as CSV, one line a row, a {@code NULL} as an unquoted empty
     * field and an empty string as {@code ""}. A LOB longer than the Redshift column {@code lobMaxSizeKb} sizes is
     * cut to fit, as DMS truncates a LOB in limited LOB mode.
     *
     * @return the number of rows written
     */
    public static long copyRows(Connection connection, SourceTable table, int lobMaxSizeKb, OutputStream out)
            throws SQLException, IOException {
        int[] limits = table.columns().stream()
                .mapToInt(column -> RedshiftTargetTypes.lobLimit(column.type(), lobMaxSizeKb))
                .toArray();
        try (Statement statement = connection.createStatement()) {
            statement.execute(UTC_TIME_ZONE);
        }
        Writer writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        long rows = 0;
        try (Statement statement = connection.createStatement(ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY)) {
            // Connector/J streams a result row by row only for this fetch size; any other buffers it whole.
            statement.setFetchSize(Integer.MIN_VALUE);
            try (ResultSet result = statement.executeQuery(selectSql(table))) {
                int columns = table.columns().size();
                while (result.next()) {
                    for (int i = 1; i <= columns; i++) {
                        if (i > 1) {
                            writer.write(',');
                        }
                        writeField(writer, truncate(result.getString(i), table.columns().get(i - 1), limits[i - 1]));
                    }
                    writer.write('\n');
                    rows++;
                }
            }
        }
        writer.flush();
        return rows;
    }

    static List<SourceTable> selectedTables(List<CatalogRow> rows, TableMappings mappings) {
        Map<TableName, List<CatalogRow>> byTable = new LinkedHashMap<>();
        for (CatalogRow row : rows) {
            if (relationKind(row.tableType()) == null || isInvisible(row.extra())) {
                continue;
            }
            byTable.computeIfAbsent(new TableName(row.schema(), row.table()), name -> new ArrayList<>()).add(row);
        }
        List<SourceTable> tables = new ArrayList<>();
        for (Map.Entry<TableName, List<CatalogRow>> entry : byTable.entrySet()) {
            TableName name = entry.getKey();
            boolean view = relationKind(entry.getValue().get(0).tableType());
            if (!mappings.selects(name.schema(), name.table(), view)) {
                continue;
            }
            List<SourceColumn> columns = entry.getValue().stream()
                    .map(row -> new SourceColumn(row.column(), row.dataType().toLowerCase(Locale.ROOT),
                            MySqlSourceTypes.toDms(row.dataType(), row.columnType(), row.length(), row.precision(),
                                    row.scale(), row.datetimePrecision()),
                            row.nullable() || ZERO_DATE_TYPES.contains(row.dataType().toLowerCase(Locale.ROOT)),
                            row.primaryKeyPosition()))
                    .toList();
            tables.add(new SourceTable(name, view, mappings.loadOrder(name.schema(), name.table(), view), columns));
        }
        tables.sort(SourceTable.LOAD_ORDER);
        return tables;
    }

    static String selectSql(SourceTable table) {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < table.columns().size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(selectExpression(table.columns().get(i)));
        }
        sql.append(" FROM ").append(quoteIdentifier(table.name().schema())).append('.')
                .append(quoteIdentifier(table.name().table()));
        return sql.toString();
    }

    static String quoteIdentifier(String name) {
        return "`" + name.replace("`", "``") + "`";
    }

    /**
     * The expression a column is read with, so that the server writes each value as text rather than the driver
     * converting it, as Connector/J does for temporal values in the JVM's time zone.
     */
    private static String selectExpression(SourceColumn column) {
        String name = quoteIdentifier(column.name());
        if (MySqlSourceTypes.isBinary(column.sourceType())) {
            return "LOWER(HEX(" + name + "))";
        }
        return switch (column.sourceType()) {
            case "bit" -> column.type().name() == Name.BOOLEAN
                    ? "CASE " + name + " WHEN 1 THEN 'true' WHEN 0 THEN 'false' END"
                    : "LOWER(LPAD(HEX(" + name + "), " + column.type().length() * 2 + ", '0'))";
            case "date", "datetime", "timestamp" -> "IF(YEAR(" + name + ") = 0 OR MONTH(" + name
                    + ") = 0 OR DAYOFMONTH(" + name + ") = 0, NULL, CAST(" + name + " AS CHAR))";
            case "time", "year", "decimal", "numeric", "float", "double", "real" -> "CAST(" + name + " AS CHAR)";
            default -> name;
        };
    }

    /**
     * {@code value} cut to {@code limit}: hex characters for a {@code BLOB}, UTF-8 bytes for text, ending on a whole
     * character. A {@code limit} of 0 leaves the value whole.
     */
    static String truncate(String value, SourceColumn column, int limit) {
        if (value == null || limit <= 0 || value.length() <= limit / 4) {
            return value;
        }
        if (column.type().name() == Name.BLOB) {
            return value.length() <= limit ? value : value.substring(0, limit);
        }
        int bytes = 0;
        int end = 0;
        while (end < value.length()) {
            int codePoint = value.codePointAt(end);
            int width = codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
            if (bytes + width > limit) {
                return value.substring(0, end);
            }
            bytes += width;
            end += Character.charCount(codePoint);
        }
        return value;
    }

    private static void writeField(Writer writer, String value) throws IOException {
        if (value == null) {
            return;
        }
        if (!value.isEmpty() && value.indexOf(',') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0
                && value.indexOf('\r') < 0) {
            writer.write(value);
            return;
        }
        writer.write('"');
        writer.write(value.replace("\"", "\"\""));
        writer.write('"');
    }

    /** {@code false} for a table, {@code true} for a view, {@code null} for an object DMS does not load. */
    private static Boolean relationKind(String tableType) {
        return switch (tableType == null ? "" : tableType) {
            case "BASE TABLE", "SYSTEM VERSIONED" -> Boolean.FALSE;
            case "VIEW" -> Boolean.TRUE;
            default -> null;
        };
    }

    private static boolean isInvisible(String extra) {
        return extra != null && extra.toUpperCase(Locale.ROOT).contains("INVISIBLE");
    }
}
