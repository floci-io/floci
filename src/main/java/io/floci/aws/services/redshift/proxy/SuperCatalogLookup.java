package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.SuperColumnResolver;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.TableRef;
import io.floci.aws.services.redshift.spectrum.BackendSql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Looks up {@code pg_catalog.super} columns for tables referenced in a SQL statement so
 * {@link RedshiftSuperSqlRewriter} can distinguish {@code col.field} from {@code table.column}.
 */
final class SuperCatalogLookup {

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
        Map<TableRef, Set<String>> columns = new HashMap<>();
        for (List<String> row : rows) {
            if (row.size() < 3 || row.get(1) == null || row.get(2) == null) {
                continue;
            }
            String schema = row.get(0) == null || row.get(0).isEmpty() ? null : row.get(0);
            TableRef ref = new TableRef(schema, row.get(1));
            columns.computeIfAbsent(ref, ignored -> new HashSet<>())
                    .add(row.get(2).toLowerCase(Locale.ROOT));
        }
        return (schema, table) -> {
            TableRef key = new TableRef(schema, table);
            return columns.getOrDefault(key, Set.of());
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
                unqualified.add("'" + escape(ref.table()) + "'");
                unqualifiedCount++;
            } else if ("pg_temp".equalsIgnoreCase(ref.schema())) {
                pgTemp.add("'" + escape(ref.table()) + "'");
                pgTempCount++;
            } else {
                qualified.add("('" + escape(ref.schema()) + "', '" + escape(ref.table()) + "')");
                qualifiedCount++;
            }
        }
        if (unqualifiedCount == 0 && qualifiedCount == 0 && pgTempCount == 0) {
            return null;
        }
        List<String> parts = new ArrayList<>(3);
        if (unqualifiedCount > 0) {
            parts.add("SELECT '', v.relname, a.attname "
                    + "FROM (SELECT DISTINCT ON (c.relname) c.oid, c.relname "
                    + "FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE c.relname IN (" + unqualified + ") "
                    + "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                    + "AND n.nspname = ANY(pg_catalog.current_schemas(true)) "
                    + "ORDER BY c.relname, array_position(pg_catalog.current_schemas(true), n.nspname)) v "
                    + "JOIN pg_catalog.pg_attribute a ON a.attrelid = v.oid "
                    + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
                    + "JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace "
                    + "LEFT JOIN pg_catalog.pg_type bt ON bt.oid = t.typbasetype "
                    + "LEFT JOIN pg_catalog.pg_namespace btn ON btn.oid = bt.typnamespace "
                    + "WHERE a.attnum > 0 AND NOT a.attisdropped "
                    + "AND ((tn.nspname = 'pg_catalog' AND t.typname = 'super') "
                    + "OR (btn.nspname = 'pg_catalog' AND bt.typname = 'super'))");
        }
        if (qualifiedCount > 0) {
            parts.add("SELECT n.nspname, c.relname, a.attname "
                    + "FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
                    + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
                    + "JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace "
                    + "LEFT JOIN pg_catalog.pg_type bt ON bt.oid = t.typbasetype "
                    + "LEFT JOIN pg_catalog.pg_namespace btn ON btn.oid = bt.typnamespace "
                    + "WHERE (n.nspname, c.relname) IN (" + qualified + ") "
                    + "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                    + "AND a.attnum > 0 AND NOT a.attisdropped "
                    + "AND ((tn.nspname = 'pg_catalog' AND t.typname = 'super') "
                    + "OR (btn.nspname = 'pg_catalog' AND bt.typname = 'super'))");
        }
        if (pgTempCount > 0) {
            parts.add("SELECT 'pg_temp', c.relname, a.attname "
                    + "FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid "
                    + "JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
                    + "JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace "
                    + "LEFT JOIN pg_catalog.pg_type bt ON bt.oid = t.typbasetype "
                    + "LEFT JOIN pg_catalog.pg_namespace btn ON btn.oid = bt.typnamespace "
                    + "WHERE n.nspname LIKE 'pg_temp_%' "
                    + "AND n.nspname = ANY(pg_catalog.current_schemas(true)) "
                    + "AND c.relname IN (" + pgTemp + ") "
                    + "AND c.relkind IN ('r', 'p', 'v', 'm', 'f') "
                    + "AND a.attnum > 0 AND NOT a.attisdropped "
                    + "AND ((tn.nspname = 'pg_catalog' AND t.typname = 'super') "
                    + "OR (btn.nspname = 'pg_catalog' AND bt.typname = 'super'))");
        }
        return String.join(" UNION ALL ", parts);
    }

    private static String escape(String identifier) {
        return identifier.replace("'", "''");
    }
}
