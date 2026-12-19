package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/** A selected source table or view, with its columns in their declared order. */
public record SourceTable(TableName name, boolean view, int loadOrder, List<SourceColumn> columns) {

    /** Highest {@code load-order} first, then by schema and table name. */
    static final Comparator<SourceTable> LOAD_ORDER = Comparator.comparingInt(SourceTable::loadOrder).reversed()
            .thenComparing(table -> table.name().schema())
            .thenComparing(table -> table.name().table());

    /**
     * The tables and views {@code mappings} select from a source's catalog {@code rows}, highest {@code load-order}
     * first. Rows {@code loadable} rejects are left out before grouping, and each kept row becomes a column through
     * {@code toColumn}, in the order the rows come.
     */
    static <R extends SourceCatalogRow> List<SourceTable> selected(List<R> rows, TableMappings mappings,
                                                                   Predicate<R> loadable,
                                                                   Function<R, SourceColumn> toColumn) {
        Map<TableName, List<R>> byTable = new LinkedHashMap<>();
        for (R row : rows) {
            if (loadable.test(row)) {
                byTable.computeIfAbsent(new TableName(row.schema(), row.table()), name -> new ArrayList<>())
                        .add(row);
            }
        }
        List<SourceTable> tables = new ArrayList<>();
        for (Map.Entry<TableName, List<R>> entry : byTable.entrySet()) {
            TableName name = entry.getKey();
            boolean view = entry.getValue().get(0).view();
            if (mappings.selects(name.schema(), name.table(), view)) {
                List<SourceColumn> columns = entry.getValue().stream().map(toColumn).toList();
                tables.add(new SourceTable(name, view, mappings.loadOrder(name.schema(), name.table(), view),
                        columns));
            }
        }
        tables.sort(LOAD_ORDER);
        return tables;
    }

    /** The primary key's columns in key order; empty when the table has none. */
    public List<SourceColumn> primaryKey() {
        return columns.stream()
                .filter(column -> column.primaryKeyPosition() > 0)
                .sorted(Comparator.comparingInt(SourceColumn::primaryKeyPosition))
                .toList();
    }
}
