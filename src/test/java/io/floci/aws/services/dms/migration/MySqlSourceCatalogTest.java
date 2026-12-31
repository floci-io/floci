package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.MySqlSourceCatalog.CatalogRow;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.floci.aws.services.dms.migration.MappingRules.include;
import static io.floci.aws.services.dms.migration.MappingRules.mappings;
import static io.floci.aws.services.dms.migration.MappingRules.selectionOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MySqlSourceCatalogTest {

    private static CatalogRow column(String schema, String table, String name, String dataType, int pkPosition) {
        return row(schema, table, "BASE TABLE", name, dataType, "", pkPosition);
    }

    private static CatalogRow row(String schema, String table, String tableType, String name, String dataType,
                                  String extra, int pkPosition) {
        return new CatalogRow(schema, table, tableType, name, pkPosition == 0, dataType, dataType, 0, 0, 0, 0,
                extra, pkPosition);
    }

    @Test
    void onlySelectedTablesAreListedHighestLoadOrderFirstWithTheirPrimaryKey() {
        List<CatalogRow> rows = List.of(
                column("shop", "customers", "id", "int", 1),
                column("shop", "customers", "name", "longtext", 0),
                column("shop", "orders", "order_id", "bigint", 2),
                column("shop", "orders", "shop_id", "int", 1),
                column("audit", "log", "entry", "text", 0));

        List<SourceTable> tables = MySqlSourceCatalog.selectedTables(rows,
                mappings(include("1", "shop", "%", 1), include("2", "shop", "orders", 5)));

        assertEquals(List.of(new TableName("shop", "orders"), new TableName("shop", "customers")),
                tables.stream().map(SourceTable::name).toList());
        assertEquals(5, tables.get(0).loadOrder());
        assertEquals(List.of("shop_id", "order_id"),
                tables.get(0).primaryKey().stream().map(SourceColumn::name).toList());
        SourceTable customers = tables.get(1);
        assertEquals(DmsDataType.of(Name.INT4), customers.columns().get(0).type());
        assertFalse(customers.columns().get(0).nullable());
        assertTrue(customers.columns().get(1).nullable());
        assertEquals(DmsDataType.of(Name.NCLOB), customers.columns().get(1).type());
    }

    @Test
    void invisibleColumnsAndObjectsThatAreNotTablesOrViewsAreLeftOut() {
        List<CatalogRow> rows = List.of(
                row("shop", "orders", "BASE TABLE", "id", "int", "auto_increment", 1),
                row("shop", "orders", "BASE TABLE", "secret", "int", "INVISIBLE", 0),
                row("shop", "history", "SYSTEM VERSIONED", "id", "int", "", 0),
                row("shop", "seq", "SEQUENCE", "next_value", "bigint", "", 0),
                row("shop", "v_orders", "VIEW", "id", "int", "", 0));

        List<SourceTable> tables = MySqlSourceCatalog.selectedTables(rows,
                mappings(selectionOfType("1", "include", "shop", "%", "all")));

        assertEquals(List.of("history", "orders", "v_orders"),
                tables.stream().map(table -> table.name().table()).toList());
        assertEquals(List.of("id"), tables.get(1).columns().stream().map(SourceColumn::name).toList());
        assertFalse(tables.get(0).view());
        assertTrue(tables.get(2).view());
    }

    @Test
    void aTableWhosePrimaryKeyHasAnInvisibleColumnKeepsNoPrimaryKey() {
        List<CatalogRow> rows = List.of(
                row("shop", "lines", "BASE TABLE", "id", "int", "", 1),
                row("shop", "lines", "BASE TABLE", "hidden", "int", "INVISIBLE", 2),
                row("shop", "lines", "BASE TABLE", "qty", "int", "", 0),
                row("shop", "orders", "BASE TABLE", "id", "int", "", 1),
                row("shop", "orders", "BASE TABLE", "note", "text", "INVISIBLE", 0));

        List<SourceTable> tables = MySqlSourceCatalog.selectedTables(rows, mappings(include("1", "shop", "%", 0)));

        assertEquals(List.of("id", "qty"), tables.get(0).columns().stream().map(SourceColumn::name).toList());
        assertTrue(tables.get(0).primaryKey().isEmpty());
        assertEquals(List.of("id"), tables.get(1).primaryKey().stream().map(SourceColumn::name).toList());
    }

    @Test
    void aNotNullDateColumnAcceptsNullOnTheTargetAsItsZeroDatesBecomeNull() {
        List<SourceTable> tables = MySqlSourceCatalog.selectedTables(List.of(
                        new CatalogRow("shop", "orders", "BASE TABLE", "shipped", false, "date", "date", 0, 0, 0, 0,
                                "", 0),
                        new CatalogRow("shop", "orders", "BASE TABLE", "created", false, "DATETIME", "datetime", 0,
                                0, 0, 0, "", 0),
                        new CatalogRow("shop", "orders", "BASE TABLE", "note", false, "varchar", "varchar(5)", 5, 0,
                                0, 0, "", 0)),
                mappings(include("1", "shop", "%", 0)));

        List<Boolean> nullable = tables.get(0).columns().stream().map(SourceColumn::nullable).toList();
        assertEquals(List.of(true, true, false), nullable);
    }

    @Test
    void aLobLongerThanItsLimitIsCutOnAWholeCharacterAndOtherValuesAreLeftWhole() {
        SourceColumn text = new SourceColumn("body", "longtext", DmsDataType.of(Name.NCLOB), true, 0);
        SourceColumn blob = new SourceColumn("raw", "longblob", DmsDataType.of(Name.BLOB), true, 0);

        assertEquals("abcd", MySqlSourceCatalog.truncate("abcdef", text, 4));
        assertEquals("aé", MySqlSourceCatalog.truncate("aéé", text, 4));
        assertEquals("a", MySqlSourceCatalog.truncate("a😀", text, 4));
        assertEquals("a😀", MySqlSourceCatalog.truncate("a😀", text, 5));
        assertEquals("00ff", MySqlSourceCatalog.truncate("00ff11", blob, 4));
        assertEquals("abcdef", MySqlSourceCatalog.truncate("abcdef", text, 0));
        assertNull(MySqlSourceCatalog.truncate(null, text, 4));
    }

    @Test
    void namesAreMatchedCaseSensitively() {
        List<SourceTable> tables = MySqlSourceCatalog.selectedTables(
                List.of(column("shop", "Orders", "id", "int", 1)), mappings(include("1", "shop", "orders", 0)));

        assertTrue(tables.isEmpty());
    }

    @Test
    void eachColumnIsReadAsTheTextTheServerWrites() {
        SourceTable table = new SourceTable(new TableName("shop", "odd`name"), false, 0, List.of(
                new SourceColumn("id", "int", DmsDataType.of(Name.INT4), false, 1),
                new SourceColumn("flag", "bit", DmsDataType.of(Name.BOOLEAN), true, 0),
                new SourceColumn("mask", "bit", new DmsDataType(Name.BYTES, 2, 0, 0), true, 0),
                new SourceColumn("raw", "varbinary", new DmsDataType(Name.BYTES, 16, 0, 0), true, 0),
                new SourceColumn("shape", "point", DmsDataType.of(Name.BLOB), true, 0),
                new SourceColumn("created", "timestamp", DmsDataType.datetime(0), true, 0),
                new SourceColumn("price", "decimal", DmsDataType.numeric(10, 2), true, 0),
                new SourceColumn("note", "varchar", DmsDataType.wstring(20), true, 0)));

        assertEquals("SELECT `id`, "
                        + "CASE `flag` WHEN 1 THEN 'true' WHEN 0 THEN 'false' END, "
                        + "LOWER(LPAD(HEX(`mask`), 4, '0')), "
                        + "LOWER(HEX(`raw`)), "
                        + "LOWER(HEX(`shape`)), "
                        + "IF(YEAR(`created`) = 0 OR MONTH(`created`) = 0 OR DAYOFMONTH(`created`) = 0, NULL, "
                        + "CAST(`created` AS CHAR)), "
                        + "CAST(`price` AS CHAR), "
                        + "`note` FROM `shop`.`odd``name`",
                MySqlSourceCatalog.selectSql(table));
    }

    @Test
    void rowsAreStreamedAsCsvInUtcWithNullsUnquotedAndEmptyStringsQuoted() throws Exception {
        SourceTable table = new SourceTable(new TableName("shop", "notes"), false, 0, List.of(
                new SourceColumn("id", "int", DmsDataType.of(Name.INT4), false, 1),
                new SourceColumn("body", "varchar", DmsDataType.wstring(50), true, 0)));
        Connection connection = mock(Connection.class);
        Statement setup = mock(Statement.class);
        Statement query = mock(Statement.class);
        when(connection.createStatement()).thenReturn(setup);
        when(connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY))
                .thenReturn(query);
        ResultSet result = rows(
                new String[] {"1", "plain"},
                new String[] {"2", null},
                new String[] {"3", ""},
                new String[] {"4", "a,\"b\"\nc"},
                new String[] {"5", "naïve"});
        when(query.executeQuery(anyString())).thenReturn(result);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        long count = MySqlSourceCatalog.copyRows(connection, table, 32, out);

        assertEquals(5, count);
        assertEquals("1,plain\n2,\n3,\"\"\n4,\"a,\"\"b\"\"\nc\"\n5,naïve\n", out.toString(StandardCharsets.UTF_8));
        InOrder order = inOrder(setup, query);
        order.verify(setup).execute(MySqlSourceCatalog.UTC_TIME_ZONE);
        order.verify(query).setFetchSize(Integer.MIN_VALUE);
        order.verify(query).executeQuery(MySqlSourceCatalog.selectSql(table));
    }

    private static ResultSet rows(String[]... rows) throws Exception {
        ResultSet result = mock(ResultSet.class);
        List<String[]> remaining = new ArrayList<>(Arrays.asList(rows));
        String[][] current = new String[1][];
        when(result.next()).thenAnswer(invocation -> {
            if (remaining.isEmpty()) {
                return false;
            }
            current[0] = remaining.remove(0);
            return true;
        });
        when(result.getString(anyInt())).thenAnswer(invocation -> current[0][(int) invocation.getArgument(0) - 1]);
        return result;
    }
}
