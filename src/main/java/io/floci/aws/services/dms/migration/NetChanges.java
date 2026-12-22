package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.rds.integration.PgOutputMessages.Delete;
import io.floci.aws.services.rds.integration.PgOutputMessages.Insert;
import io.floci.aws.services.rds.integration.PgOutputMessages.Message;
import io.floci.aws.services.rds.integration.PgOutputMessages.Relation;
import io.floci.aws.services.rds.integration.PgOutputMessages.Truncate;
import io.floci.aws.services.rds.integration.PgOutputMessages.Tuple;
import io.floci.aws.services.rds.integration.PgOutputMessages.Update;
import io.floci.aws.services.rds.integration.PgOutputMessages.Value;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a run of source transactions leaves on the tables it replicates: for each row key, the row it ends with or the
 * fact that it is gone, in the order the keys first changed, plus how many inserts, updates and deletes made it up.
 * Applying only the net change gives the target the same rows as applying every change in order.
 */
final class NetChanges {

    /** The net change of one table. Keys and rows hold the text pgoutput gives, in the order of the read columns. */
    static final class Table {

        final ChangeTable table;
        /** The table was truncated: the target's rows go before the changes below apply. */
        boolean truncated;
        final Map<List<String>, List<Value>> upserts = new LinkedHashMap<>();
        final Set<List<String>> deletes = new LinkedHashSet<>();
        long inserts;
        long updates;
        long deleted;

        Table(ChangeTable table) {
            this.table = table;
        }

        boolean isEmpty() {
            return !truncated && upserts.isEmpty() && deletes.isEmpty();
        }

        private void upsert(List<String> key, List<Value> row) {
            deletes.remove(key);
            List<Value> earlier = upserts.get(key);
            if (earlier != null) {
                for (int i = 0; i < row.size(); i++) {
                    if (row.get(i).kind() == Value.Kind.UNCHANGED) {
                        row.set(i, earlier.get(i));
                    }
                }
            }
            upserts.put(key, row);
        }

        private void delete(List<String> key) {
            upserts.remove(key);
            deletes.add(key);
        }
    }

    private final Map<TableName, ChangeTable> tables;
    private final Map<Integer, Relation> relations = new HashMap<>();
    private final Map<TableName, Table> changes = new LinkedHashMap<>();

    NetChanges(Map<TableName, ChangeTable> tables) {
        this.tables = tables;
    }

    /** Takes in one message of a transaction. A message of a table the run does not replicate changes nothing. */
    void add(Message message) {
        switch (message) {
            case Relation relation -> relations.put(relation.relationId(), relation);
            case Insert insert -> {
                Table table = table(insert.relationId());
                if (table != null) {
                    List<Value> row = row(table, insert.relationId(), insert.row());
                    table.inserts++;
                    table.upsert(key(table, row), row);
                }
            }
            case Update update -> update(update);
            case Delete delete -> {
                Table table = table(delete.relationId());
                if (table != null) {
                    List<Value> old = row(table, delete.relationId(), delete.oldRow());
                    table.deleted++;
                    table.delete(key(table, old));
                }
            }
            case Truncate truncate -> {
                for (int relationId : truncate.relationIds()) {
                    Table table = table(relationId);
                    if (table != null) {
                        table.truncated = true;
                        table.upserts.clear();
                        table.deletes.clear();
                    }
                }
            }
            default -> {
            }
        }
    }

    /** The tables that changed, in the order they first did. */
    List<Table> tables() {
        return changes.values().stream().filter(table -> !table.isEmpty()).toList();
    }

    private void update(Update update) {
        Table table = table(update.relationId());
        if (table == null) {
            return;
        }
        List<Value> row = row(table, update.relationId(), update.row());
        table.updates++;
        if (update.oldRow() != null) {
            List<Value> old = row(table, update.relationId(), update.oldRow());
            for (int i = 0; i < row.size(); i++) {
                if (row.get(i).kind() == Value.Kind.UNCHANGED && old.get(i).kind() == Value.Kind.TEXT) {
                    row.set(i, old.get(i));
                }
            }
            List<String> oldKey = key(table, old);
            if (!oldKey.equals(key(table, row))) {
                table.delete(oldKey);
            }
        }
        table.upsert(key(table, row), row);
    }

    private Table table(int relationId) {
        Relation relation = relations.get(relationId);
        if (relation == null) {
            throw new IllegalStateException("The source sent a change of relation " + relationId
                    + " before describing it.");
        }
        TableName name = new TableName(relation.schema(), relation.table());
        ChangeTable table = tables.get(name);
        return table == null ? null : changes.computeIfAbsent(name, ignored -> new Table(table));
    }

    /** The values of {@code tuple} in the order of the table's read columns; a column the tuple lacks is NULL. */
    private List<Value> row(Table table, int relationId, Tuple tuple) {
        Relation relation = relations.get(relationId);
        Map<String, Integer> places = new HashMap<>();
        for (int i = 0; i < relation.columns().size(); i++) {
            places.put(relation.columns().get(i), i);
        }
        List<SourceColumn> columns = table.table.readColumns();
        List<Value> row = new ArrayList<>(columns.size());
        for (SourceColumn column : columns) {
            Integer place = places.get(column.name());
            row.add(place == null || place >= tuple.values().size() ? Value.NULL : tuple.values().get(place));
        }
        return row;
    }

    private static List<String> key(Table table, List<Value> row) {
        List<String> key = new ArrayList<>(table.table.keyColumns().size());
        for (int place : table.table.keyColumns()) {
            Value value = row.get(place);
            if (value.kind() != Value.Kind.TEXT) {
                throw new IllegalStateException("A change of " + table.table.name().schema() + "."
                        + table.table.name().table() + " does not carry the value of its key column "
                        + table.table.readColumns().get(place).name() + ".");
            }
            key.add(value.text());
        }
        return key;
    }
}
