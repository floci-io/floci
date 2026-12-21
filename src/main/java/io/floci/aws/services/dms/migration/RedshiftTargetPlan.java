package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What one source table becomes on a Redshift target once the task's transformation rules and
 * {@code TargetMetadata.TargetSchema} have been applied.
 *
 * @param read   the source table as the load reads it: only the columns that reach the target, in source order, under
 *               their source names. The staged CSV has exactly these columns, so {@code COPY} lists them by position.
 * @param target the table as Redshift receives it: its names, its column types and the columns a rule adds
 */
record RedshiftTargetPlan(SourceTable read, TargetTable target) {

    /**
     * Plans every selected table and refuses what DMS refuses.
     *
     * @param targetSchema {@code TargetMetadata.TargetSchema}, which replaces the schema of every target table, or
     *                     {@code null} to keep the source's, as a schema rule changes it
     * @throws IllegalArgumentException when two source tables share a target table, or a rule cannot be applied
     */
    static List<RedshiftTargetPlan> of(List<SourceTable> selected, TableTransformations transformations,
                                       String targetSchema) {
        List<RedshiftTargetPlan> plans = new ArrayList<>(selected.size());
        for (SourceTable table : selected) {
            plans.add(plan(table, transformations, targetSchema));
        }
        TableTransformations.requireDistinctTargets(plans.stream().map(RedshiftTargetPlan::target).toList());
        return plans;
    }

    private static RedshiftTargetPlan plan(SourceTable table, TableTransformations transformations,
                                           String targetSchema) {
        List<TargetColumn> sourceColumns = table.columns().stream()
                .map(column -> TargetColumn.of(column.name(), column.type(), column.nullable(),
                        column.primaryKeyPosition()))
                .toList();
        TargetTable transformed = transformations.apply(table.name().schema(), table.name().table(), sourceColumns);
        for (TargetColumn column : transformed.columns()) {
            if (column.expression() != null) {
                throw new IllegalArgumentException("Table " + table.name().schema() + "." + table.name().table()
                        + " gets the column " + column.name() + " from an add-column expression, which Floci does"
                        + " not evaluate.");
            }
        }

        Set<String> kept = new HashSet<>();
        for (TargetColumn column : transformed.columns()) {
            if (column.sourceName() != null) {
                kept.add(column.sourceName());
            }
        }
        List<SourceColumn> readColumns = table.columns().stream()
                .filter(column -> kept.contains(column.name()))
                .toList();
        if (readColumns.isEmpty()) {
            throw new IllegalArgumentException("Transformation rules leave no column of table "
                    + table.name().schema() + "." + table.name().table() + " to load.");
        }
        boolean keyIntact = table.columns().stream()
                .filter(column -> column.primaryKeyPosition() > 0)
                .allMatch(column -> kept.contains(column.name()));

        List<TargetColumn> columns = new ArrayList<>(transformed.columns().size());
        for (TargetColumn column : transformed.columns()) {
            columns.add(keyIntact ? column : new TargetColumn(column.sourceName(), column.name(), column.type(),
                    column.nullable(), 0, column.expression()));
        }
        String schema = targetSchema != null ? targetSchema : transformed.schema();
        return new RedshiftTargetPlan(
                new SourceTable(table.name(), table.view(), table.loadOrder(), readColumns),
                new TargetTable(schema, transformed.table(), List.copyOf(columns)));
    }
}
