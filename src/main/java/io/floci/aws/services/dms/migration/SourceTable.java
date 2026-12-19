package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;

import java.util.Comparator;
import java.util.List;

/** A selected source table or view, with its columns in their declared order. */
public record SourceTable(TableName name, boolean view, int loadOrder, List<SourceColumn> columns) {

    /** Highest {@code load-order} first, then by schema and table name. */
    static final Comparator<SourceTable> LOAD_ORDER = Comparator.comparingInt(SourceTable::loadOrder).reversed()
            .thenComparing(table -> table.name().schema())
            .thenComparing(table -> table.name().table());

    /** The primary key's columns in key order; empty when the table has none. */
    public List<SourceColumn> primaryKey() {
        return columns.stream()
                .filter(column -> column.primaryKeyPosition() > 0)
                .sorted(Comparator.comparingInt(SourceColumn::primaryKeyPosition))
                .toList();
    }
}
