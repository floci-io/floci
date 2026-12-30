package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.SuperColumnResolver;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.TableRef;
import io.floci.aws.services.redshift.spectrum.BackendSql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Looks up {@code pg_catalog.super} and column metadata for tables referenced in a SQL statement so
 * {@link RedshiftSuperSqlRewriter} can distinguish {@code col.field} from {@code table.column} and
 * track column positions across renames.
 */
final class SuperCatalogLookup {

    private static final String SUPER_TYPE_EXPR =
            "((tn.nspname = 'pg_catalog' AND t.typname = 'super') "
                    + "OR (btn.nspname = 'pg_catalog' AND bt.typname = 'super'))";

    private static final String TYPE_JOINS =
            "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
                    + "JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace "
                    + "LEFT JOIN pg_catalog.pg_type bt ON bt.oid = t.typbasetype "
                    + "LEFT JOIN pg_catalog.pg_namespace btn ON btn.oid = bt.typnamespace ";

    private SuperCatalogLookup() {
    }

    static SuperColumnResolver resolve(Set<TableRef> tables, BackendSql backend) {
        if (tables == null || tables.isEmpty() || backend == null) {
            return SuperColumnResolver.EMPTY;
        }
        String sql = buildLookupSql(tables);
        if (sql == null) {
            return SuperColumnResolver.EMPTY;
        }
        List<List<String>> rows = backend.queryRows(sql);
        if (rows.isEmpty()) {
            return SuperColumnResolver.EMPTY;
        }
        Map<TableRef, Set<String>> superColumns = new HashMap<>();
        Map<TableRef, List<String>> allColumns = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 4 || row.get(1) == null || row.get(2) == null) {
                continue;
            }
            String schema = row.get(0) == null || row.get(0).isEmpty() ? null : row.get(0);
            TableRef ref = new TableRef(schema, row.get(1));
            String colName = row.get(2);
            allColumns.computeIfAbsent(ref, ignored -> new ArrayList<>()).add(colName);
            if ("t".equalsIgnoreCase(row.get(3)) || "true".equalsIgnoreCase(row.get(3))) {
                superColumns.computeIfAbsent(ref, ignored -> new HashSet<>()).add(colName);
            }
        }
        return new SuperColumnResolver() {
            @Override
            public Set<String> superColumns(String schema, String table) {
                Set<String> cols = superColumns.get(new TableRef(schema, table));
                return cols == null ? Set.of() : Collections.unmodifiableSet(cols);
            }

            @Override
            public List<String> allColumns(String schema, String table) {
                List<String> cols = allColumns.get(new TableRef(schema, table));
                return cols == null ? List.of() : Collections.unmodifiableList(cols);
            }
        };
    }

    static String buildLookupSql(Set<TableRef> tables) {
        StringJoiner unqualified = new StringJoiner(", ");
        StringJoiner qualified = new StringJoiner(", ");
        StringJoiner pgTemp = new StringJoiner(", ");
        int unqualifiedCount = 0;
        int qualifiedCount = 0;
        int pgTempCount = 0;
        for (TableRef ref : tables) {
            if (ref.schema() == null) {
                unqualified.add(sqlLiteral(ref.table()));
                unqualifiedCount++;
            } else if ("pg_temp".equalsIgnoreCase(ref.schema())) {
                pgTemp.add(sqlLiteral(ref.table()));
                pgTempCount++;
            } else {
                qualified.add("(" + sqlLiteral(ref.schema()) + ", " + sqlLiteral(ref.table()) + ")");
                qualifiedCount++;
            }
        }
        if (unqualifiedCount == 0 && qualifiedCount == 0 && pgTempCount == 0) {
            return null;
        }
        List<String> parts = new ArrayList<>(3);
        if (unqualifiedCount > 0) {
            parts.add("SELECT '', v.relname, a.attname, " + SUPER_TYPE_EXPR + ", a.attnum "
                    + "FROM (SELECT DISTINCT ON (c.relname) c.oid, c.relname "
                    + "FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE c.relname IN (" + unqualified + ") "
                    + "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                    + "AND n.nspname = ANY(pg_catalog.current_schemas(true)) "
                    + "ORDER BY c.relname, array_position(pg_catalog.current_schemas(true), n.nspname)) v "
                    + "JOIN pg_catalog.pg_attribute a ON a.attrelid = v.oid "
                    + TYPE_JOINS
                    + "WHERE a.attnum > 0 AND NOT a.attisdropped");
        }
        if (qualifiedCount > 0) {
            parts.add("SELECT n.nspname, c.relname, a.attname, " + SUPER_TYPE_EXPR + ", a.attnum "
                    + "FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
                    + TYPE_JOINS
                    + "WHERE (n.nspname, c.relname) IN (" + qualified + ") "
                    + "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                    + "AND a.attnum > 0 AND NOT a.attisdropped");
        }
        if (pgTempCount > 0) {
            parts.add("SELECT 'pg_temp', c.relname, a.attname, " + SUPER_TYPE_EXPR + ", a.attnum "
                    + "FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
                    + TYPE_JOINS
                    + "WHERE n.nspname LIKE 'pg_temp_%' "
                    + "AND n.nspname = ANY(pg_catalog.current_schemas(true)) "
                    + "AND c.relname IN (" + pgTemp + ") "
                    + "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                    + "AND a.attnum > 0 AND NOT a.attisdropped");
        }
        return "SELECT s.nspname, s.relname, s.attname, s.is_super FROM ("
                + String.join(" UNION ALL ", parts)
                + ") AS s(nspname, relname, attname, is_super, attnum) "
                + "ORDER BY s.nspname, s.relname, s.attnum";
    }

    /** Formats a SQL string literal safely under both {@code standard_conforming_strings} modes. */
    static String sqlLiteral(String value) {
        String escaped = value.replace("'", "''");
        if (value.indexOf('\\') >= 0) {
            return "E'" + escaped.replace("\\", "\\\\") + "'";
        }
        return "'" + escaped + "'";
    }
}
