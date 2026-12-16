package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.CatalogRow;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceColumn;
import io.floci.aws.services.dms.migration.PostgresSourceCatalog.SourceTable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresSourceCatalogTest {

    private static final PostgresSourceTypes.Options DEFAULTS = new PostgresSourceTypes.Options(false, false);

    private static TableMappings mappings(String rules) {
        return TableMappings.parse("{\"rules\":[" + rules + "]}");
    }

    private static String include(String id, String schema, String table, int loadOrder) {
        return "{\"rule-type\":\"selection\",\"rule-id\":\"" + id + "\",\"rule-name\":\"" + id + "\","
                + "\"object-locator\":{\"schema-name\":\"" + schema + "\",\"table-name\":\"" + table + "\"},"
                + "\"rule-action\":\"include\",\"load-order\":" + loadOrder + "}";
    }

    private static CatalogRow column(String schema, String table, String name, String type, int pkPosition) {
        return new CatalogRow(schema, table, 'r', name, pkPosition > 0, type, 'b', 'N', -1, pkPosition);
    }

    @Test
    void onlySelectedTablesAreListedHighestLoadOrderFirst() {
        List<CatalogRow> rows = List.of(
                column("public", "customers", "id", "int4", 1),
                column("public", "customers", "name", "text", 0),
                column("public", "orders", "id", "int8", 1),
                column("audit", "log", "entry", "text", 0));

        List<SourceTable> tables = PostgresSourceCatalog.selectedTables(rows,
                mappings(include("1", "public", "%", 1) + "," + include("2", "public", "orders", 5)), DEFAULTS);

        assertEquals(List.of(new TableName("public", "orders"), new TableName("public", "customers")),
                tables.stream().map(SourceTable::name).toList());
        assertEquals(5, tables.get(0).loadOrder());
        SourceTable customers = tables.get(1);
        assertEquals(List.of("id", "name"), customers.columns().stream().map(SourceColumn::name).toList());
        assertEquals(DmsDataType.of(Name.INT4), customers.columns().get(0).type());
        assertFalse(customers.columns().get(0).nullable());
        assertTrue(customers.columns().get(1).nullable());
        assertEquals(DmsDataType.of(Name.NCLOB), customers.columns().get(1).type());
    }

    @Test
    void theNamesOfTheSourceAreMatchedCaseSensitively() {
        List<SourceTable> tables = PostgresSourceCatalog.selectedTables(
                List.of(column("public", "Orders", "id", "int4", 1)),
                mappings(include("1", "public", "orders", 0)), DEFAULTS);

        assertTrue(tables.isEmpty());
    }

    @Test
    void aViewIsSelectedOnlyByARuleThatIncludesViews() {
        CatalogRow viewColumn = new CatalogRow("public", "v_orders", 'v', "id", false, "int4", 'b', 'N', -1, 0);
        String viewRule = "{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\","
                + "\"object-locator\":{\"schema-name\":\"public\",\"table-name\":\"%\",\"table-type\":\"view\"},"
                + "\"rule-action\":\"include\"}";

        assertTrue(PostgresSourceCatalog.selectedTables(List.of(viewColumn), mappings(include("1", "public", "%", 0)),
                DEFAULTS).isEmpty());
        assertTrue(PostgresSourceCatalog.selectedTables(List.of(viewColumn), mappings(viewRule), DEFAULTS)
                .get(0).view());
    }

    @Test
    void thePrimaryKeyIsInKeyOrderRatherThanColumnOrder() {
        List<SourceTable> tables = PostgresSourceCatalog.selectedTables(List.of(
                column("public", "lines", "line_no", "int4", 2),
                column("public", "lines", "note", "text", 0),
                column("public", "lines", "order_id", "int8", 1)),
                mappings(include("1", "public", "lines", 0)), DEFAULTS);

        assertEquals(List.of("order_id", "line_no"),
                tables.get(0).primaryKey().stream().map(SourceColumn::name).toList());
    }

    @Test
    void copySqlQuotesNamesAndReadsValuesTheWayDmsWritesThem() {
        SourceTable table = new SourceTable(new TableName("Sales", "or\"ders"), false, 0, List.of(
                new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1),
                new SourceColumn("paid", "bool", DmsDataType.string(5), true, 0),
                new SourceColumn("blob", "bytea", DmsDataType.of(Name.BLOB), true, 0),
                new SourceColumn("at", "timestamptz", DmsDataType.datetime(6), true, 0),
                new SourceColumn("price", "money", DmsDataType.numeric(38, 4), true, 0),
                new SourceColumn("opens", "timetz", DmsDataType.of(Name.TIME), true, 0)));

        assertEquals("COPY (SELECT \"id\", \"paid\"::text, encode(\"blob\", 'hex'), "
                + "CASE WHEN \"at\" = 'infinity' THEN '9999-12-31 23:59:59' "
                + "WHEN \"at\" = '-infinity' THEN '4713-01-01 00:00:00 BC' "
                + "ELSE (\"at\" AT TIME ZONE 'UTC')::text END, \"price\"::numeric, "
                + "(\"opens\" AT TIME ZONE 'UTC')::time::text "
                + "FROM \"Sales\".\"or\"\"ders\") TO STDOUT WITH (FORMAT csv)", PostgresSourceCatalog.copySql(table));
    }
}
