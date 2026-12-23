package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.rds.integration.PgOutputMessages;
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
import java.util.function.Function;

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
        /** For each upserted key, the key of the target row it replaces, where its unchanged values still are. */
        final Map<List<String>, List<String>> priorKeys = new HashMap<>();
        final Set<List<String>> deletes = new LinkedHashSet<>();
        long inserts;
        long updates;
        long deleted;

        Table(ChangeTable table) {
            this.table = table;
        }

        /** Nothing is left to apply to the target, though changes may still be counted. */
        boolean isEmpty() {
            return !truncated && upserts.isEmpty() && deletes.isEmpty();
        }

        private boolean counted() {
            return inserts + updates + deleted > 0;
        }

        /**
         * Makes {@code row} the row of {@code key}. It replaces the row of {@code priorKey}, which differs when an
         * update changed the key: a value the update left unchanged is taken from that row when this run changed it,
         * and is otherwise still on the target row the run started from.
         */
        private void upsert(List<String> key, List<String> priorKey, List<Value> row) {
            List<Value> earlier = upserts.get(priorKey);
            List<String> origin = priorKey;
            if (earlier != null) {
                for (int i = 0; i < row.size(); i++) {
                    if (row.get(i).kind() == Value.Kind.UNCHANGED) {
                        row.set(i, earlier.get(i));
                    }
                }
                origin = priorKeys.get(priorKey);
            }
            if (!priorKey.equals(key)) {
                delete(priorKey);
            }
            deletes.remove(key);
            upserts.put(key, row);
            priorKeys.put(key, origin);
        }

        private void delete(List<String> key) {
            upserts.remove(key);
            priorKeys.remove(key);
            deletes.add(key);
        }
    }

    private final Map<TableName, ChangeTable> tables;
    private final Map<Integer, Relation> relations = new HashMap<>();
    private final Map<TableName, Table> changes = new LinkedHashMap<>();
    private final Function<TableName, String> countedThrough;
    private String commitLsn;
    private boolean applied;

    NetChanges(Map<TableName, ChangeTable> tables) {
        this(tables, ignored -> null);
    }

    /**
     * @param countedThrough for each table, the end of the last transaction whose changes its statistics count, or
     *                       {@code null}; the changes of a transaction that ends there or before are not counted again
     */
    NetChanges(Map<TableName, ChangeTable> tables, Function<TableName, String> countedThrough) {
        this.tables = tables;
        this.countedThrough = countedThrough;
    }

    /**
     * Starts the messages of the transaction that ends at {@code commitLsn}.
     *
     * @param alreadyApplied the target holds the transaction's changes, so they are only counted
     */
    void transaction(String commitLsn, boolean alreadyApplied) {
        this.commitLsn = commitLsn;
        this.applied = alreadyApplied;
    }

    /** Takes in one message of a transaction. A message of a table the run does not replicate changes nothing. */
    void add(Message message) {
        switch (message) {
            case Relation relation -> relations.put(relation.relationId(), relation);
            case Insert insert -> {
                Table table = table(insert.relationId());
                if (table != null) {
                    if (counts(table)) {
                        table.inserts++;
                    }
                    if (!applied) {
                        List<Value> row = row(table, insert.relationId(), insert.row());
                        List<String> key = key(table, row);
                        table.upsert(key, key, row);
                    }
                }
            }
            case Update update -> update(update);
            case Delete delete -> {
                Table table = table(delete.relationId());
                if (table != null) {
                    if (counts(table)) {
                        table.deleted++;
                    }
                    if (!applied) {
                        table.delete(key(table, row(table, delete.relationId(), delete.oldRow())));
                    }
                }
            }
            case Truncate truncate -> {
                for (int relationId : truncate.relationIds()) {
                    Table table = table(relationId);
                    if (table != null && !applied) {
                        table.truncated = true;
                        table.upserts.clear();
                        table.priorKeys.clear();
                        table.deletes.clear();
                    }
                }
            }
            default -> {
            }
        }
    }

    /** The tables that changed or have changes to count, in the order they first did. */
    List<Table> tables() {
        return changes.values().stream().filter(table -> !table.isEmpty() || table.counted()).toList();
    }

    private boolean counts(Table table) {
        String through = countedThrough.apply(table.table.name());
        return commitLsn == null || through == null || PostgresChangeSource.isBefore(through, commitLsn);
    }

    private void update(Update update) {
        Table table = table(update.relationId());
        if (table == null) {
            return;
        }
        if (counts(table)) {
            table.updates++;
        }
        if (applied) {
            return;
        }
        Relation relation = relations.get(update.relationId());
        Map<String, Value> named = PgOutputMessages.named(relation, update.row());
        List<String> priorKey = null;
        if (update.oldRow() != null) {
            Map<String, Value> old = PgOutputMessages.named(relation, update.oldRow());
            PgOutputMessages.takeUnchangedFromOldRow(named, old);
            priorKey = key(table, readColumns(table, old));
        }
        List<Value> row = readColumns(table, named);
        List<String> key = key(table, row);
        table.upsert(key, priorKey != null ? priorKey : key, row);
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
        return readColumns(table, PgOutputMessages.named(relations.get(relationId), tuple));
    }

    private static List<Value> readColumns(Table table, Map<String, Value> named) {
        List<SourceColumn> columns = table.table.readColumns();
        List<Value> row = new ArrayList<>(columns.size());
        for (SourceColumn column : columns) {
            row.add(named.getOrDefault(column.name(), Value.NULL));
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
