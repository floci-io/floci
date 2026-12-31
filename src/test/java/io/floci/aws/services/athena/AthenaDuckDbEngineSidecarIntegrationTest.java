package io.floci.aws.services.athena;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.athena.AthenaResultSets.types;
import static io.floci.aws.services.athena.AthenaResultSets.values;
import static io.floci.aws.services.athena.AthenaSidecarQueryRunner.ACCOUNT;
import static io.floci.aws.services.athena.AthenaSidecarQueryRunner.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Queries of a work group whose engine version is {@code DuckDB}, which are DuckDB SQL, beside the same queries in one
 * of Athena engine version 3, which are Trino SQL. The expected values are the ones Athena gave on each engine.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaDuckDbEngineSidecarIntegrationTest {

    @Inject
    AthenaSidecarQueryRunner athena;
    @Inject
    GlueService glue;

    private String duckDb;
    private String database;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createWorkGroup() {
        athena.createBucket("athena-duckdb-engine");
        duckDb = athena.createWorkGroup("DuckDB");
        database = "duckdb_engine_" + System.nanoTime();
        RequestScopes.runAs(ACCOUNT, REGION, () -> glue.createDatabase(new Database(database)));
    }

    @AfterEach
    void deleteWorkGroup() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            glue.getTables(database).forEach(table -> glue.deleteTable(database, table.getName()));
            glue.deleteDatabase(database);
        });
        athena.deleteWorkGroup(duckDb);
        athena.deleteBucket();
    }

    @Test
    void theSameQueryAnswersAsEachEngineDoes() {
        String sql = "SELECT date_diff('day', TIMESTAMP '2026-12-01 23:00:00', TIMESTAMP '2026-12-02 01:00:00') AS d, "
                + "TIMESTAMP '2026-12-02 10:00:00' AS ts, 1 + 1";

        ResultSet trino = run("primary", sql);
        ResultSet duck = run(duckDb, sql);

        assertEquals(List.of(List.of("d", "ts", "_col2"), List.of("0", "2026-12-02 10:00:00.000", "2")),
                values(trino));
        assertEquals(List.of("bigint", "timestamp", "integer"), types(trino));
        assertEquals(List.of(List.of("d", "ts", "(1 + 1)"), List.of("1", "2026-12-02 10:00:00", "2")), values(duck));
        assertEquals(List.of("BIGINT", "TIMESTAMP", "INTEGER"), types(duck));
    }

    @Test
    void regexpReplaceIsTrinosOnEngineVersion3AndDuckDbsOwnInADuckDbWorkGroup() {
        String sql = "SELECT regexp_replace('1a 2b 14m', '(\\d+)([ab]) ', '3c$2 ') AS v";

        assertEquals(List.of("3ca 3cb 14m"), values(run("primary", sql)).get(1));
        assertEquals(List.of("14m"), values(run("primary", "SELECT regexp_replace('1a 2b 14m', '\\d+[ab] ') AS v")).get(1));
        assertEquals(List.of("3c$2 2b 14m"), values(run(duckDb, sql)).get(1));
        assertEquals(List.of("3ca 3cb 14m"), values(run(duckDb,
                "SELECT regexp_replace('1a 2b 14m', '(\\d+)([ab]) ', '3c\\2 ', 'g') AS v")).get(1));
    }

    @Test
    void aTimestampIsReadInUtc() {
        assertEquals(List.of("2026-12-02 01:00:00+00"), values(run(duckDb,
                "SELECT TIMESTAMP '2026-12-02 10:00:00' AT TIME ZONE 'Asia/Tokyo' AS tokyo")).get(1));
    }

    @Test
    void aStatementOnlyDuckDbSqlHasReturnsItsRows() {
        assertEquals(List.of(List.of("a"), List.of("1"), List.of("2")),
                values(run(duckDb, "FROM (VALUES (1), (2)) AS t (a) ORDER BY a -- all")));
        assertEquals(List.of(List.of("a"), List.of("1"), List.of("2")),
                values(run(duckDb, "(SELECT 1 AS a) UNION ALL (SELECT 2) ORDER BY a")));

        assertEquals(List.of(List.of("name", "value"), List.of("a", "1"), List.of("b", "2")),
                values(run(duckDb, "UNPIVOT (SELECT 1 AS a, 2 AS b) ON a, b")));
        assertEquals(List.of(List.of("x"), List.of("1")),
                values(run(duckDb, "PIVOT (SELECT 1 AS a, 'x' AS b) ON b IN ('x') USING sum(a)")));

        ResultSet summary = run(duckDb, "SUMMARIZE SELECT 1 AS a");
        assertEquals(List.of("column_name", "column_type", "min", "max"), values(summary).getFirst().subList(0, 4));
        assertEquals(List.of("a", "INTEGER", "1", "1"), values(summary).get(1).subList(0, 4));
        assertEquals(List.of("VARCHAR", "VARCHAR"), types(summary).subList(0, 2));
    }

    /** DuckDB runs a {@code PIVOT} that names no values as two statements, which Athena refuses too. */
    @Test
    void aPivotWithoutItsValuesFails() {
        QueryExecution execution = athena.executeIn(duckDb, "PIVOT (SELECT 1 AS a, 'x' AS b) ON b USING sum(a)", null);

        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState());
    }

    @Test
    void aFunctionOnlyTrinoHasFails() {
        QueryExecution execution = athena.executeIn(duckDb, "SELECT json_extract_scalar('{\"a\": 1}', '$.a')", null);

        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState());
        assertTrue(execution.getStatus().getStateChangeReason().contains("json_extract_scalar"),
                execution.getStatus().getStateChangeReason());
    }

    @Test
    void aTableIsWrittenAndReadInDuckDbSql() {
        run(duckDb, "CREATE TABLE days AS SELECT 1 AS id, "
                + "date_diff('day', TIMESTAMP '2026-12-01 23:00:00', TIMESTAMP '2026-12-02 01:00:00') AS d");

        assertEquals(List.of("id int", "d bigint"), RequestScopes.callAs(ACCOUNT, REGION,
                () -> glue.getTable(database, "days").getStorageDescriptor().getColumns().stream()
                        .map(AthenaDuckDbEngineSidecarIntegrationTest::declared).toList()));
        ResultSet rows = run(duckDb, "FROM days SELECT d, id");
        assertEquals(List.of(List.of("d", "id"), List.of("1", "1")), values(rows));
        assertEquals(List.of("BIGINT", "INTEGER"), types(rows));

        run(duckDb, "CREATE TABLE copied AS FROM days");
        assertEquals(List.of(List.of("id", "d"), List.of("1", "1")), values(run(duckDb, "TABLE copied")));
    }

    /** Athena refuses the query whatever the table's keys are and whatever it filters. */
    @Test
    void aTableWithPartitionProjectionIsNotRead() {
        Table events = new Table();
        events.setName("events");
        StorageDescriptor storage = new StorageDescriptor();
        storage.setLocation("s3://athena-duckdb-engine/events/");
        storage.setColumns(List.of(new Column("id", "int")));
        events.setStorageDescriptor(storage);
        events.setPartitionKeys(List.of(new Column("tenant", "string")));
        events.setParameters(Map.of("projection.enabled", "true", "projection.tenant.type", "injected"));
        RequestScopes.runAs(ACCOUNT, REGION, () -> glue.createTable(database, events));

        String error = "Glue table '" + database + ".events' uses Athena partition projection (projection.enabled), "
                + "which is not supported yet: ";
        for (String sql : List.of("SELECT id FROM events", "SELECT id FROM events WHERE tenant = 'abc'",
                "SELECT count(*) FROM events", "FROM events SELECT id WHERE tenant IS NULL", "TABLE events",
                "SUMMARIZE events", "PIVOT events ON tenant IN ('abc') USING sum(id)", "UNPIVOT events ON id",
                "SELECT 1 WHERE EXISTS (FROM events)", "CREATE TABLE copied AS SELECT id FROM events")) {
            assertRefused(error, sql, database);
        }
        assertRefused(error, "SELECT id FROM " + database + ".events", "default");

        assertEquals(List.of(List.of("id"), List.of("1")),
                values(run(duckDb, "WITH events AS (SELECT 1 AS id) SELECT id FROM events")));
        assertEquals(List.of(List.of("FROM events"), List.of("TABLE events")),
                values(run(duckDb, "SELECT $$TABLE events$$ AS \"FROM events\"")));
    }

    private void assertRefused(String error, String sql, String contextDatabase) {
        QueryExecutionContext context = new QueryExecutionContext();
        context.setDatabase(contextDatabase);
        QueryExecution execution = athena.executeIn(duckDb, sql, context);
        assertEquals(QueryExecutionState.FAILED, execution.getStatus().getState(), sql);
        assertTrue(execution.getStatus().getStateChangeReason().contains(error),
                sql + ": " + execution.getStatus().getStateChangeReason());
    }

    private ResultSet run(String workGroup, String sql) {
        QueryExecutionContext context = new QueryExecutionContext();
        context.setDatabase(database);
        QueryExecution execution = athena.executeIn(workGroup, sql, context);
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        return athena.results(execution);
    }

    private static String declared(Column column) {
        return column.getName() + " " + column.getType();
    }
}
