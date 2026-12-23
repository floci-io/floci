package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;

import java.util.ArrayList;
import java.util.List;

/**
 * A table whose changes a run replicates: what the source's changes are read as and where they land on the target.
 *
 * @param plan       the table as the full load plans it
 * @param keyColumns the source's primary key columns, in key order, each as a place in {@code plan.read().columns()}
 * @param targetKey  the target columns the key columns become, in the same order
 */
record ChangeTable(RedshiftTargetPlan plan, List<Integer> keyColumns, List<String> targetKey) {

    /**
     * The table's change plan, or {@code null} when its changes cannot be replicated: the source table has no primary
     * key to find a row by, or a rule removed a key column from the target.
     *
     * @param source the table as the source catalog reads it, before any rule
     */
    static ChangeTable of(SourceTable source, RedshiftTargetPlan plan) {
        List<SourceColumn> key = source.primaryKey();
        if (key.isEmpty()) {
            return null;
        }
        List<SourceColumn> read = plan.read().columns();
        List<Integer> places = new ArrayList<>(key.size());
        List<String> targetNames = new ArrayList<>(key.size());
        for (SourceColumn column : key) {
            int place = -1;
            for (int i = 0; i < read.size(); i++) {
                if (read.get(i).name().equals(column.name())) {
                    place = i;
                }
            }
            String targetName = null;
            for (TargetColumn target : plan.target().columns()) {
                if (column.name().equals(target.sourceName())) {
                    targetName = target.name();
                }
            }
            if (place < 0 || targetName == null) {
                return null;
            }
            places.add(place);
            targetNames.add(targetName);
        }
        return new ChangeTable(plan, List.copyOf(places), List.copyOf(targetNames));
    }

    TableName name() {
        return plan.read().name();
    }

    List<SourceColumn> readColumns() {
        return plan.read().columns();
    }

    /** The target columns the CSV of a row loads into, in the order of {@link #readColumns()}. */
    List<String> targetColumns() {
        return plan.target().columns().stream()
                .filter(column -> column.sourceName() != null)
                .map(TargetColumn::name)
                .toList();
    }
}
