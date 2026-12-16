package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import org.postgresql.PGConnection;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads what a full load needs from a PostgreSQL source: the tables and views the task's table mappings select, with
 * their columns in order, and their rows as CSV through {@code COPY ... TO STDOUT}.
 *
 * <p>A partition is loaded through its partitioned table, so partitions are not listed themselves. Values are read
 * as text the way DMS writes them for a Redshift target: a {@code BYTEA} in hex, a {@code TIMESTAMP WITH TIME ZONE}
 * or {@code TIME WITH TIME ZONE} normalized to UTC, {@code MONEY} as a plain number, a boolean as {@code true} or
 * {@code false}, and an infinite timestamp as the bound the DMS User Guide gives. Dates are written in ISO form
 * whatever the source's default {@code DateStyle}.
 */
public final class PostgresSourceCatalog {

    static final String CATALOG_SQL = "SELECT n.nspname, c.relname, c.relkind, a.attname, "
            + "a.attnotnull OR t.typnotnull, bt.typname, bt.typtype, bt.typcategory, "
            + "CASE WHEN t.typtype = 'd' THEN t.typtypmod ELSE a.atttypmod END AS typmod, "
            // indkey is an int2vector, whose subscripts start at 0, so the position is counted rather than read
            // off the subscript, and INCLUDE columns past indnkeyatts are not part of the key.
            + "COALESCE((SELECT k.n FROM unnest(pk.indkey::int2[]) WITH ORDINALITY AS k(att, n) "
            + "WHERE k.att = a.attnum AND k.n <= pk.indnkeyatts), 0) AS pk_position "
            + "FROM pg_catalog.pg_class c "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped "
            + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
            + "JOIN pg_catalog.pg_type bt ON bt.oid = CASE WHEN t.typtype = 'd' THEN t.typbasetype ELSE t.oid END "
            + "LEFT JOIN pg_catalog.pg_index pk ON pk.indrelid = c.oid AND pk.indisprimary "
            + "WHERE c.relkind IN ('r', 'p', 'v') AND NOT c.relispartition "
            + "AND n.nspname <> 'information_schema' AND n.nspname NOT LIKE 'pg\\_%' "
            + "ORDER BY n.nspname, c.relname, a.attnum";

    static final String POSITIVE_INFINITY = "9999-12-31 23:59:59";
    static final String NEGATIVE_INFINITY = "4713-01-01 00:00:00 BC";
    /** Set on the session before a copy, so dates and timestamps are written as {@code YYYY-MM-DD}. */
    static final String ISO_DATE_STYLE = "SET DateStyle TO 'ISO, YMD'";

    /**
     * A source column.
     *
     * @param sourceType         the base type's {@code typname}, which decides how the value is read
     * @param primaryKeyPosition the column's 1-based place in the primary key, or 0 when it is not part of it
     */
    public record SourceColumn(String name, String sourceType, DmsDataType type, boolean nullable,
                               int primaryKeyPosition) {
    }

    /** A selected table or view, with its columns in their declared order. */
    public record SourceTable(TableName name, boolean view, int loadOrder, List<SourceColumn> columns) {

        /** The primary key's columns in key order; empty when the table has none. */
        public List<SourceColumn> primaryKey() {
            return columns.stream()
                    .filter(column -> column.primaryKeyPosition() > 0)
                    .sorted(Comparator.comparingInt(SourceColumn::primaryKeyPosition))
                    .toList();
        }
    }

    /** One row of {@link #CATALOG_SQL}: a column of a table or view. */
    record CatalogRow(String schema, String table, char relationKind, String column, boolean notNull,
                      String typeName, char typeType, char typeCategory, int typmod, int primaryKeyPosition) {
    }

    private PostgresSourceCatalog() {
    }

