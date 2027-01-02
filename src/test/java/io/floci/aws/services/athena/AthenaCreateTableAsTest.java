package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.athena.AthenaCreateTableAs.Format;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.floci.duck.FlociDuckSetup;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AthenaCreateTableAsTest {

    private static final String CATALOG = "AwsDataCatalog";
    private static final String PARTITIONED =
            "CREATE TABLE t WITH (partitioned_by = ARRAY['p']) AS SELECT 1 AS a, 2 AS p";

    private final FlociDuckClient duck = mock(FlociDuckClient.class);
    private final GlueService glue = mock(GlueService.class);

    @Test
    void readsTheNameThePropertiesAndTheQuery() {
        AthenaCreateTableAs create = parse("""
                CREATE TABLE IF NOT EXISTS awsdatacatalog."My_Db".Copied -- a copy
                WITH (format = 'textfile', external_location = 's3://b/it''s/', field_delimiter = ',',
                      write_compression = 'none', partitioned_by = ARRAY['Region', 'day'], is_external = true)
                AS WITH x AS (SELECT 1 AS a) SELECT * FROM x -- all""");

        assertEquals("my_db", create.database());
        assertEquals("copied", create.table());
        assertTrue(create.ifNotExists());
        assertTrue(create.data());
        assertEquals("WITH x AS (SELECT 1 AS a) SELECT * FROM x", create.query());
        assertEquals(new AthenaCreateTableAs.Properties(Format.TEXTFILE, "s3://b/it's/", "NONE", null, ",",
                List.of("region", "day")), create.properties());
    }

    @Test
    void aStatementWithoutPropertiesTakesAthenasDefaults() {
        AthenaCreateTableAs create = parse("create table t as (select 1 as a)");

        assertNull(create.database());
        assertFalse(create.ifNotExists());
        assertEquals("(select 1 as a)", create.query());
        assertEquals(new AthenaCreateTableAs.Properties(Format.PARQUET, null, "GZIP", null, "\u0001", List.of()),
                create.properties());
    }

    @Test
    void withNoDataTakesOnlyTheColumns() {
        assertFalse(parse("CREATE TABLE t AS SELECT 1 AS a WITH NO DATA").data());
        assertEquals("SELECT 1 AS a", parse("CREATE TABLE t AS SELECT 1 AS a WITH NO DATA").query());
        assertTrue(parse("CREATE TABLE t AS SELECT 1 AS a WITH DATA").data());
        assertEquals("SELECT 1 AS a", parse("CREATE TABLE t AS SELECT 1 AS a WITH DATA").query());
        assertFalse(parse("CREATE TABLE t AS SELECT 1 AS a WITH NO DATA;").data());
        assertEquals("SELECT 1 AS a", parse("CREATE TABLE t AS SELECT 1 AS a; -- end").query());
    }

    @Test
    void anotherStatementOrAnS3TablesTableIsNotOne() {
        assertNull(parse("SELECT 1"));
        assertNull(parse("INSERT INTO t SELECT 1"));
        assertNull(parse("CREATE TABLE \"s3tablescatalog/bucket\".ns.t AS SELECT 1 AS a"));
        assertNull(AthenaCreateTableAs.parse("CREATE TABLE t AS SELECT 1 AS a", "s3tablescatalog/bucket"));
        assertEquals("t", AthenaCreateTableAs.parse("CREATE TABLE awsdatacatalog.db.t AS SELECT 1 AS a",
                "s3tablescatalog/bucket").table());
    }

    @Test
    void aNameInAnotherCatalogOrInBackquotesFails() {
        assertThrows(AwsException.class, () -> parse("CREATE TABLE nonexistent.db.t AS SELECT 1 AS a"));
        assertThrows(AwsException.class, () -> parse("CREATE TABLE `t` AS SELECT 1 AS a"));
        assertThrows(AwsException.class, () -> AthenaCreateTableAs.parse("CREATE TABLE t AS SELECT 1 AS a", "other"));
    }

    @Test
    void aTableWhosePartitionsCannotBeRegisteredIsRemoved() {
        partitionedQuery();

        assertThrows(AwsException.class, () -> executor().execute(parse(PARTITIONED), target(null),
                FlociDuckSetup.of(""),
                "000000000000"));

        ArgumentCaptor<Table> created = ArgumentCaptor.forClass(Table.class);
        verify(glue).createTable(eq("db"), created.capture());
        verify(glue).deleteCreatedTable("db", created.getValue());
    }

    @Test
    void aPartitionTheCallerMayNotWriteFailsTheStatementBeforeAnyIsWritten() {
        partitionedQuery();
        List<String> checked = new ArrayList<>();

        assertThrows(IllegalStateException.class, () -> executor().execute(parse(PARTITIONED), target((bucket, key) -> {
            checked.add(bucket + " " + key);
            if (key.contains("p=2")) {
                throw new IllegalStateException("denied");
            }
        }), FlociDuckSetup.of(""), "000000000000"));

        assertEquals(List.of("results tables/id/p=1/id_0.parquet", "results tables/id/p=2/id_0.parquet"), checked);
        verify(duck, never()).queryWithViews(startsWith("COPY"), any(), any(), any());
        verify(glue, never()).createTable(any(), any());
    }

    /** A query of two partitions, whose table is not there before it nor, for the repair, after. */
    private void partitionedQuery() {
        when(glue.getTable("db", "t")).thenThrow(new AwsException("EntityNotFoundException", "none", 400));
        when(duck.queryWithViews(startsWith("DESCRIBE"), any(), any())).thenReturn(List.of(
                Map.of("column_name", "a", "column_type", "INTEGER"),
                Map.of("column_name", "p", "column_type", "INTEGER")));
        when(duck.queryWithViews(contains("DISTINCT"), any(), any())).thenReturn(List.of(Map.of("folder", "p=1"),
                Map.of("folder", "p=2")));
        when(duck.queryWithViews(startsWith("COPY"), any(), any(), any())).thenReturn(List.of(Map.of("Count", 2)));
    }

    private AthenaCreateTableAsExecutor executor() {
        S3Service s3 = mock(S3Service.class);
        return new AthenaCreateTableAsExecutor(glue, s3, duck, new AthenaHiveDdlExecutor(glue, s3, null));
    }

    private static AthenaCreateTableAsExecutor.Target target(BiConsumer<String, String> requireWrite) {
        return new AthenaCreateTableAsExecutor.Target("id", "db", "s3://results/id", false, false, requireWrite);
    }

    @Test
    void aDuckDbWorkGroupsQueryIsDescribedAsWritten() {
        when(glue.getTable("db", "t")).thenThrow(new AwsException("EntityNotFoundException", "none", 400));
        String query = "SELECT 1 + 1, date_parse('2026-12-02', '%Y-%m-%d') AS d";

        assertThrows(AwsException.class, () -> executor().execute(parse("CREATE TABLE t AS " + query),
                new AthenaCreateTableAsExecutor.Target("id", "db", "s3://results/id", false, true, null),
                FlociDuckSetup.of(""), "000000000000"));

        verify(duck).queryWithViews("DESCRIBE " + query, FlociDuckSetup.of(""), "000000000000");
    }

    @Test
    void aPropertyAthenaRefusesOrFlociDoesNotRunFails() {
        Map<String, String> refused = Map.ofEntries(
                Map.entry("table_type = 'ICEBERG', location = 's3://b/t/'", "'ICEBERG' is not supported yet"),
                Map.entry("format = 'ORC'", "ORC is not supported yet"),
                Map.entry("format = 'CSV'", "INVALID_TABLE_PROPERTY"),
                Map.entry("FORMAT = 'PARQUET'", "table property 'FORMAT' does not exist"),
                Map.entry("bucketed_by = ARRAY['a'], bucket_count = 2", "bucketed_by is not supported yet"),
                Map.entry("external_location = 'file:///tmp/'", "INVALID_TABLE_PROPERTY"),
                Map.entry("write_compression = 'GZIP', parquet_compression = 'GZIP'", "Only one of"),
                Map.entry("format = 'JSON', write_compression = 'SNAPPY'", "does not support SNAPPY"),
                Map.entry("format = 'JSON', parquet_compression = 'GZIP'", "does not apply"),
                Map.entry("compression_level = 5", "compression_level"),
                Map.entry("write_compression = 'ZSTD', compression_level = 23", "compression_level"),
                Map.entry("format = 'TEXTFILE', field_delimiter = '||'", "field_delimiter"),
                Map.entry("field_delimiter = ','", "field_delimiter"),
                Map.entry("partitioned_by = 'a'", "partitioned_by"),
                Map.entry("is_external = false", "is_external"),
                Map.entry("format = 'JSON', format = 'JSON'", "Duplicate property"));
        refused.forEach((properties, reason) -> {
            String message = assertThrows(AwsException.class,
                    () -> parse("CREATE TABLE t WITH (" + properties + ") AS SELECT 1 AS a"), properties).getMessage();
            assertTrue(message.contains(reason), message);
        });
    }

    @Test
    void aWorkGroupThatEnforcesItsResultLocationRefusesALocation() {
        AthenaCreateTableAsExecutor executor = executor();

        String message = assertThrows(AwsException.class, () -> executor.execute(
                parse("CREATE TABLE t WITH (external_location = 's3://b/t/') AS SELECT 1 AS a"),
                new AthenaCreateTableAsExecutor.Target("id", "db", "s3://results/id", true, false, null),
                        FlociDuckSetup.of(""), "000000000000"))
                .getMessage();

        assertTrue(message.contains("enforces a centralized output location"), message);
        verifyNoInteractions(duck);
    }

    @Test
    void aColumnTypeIsTheHiveTypeThatHoldsIt() {
        Map<String, String> types = Map.of("INTEGER", "int", "HUGEINT", "bigint", "DECIMAL(10, 2)", "decimal(10,2)",
                "VARCHAR", "string", "BLOB", "binary", "TIMESTAMP_NS", "timestamp", "INTEGER[][]", "array<array<int>>",
                "MAP(VARCHAR, STRUCT(a INTEGER, \"b c\" DECIMAL(3,1)[]))",
                "map<string,struct<a:int,b c:array<decimal(3,1)>>>", "ENUM('a', 'b')", "string");
        types.forEach((duck, hive) -> assertEquals(hive, AthenaHiveTypes.of(duck)));
        assertThrows(AwsException.class, () -> AthenaHiveTypes.of("STRUCT(\"b, c\" INTEGER)"));
        for (String type : List.of("TIME", "JSON", "TIMESTAMP WITH TIME ZONE", "tstz_UTC", "\"NULL\"", "INTERVAL")) {
            assertTrue(assertThrows(AwsException.class, () -> AthenaHiveTypes.of(type)).getMessage()
                    .startsWith("NOT_SUPPORTED: Unsupported Hive type: "), type);
        }
    }

    private static AthenaCreateTableAs parse(String sql) {
        return AthenaCreateTableAs.parse(sql, CATALOG);
    }
}
