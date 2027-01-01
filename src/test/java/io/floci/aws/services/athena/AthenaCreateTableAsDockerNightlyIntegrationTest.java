package io.floci.aws.services.athena;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.floci.duck.FlociDuckSetup;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code CREATE TABLE AS} writes the query's rows to S3 and registers a table later queries read them through. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaCreateTableAsDockerNightlyIntegrationTest {

    private static final String DATABASE = "ctas_db";
    private static final String ROWS = "(VALUES (1, 'a'), (2, NULL), (3, 'it''s, \"c\"')) AS s (id, name)";

    @Inject
    AthenaSidecarQueryRunner athena;
    @Inject
    GlueService glue;
    @Inject
    S3Service s3;
    @Inject
    FlociDuckClient duck;

    private String bucket;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createDatabase() {
        bucket = athena.createBucket("athena-ctas");
        Database database = new Database();
        database.setName(DATABASE);
        asCaller(() -> {
            glue.createDatabase(database);
            return null;
        });
    }

    @AfterEach
    void deleteDatabase() {
        asCaller(() -> {
            glue.getTables(DATABASE).forEach(table -> glue.deleteTable(DATABASE, table.getName()));
            glue.deleteDatabase(DATABASE);
            return null;
        });
        athena.deleteBucket();
    }

    @Test
    void theTableHoldsTheQueryRowsInEachFormat() {
        for (String properties : List.of("format = 'PARQUET', write_compression = 'SNAPPY'", "format = 'Parquet'",
                "format = 'PARQUET', write_compression = 'ZSTD', compression_level = 5", "format = 'JSON'",
                "format = 'TEXTFILE'", "format = 'TEXTFILE', field_delimiter = '|', write_compression = 'NONE'",
                "format = 'TEXTFILE', field_delimiter = '\\t'")) {
            String location = "s3://" + bucket + "/out/" + Integer.toHexString(properties.hashCode()) + "/";
            run("CREATE TABLE copied WITH (" + properties + ", external_location = '" + location + "') AS "
                    + "SELECT * FROM " + ROWS);

            assertEquals(List.of(List.of("1", "a"), Arrays.asList("2", null), List.of("3", "it's, \"c\"")),
                    rows("SELECT id, name FROM copied ORDER BY id"), properties);
            Table table = table("copied");
            assertEquals(location, table.getStorageDescriptor().getLocation());
            assertEquals(List.of("id int", "name string"), columns(table.getStorageDescriptor().getColumns()));
            run("DROP TABLE copied");
        }
    }

    @Test
    void aTableWithoutPropertiesIsParquetBesideTheResultsAndKeepsTheColumnTypes() {
        QueryExecution execution = run("CREATE TABLE \"" + DATABASE + "\".typed AS WITH s AS (SELECT 1 AS n) "
                + "SELECT count(*) AS Total, sum(n) AS s, CAST(1.5 AS decimal(10, 2)) AS d, DATE '2026-01-02' AS day, "
                + "TIMESTAMP '2026-01-02 03:04:05.678' AS ts, true AS b, CAST(1 AS double) AS f, ARRAY[1, 2] AS a, "
                + "MAP(ARRAY['k'], ARRAY[7]) AS m FROM s -- done");

        Table table = table("typed");
        assertEquals("s3://" + bucket + "/results/tables/" + execution.getQueryExecutionId() + "/",
                table.getStorageDescriptor().getLocation());
        assertEquals("org.apache.hadoop.hive.ql.io.parquet.MapredParquetInputFormat",
                table.getStorageDescriptor().getInputFormat());
        assertEquals(List.of("total bigint", "s bigint", "d decimal(10,2)", "day date", "ts timestamp", "b boolean",
                "f double", "a array<int>", "m map<string,int>"), columns(table.getStorageDescriptor().getColumns()));
        assertEquals(List.of(List.of("1", "1", "1.50", "2026-01-02", "2026-01-02 03:04:05.678", "2", "7")),
                rows("SELECT total, s, d, day, ts, a[2], m['k'] FROM typed"));
    }

    @Test
    void aPartitionedTableHasAPartitionForEachOfItsKeysValues() {
        for (String format : List.of("PARQUET", "JSON", "TEXTFILE")) {
            run("CREATE TABLE parts WITH (format = '" + format + "', partitioned_by = ARRAY['region', 'day']) AS "
                    + "SELECT * FROM (VALUES (1, 'us east', DATE '2026-01-01'), (2, 'a/b', DATE '2026-01-02'), "
                    + "(3, NULL, DATE '2026-01-02')) AS s (id, region, day)");

            Table table = table("parts");
            assertEquals(List.of("id int"), columns(table.getStorageDescriptor().getColumns()));
            assertEquals(List.of("region string", "day date"), columns(table.getPartitionKeys()));
            assertEquals(List.of("[__HIVE_DEFAULT_PARTITION__, 2026-01-02]", "[a/b, 2026-01-02]",
                            "[us east, 2026-01-01]"),
                    asCaller(() -> glue.getPartitions(DATABASE, "parts")).stream().map(Partition::getValues)
                            .map(Object::toString).sorted().toList(), format);
            assertEquals(List.of(List.of("1", "us east", "2026-01-01"), List.of("2", "a/b", "2026-01-02"),
                    Arrays.asList("3", null, "2026-01-02")), rows("SELECT * FROM parts ORDER BY id"), format);
            // The folders the caller's permission is checked on are the ones the engine writes.
            assertTrue(objects("results/tables/").stream().anyMatch(key ->
                    key.contains("/region=us%20east/day=2026-01-01/")), objects("results/tables/").toString());
            run("DROP TABLE parts");
        }
    }

    @Test
    void aTableWithNoRowsIsEmpty() {
        for (String format : List.of("PARQUET", "JSON", "TEXTFILE")) {
            run("CREATE TABLE nothing WITH (format = '" + format + "') AS SELECT * FROM " + ROWS + " WHERE id > 9");
            assertEquals(List.of(List.of("0")), rows("SELECT count(*) FROM nothing WHERE name IS NULL"), format);
            run("DROP TABLE nothing");
        }
        run("CREATE TABLE nothing WITH (partitioned_by = ARRAY['name']) AS SELECT * FROM " + ROWS + " WITH NO DATA");
        assertEquals(List.of("name string"), columns(table("nothing").getPartitionKeys()));
        assertEquals(List.of(List.of("0")), rows("SELECT count(*) FROM nothing"));
        assertEquals(List.of(), objects("results/tables/"));
    }

    @Test
    void aStatementAthenaRefusesFailsAndCreatesNothing() {
        String located = "WITH (external_location = 's3://" + bucket + "/taken/') ";
        run("CREATE TABLE taken " + located + "AS SELECT 1 AS a");

        assertFails("TABLE_ALREADY_EXISTS", "CREATE TABLE taken AS SELECT 2 AS a");
        run("CREATE TABLE IF NOT EXISTS taken AS SELECT 2 AS a");
        assertEquals(List.of(List.of("1")), rows("SELECT a FROM taken"));
        assertFails("HIVE_PATH_ALREADY_EXISTS", "CREATE TABLE other " + located + "AS SELECT 2 AS a");
        assertFails("SCHEMA_NOT_FOUND", "CREATE TABLE missing_db.other AS SELECT 2 AS a");
        assertFails("Column name not specified at position 2", "CREATE TABLE other AS SELECT 1 AS a, count(*)");
        assertFails("Unsupported Hive type: timestamp(3) with time zone",
                "CREATE TABLE other AS SELECT current_timestamp AS a");
        assertFails("HIVE_COLUMN_ORDER_MISMATCH",
                "CREATE TABLE other WITH (partitioned_by = ARRAY['a']) AS SELECT 1 AS a, 2 AS b");
        assertFails("DUPLICATE_COLUMN_NAME", "CREATE TABLE other AS SELECT 1 AS a, 2 AS b, 3 AS A");
        assertFails("DUPLICATE_COLUMN_NAME", "CREATE TABLE other AS SELECT *, 2 AS id FROM " + ROWS);
        assertFails("row field name", "CREATE TABLE other AS SELECT CAST(ROW(1) AS ROW(\"b, c\" int)) AS a");
        assertFails("HIVE_TOO_MANY_OPEN_PARTITIONS", "CREATE TABLE other WITH (partitioned_by = ARRAY['p']) AS "
                + "SELECT 1 AS a, p FROM UNNEST(range(101)) AS t (p)");
        assertEquals(1, asCaller(() -> glue.getTables(DATABASE)).size());
        run("CREATE TABLE numbered AS SELECT 1 AS a, 2 AS a_1 -- its own name");
    }

    @Test
    void onlyThePartitionsTheCallerWasCheckedForAreWritten() {
        AthenaCreateTableAsExecutor executor = new AthenaCreateTableAsExecutor(glue, s3, duck,
                new AthenaHiveDdlExecutor(glue, s3, null));
        List<String> checked = new ArrayList<>();
        AthenaCreateTableAsExecutor.Target target = new AthenaCreateTableAsExecutor.Target("q", DATABASE,
                "s3://" + bucket + "/checked/q", false, false, (name, key) -> checked.add(key));
        String create = "CREATE TABLE checked WITH (format = 'JSON', partitioned_by = ARRAY['p']) AS SELECT * FROM ";

        asCaller(() -> {
            executor.execute(AthenaCreateTableAs.parse(create + "(VALUES (1, 'a/b c'), (2, NULL)) AS s (id, p)",
                    AthenaService.DEFAULT_CATALOG), target, FlociDuckSetup.of(""),
                    AthenaSidecarQueryRunner.ACCOUNT);
            glue.deleteTable(DATABASE, "checked");
            return null;
        });
        assertEquals(checked.stream().sorted().toList(), objects("checked/").stream().sorted().toList());

        // Fifty random keys are not the same fifty when the query runs again.
        RuntimeException failed = assertThrows(RuntimeException.class, () -> asCaller(() -> {
            executor.execute(AthenaCreateTableAs.parse(create + "(SELECT i AS id, "
                    + "CAST(random() * 1000000000 AS integer) AS p FROM range(50) AS r (i))",
                    AthenaService.DEFAULT_CATALOG), new AthenaCreateTableAsExecutor.Target("r", DATABASE,
                    "s3://" + bucket + "/random/r", false, false, (name, key) -> { }), FlociDuckSetup.of(""),
                    AthenaSidecarQueryRunner.ACCOUNT);
            return null;
        }));
        assertTrue(failed.getMessage().contains("write permission was not checked"), failed.getMessage());
    }

    private QueryExecution run(String sql) {
        QueryExecution execution = athena.execute(sql, context());
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                sql + ": " + execution.getStatus().getStateChangeReason());
        return execution;
    }

    private void assertFails(String reason, String sql) {
        QueryExecution execution = athena.execute(sql, context());
        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState(), sql);
        assertTrue(execution.getStatus().getStateChangeReason().contains(reason),
                execution.getStatus().getStateChangeReason());
    }

    private static QueryExecutionContext context() {
        QueryExecutionContext context = new QueryExecutionContext();
        context.setDatabase(DATABASE);
        return context;
    }

    private List<List<String>> rows(String sql) {
        List<ResultSet.Row> rows = athena.results(run(sql)).getRows();
        return rows.subList(1, rows.size()).stream()
                .map(row -> row.getData().stream().map(ResultSet.Datum::getVarCharValue).toList()).toList();
    }

    private Table table(String name) {
        return asCaller(() -> glue.getTable(DATABASE, name));
    }

    private List<String> objects(String prefix) {
        return s3.listObjects(bucket, prefix, null, Integer.MAX_VALUE).stream().map(S3Object::getKey).toList();
    }

    private static List<String> columns(List<Column> columns) {
        return columns.stream().map(column -> column.getName() + " " + column.getType()).toList();
    }

    private static <T> T asCaller(Supplier<T> call) {
        return RequestScopes.callAs(AthenaSidecarQueryRunner.ACCOUNT, AthenaSidecarQueryRunner.REGION, call::get);
    }
}