    /** The tables and views {@code mappings} select, highest {@code load-order} first. */
    public static List<SourceTable> readTables(Connection connection, TableMappings mappings,
                                               PostgresSourceTypes.Options options) throws SQLException {
        List<CatalogRow> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(CATALOG_SQL);
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                rows.add(new CatalogRow(result.getString(1), result.getString(2), firstChar(result.getString(3)),
                        result.getString(4), result.getBoolean(5), result.getString(6),
                        firstChar(result.getString(7)), firstChar(result.getString(8)), result.getInt(9),
                        result.getInt(10)));
            }
        }
        return selectedTables(rows, mappings, options);
    }

    /**
     * Writes the rows of {@code table} to {@code out} as CSV, one line a row, a {@code NULL} as an unquoted empty
     * field and an empty string as {@code ""}.
     *
     * @return the number of rows written
     */
    public static long copyRows(Connection connection, SourceTable table, OutputStream out)
            throws SQLException, IOException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(ISO_DATE_STYLE);
        }
        return connection.unwrap(PGConnection.class).getCopyAPI().copyOut(copySql(table), out);
    }

    static List<SourceTable> selectedTables(List<CatalogRow> rows, TableMappings mappings,
                                            PostgresSourceTypes.Options options) {
        Map<TableName, List<CatalogRow>> byTable = new LinkedHashMap<>();
        for (CatalogRow row : rows) {
            byTable.computeIfAbsent(new TableName(row.schema(), row.table()), name -> new ArrayList<>()).add(row);
        }
        List<SourceTable> tables = new ArrayList<>();
        for (Map.Entry<TableName, List<CatalogRow>> entry : byTable.entrySet()) {
            TableName name = entry.getKey();
            boolean view = entry.getValue().get(0).relationKind() == 'v';
            if (!mappings.selects(name.schema(), name.table(), view)) {
                continue;
            }
            List<SourceColumn> columns = entry.getValue().stream()
                    .map(row -> new SourceColumn(row.column(), row.typeName(),
                            PostgresSourceTypes.toDms(row.typeName(), row.typeType(), row.typeCategory(),
                                    row.typmod(), options),
                            !row.notNull(), row.primaryKeyPosition()))
                    .toList();
            tables.add(new SourceTable(name, view, mappings.loadOrder(name.schema(), name.table(), view), columns));
        }
        tables.sort(Comparator.comparingInt(SourceTable::loadOrder).reversed()
                .thenComparing(table -> table.name().schema())
                .thenComparing(table -> table.name().table()));
        return tables;
    }

    static String copySql(SourceTable table) {
        StringBuilder sql = new StringBuilder("COPY (SELECT ");
        for (int i = 0; i < table.columns().size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(selectExpression(table.columns().get(i)));
        }
        sql.append(" FROM ").append(PostgresWire.quoteIdentifier(table.name().schema())).append('.')
                .append(PostgresWire.quoteIdentifier(table.name().table()))
                .append(") TO STDOUT WITH (FORMAT csv)");
        return sql.toString();
    }

    private static String selectExpression(SourceColumn column) {
        String name = PostgresWire.quoteIdentifier(column.name());
        return switch (column.sourceType()) {
            case "bool" -> name + "::text";
            case "bytea" -> "encode(" + name + ", 'hex')";
            case "money" -> name + "::numeric";
            case "timetz" -> "(" + name + " AT TIME ZONE 'UTC')::time::text";
            case "timestamp" -> finiteTimestamp(name, name + "::text");
            case "timestamptz" -> finiteTimestamp(name, "(" + name + " AT TIME ZONE 'UTC')::text");
            default -> name;
        };
    }

    private static String finiteTimestamp(String name, String finite) {
        return "CASE WHEN " + name + " = 'infinity' THEN '" + POSITIVE_INFINITY + "' WHEN " + name
                + " = '-infinity' THEN '" + NEGATIVE_INFINITY + "' ELSE " + finite + " END";
    }

    private static char firstChar(String value) {
        return value == null || value.isEmpty() ? ' ' : value.charAt(0);
    }
}
