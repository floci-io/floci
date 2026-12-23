package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.NetChanges.Table;
import io.floci.aws.services.rds.integration.PgOutputMessages;
import io.floci.aws.services.rds.integration.PgOutputMessages.Value;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dms.migration.PgOutputFixtures.UNCHANGED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetChangesTest {

    private static final TableName ORDERS = new TableName("public", "orders");
    private static final int ORDERS_ID = 16384;
    private static final int OTHER_ID = 16390;

    private final NetChanges net = new NetChanges(Map.of(ORDERS, ordersTable()));

    static ChangeTable ordersTable() {
        return ordersTable("note");
    }

    static ChangeTable ordersTable(String textColumn) {
        List<SourceColumn> columns = List.of(
                new SourceColumn("id", "int4", DmsDataType.of(DmsDataType.Name.INT4), false, 1),
                new SourceColumn(textColumn, "text", DmsDataType.of(DmsDataType.Name.NCLOB), true, 0));
        SourceTable source = new SourceTable(ORDERS, false, 0, columns);
        RedshiftTargetPlan plan = RedshiftTargetPlan.of(List.of(source),
                TableTransformations.from(TableMappings.parse("{\"rules\":[{\"rule-type\":\"selection\","
                        + "\"rule-id\":\"1\",\"rule-name\":\"all\",\"object-locator\":{\"schema-name\":\"%\","
                        + "\"table-name\":\"%\"},\"rule-action\":\"include\"}]}")), null).getFirst();
        return ChangeTable.of(source, plan);
    }

    private void feed(byte[]... messages) {
        for (byte[] message : messages) {
            net.add(PgOutputMessages.decode(message));
        }
    }

    private Table orders() {
        assertEquals(1, net.tables().size());
        return net.tables().getFirst();
    }

    private static List<String> texts(List<Value> row) {
        return row.stream().map(Value::text).toList();
    }

    @Test
    void anInsertIsAnUpsertOfItsRow() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.insert(ORDERS_ID, "1", "first"));

        assertEquals(List.of("first"), orders().upserts.values().stream().map(row -> row.get(1).text()).toList());
        assertEquals(List.of("1"), orders().upserts.keySet().iterator().next());
        assertEquals(1, orders().inserts);
    }

    @Test
    void severalChangesOfOneRowLeaveItsLastState() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.insert(ORDERS_ID, "1", "first"),
                PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", "second"),
                PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", "third"));

        Table orders = orders();
        assertEquals(1, orders.upserts.size());
        assertEquals(List.of("1", "third"), texts(orders.upserts.get(List.of("1"))));
        assertEquals(1, orders.inserts);
        assertEquals(2, orders.updates);
    }

    @Test
    void aDeleteAfterAnInsertLeavesOnlyTheDelete() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.insert(ORDERS_ID, "1", "first"),
                PgOutputFixtures.delete(ORDERS_ID, 'K', "1", null));

        Table orders = orders();
        assertTrue(orders.upserts.isEmpty());
        assertEquals(List.of(List.of("1")), List.copyOf(orders.deletes));
        assertEquals(1, orders.deleted);
    }

    @Test
    void anInsertAfterADeleteBringsTheRowBack() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.delete(ORDERS_ID, 'K', "1", null),
                PgOutputFixtures.insert(ORDERS_ID, "1", "again"));

        Table orders = orders();
        assertTrue(orders.deletes.isEmpty());
        assertEquals(List.of("1", "again"), texts(orders.upserts.get(List.of("1"))));
    }

    @Test
    void anUpdateThatChangesTheKeyDeletesTheOldKeyAndUpsertsTheNewOne() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.update(ORDERS_ID, 'K', List.of("1"), "2", "moved"));

        Table orders = orders();
        assertEquals(List.of(List.of("1")), List.copyOf(orders.deletes));
        assertEquals(List.of("2", "moved"), texts(orders.upserts.get(List.of("2"))));
        assertEquals(List.of("1"), orders.priorKeys.get(List.of("2")));
    }

    @Test
    void aKeyChangeKeepsWhatAnEarlierUpdateOfTheOldKeyChangedAndItsOriginalKey() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", "changed"),
                PgOutputFixtures.update(ORDERS_ID, 'K', List.of("1"), "2", UNCHANGED),
                PgOutputFixtures.update(ORDERS_ID, 'K', List.of("5"), "6", UNCHANGED),
                PgOutputFixtures.update(ORDERS_ID, 'K', List.of("6"), "7", UNCHANGED));

        Table orders = orders();
        assertEquals("changed", orders.upserts.get(List.of("2")).get(1).text());
        assertEquals(Value.Kind.UNCHANGED, orders.upserts.get(List.of("7")).get(1).kind());
        assertEquals(List.of("5"), orders.priorKeys.get(List.of("7")));
        assertEquals(List.of(List.of("1"), List.of("5"), List.of("6")), List.copyOf(orders.deletes));
    }

    @Test
    void aUnchangedValueIsTakenFromTheEarlierChangeOrTheOldRowOrStaysUnchanged() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.insert(ORDERS_ID, "1", "kept"),
                PgOutputFixtures.update(ORDERS_ID, 'K', null, "1", UNCHANGED),
                PgOutputFixtures.update(ORDERS_ID, 'O', List.of("2", "old"), "2", UNCHANGED),
                PgOutputFixtures.update(ORDERS_ID, 'K', null, "3", UNCHANGED));

        Table orders = orders();
        assertEquals("kept", orders.upserts.get(List.of("1")).get(1).text());
        assertEquals("old", orders.upserts.get(List.of("2")).get(1).text());
        assertEquals(Value.Kind.UNCHANGED, orders.upserts.get(List.of("3")).get(1).kind());
    }

    @Test
    void aTruncateForgetsTheEarlierChangesAndIsKept() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"),
                PgOutputFixtures.insert(ORDERS_ID, "1", "first"),
                PgOutputFixtures.truncate(ORDERS_ID),
                PgOutputFixtures.insert(ORDERS_ID, "2", "second"));

        Table orders = orders();
        assertTrue(orders.truncated);
        assertEquals(List.of(List.of("2")), List.copyOf(orders.upserts.keySet()));
    }

    @Test
    void aTableTheRunDoesNotReplicateChangesNothing() {
        feed(PgOutputFixtures.relation(OTHER_ID, "public", "audit", "id"),
                PgOutputFixtures.insert(OTHER_ID, "1"),
                PgOutputFixtures.truncate(OTHER_ID),
                PgOutputFixtures.begin());

        assertTrue(net.tables().isEmpty());
    }

    @Test
    void aChangeOfARelationTheSourceNeverDescribedIsAnError() {
        assertThrows(IllegalStateException.class, () -> feed(PgOutputFixtures.insert(ORDERS_ID, "1", "first")));
    }

    @Test
    void aChangeWithoutItsKeyIsAnError() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id", "note"));
        assertThrows(IllegalStateException.class,
                () -> feed(PgOutputFixtures.insert(ORDERS_ID, null, "first")));
    }

    @Test
    void aColumnThatIsNotInTheRelationReadsAsNull() {
        feed(PgOutputFixtures.relation(ORDERS_ID, "public", "orders", "id"),
                PgOutputFixtures.insert(ORDERS_ID, "1"));

        assertEquals(Value.Kind.NULL, orders().upserts.get(List.of("1")).get(1).kind());
    }
}
