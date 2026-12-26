package io.floci.aws.services.athena;

import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Athena names a column a query leaves unnamed {@code _col} and its position, in the result file's header, which
 * {@code GetQueryResults} returns as the first row, and in the result's metadata.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaColumnNamesSidecarIntegrationTest {

    @Inject
    AthenaSidecarQueryRunner athena;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createBucket() {
        athena.createBucket("athena-column-names");
    }

    @AfterEach
    void deleteBucket() {
        athena.deleteBucket();
    }

    @Test
    void unnamedColumnsAreNamedByTheirPosition() {
        String table = "(VALUES (1, 'a'), (2, 'b')) AS t (id, name)";

        assertResult(List.of("_col0"), List.of("2"), "SELECT count(*) FROM " + table);
        assertResult(List.of("name", "_col1", "n"), List.of("b", "2", "1"),
                "SELECT name, max(id), count(*) AS n FROM " + table + " GROUP BY name ORDER BY max(id) DESC LIMIT 1");
        assertResult(List.of("id", "name", "_col2"), List.of("1", "a", "A"),
                "SELECT *, upper(name) FROM " + table + " ORDER BY id LIMIT 1");
        assertResult(List.of("_col0"), List.of("2"), "SELECT * FROM (SELECT count(*) FROM " + table + ")");
        assertResult(List.of("_col0"), List.of("2026-01-02"), "SELECT CAST('2026-01-02' AS date)");
        assertResult(List.of("id", "name", "_col2"), List.of("1", "a", "[1]"),
                "SELECT *, CAST(CAST(ARRAY[id] AS ARRAY<BIGINT>) AS VARCHAR) FROM " + table + " ORDER BY id LIMIT 1");
        assertResult(List.of("_col0"), List.of("1"), "SELECT 1 UNION ALL SELECT 2 ORDER BY 1 LIMIT 1");
        assertResult(List.of("_col0"), List.of("1"), "SELECT row_number() OVER w WINDOW w AS ()");
    }

    @Test
    void theColumnsOfAQueryAthenaNamesFromOutsideKeepTheirRowsOrder() {
        String table = "(VALUES (1, 'a'), (3, 'c'), (2, 'b')) AS t (_col0, name)";

        assertResult(List.of("_col0", "_col1"), List.of("1", "1"),
                "WITH c AS (SELECT 1) SELECT a.*, b.* FROM c a CROSS JOIN c b");
        assertResult(List.of("_col0"), List.of("-3"), "SELECT -_col0 FROM " + table + " ORDER BY _col0 DESC");
        assertResult(List.of("_col0", "name", "_col2"), List.of("3", "c", "C"),
                "SELECT *, upper(name) FROM " + table + " ORDER BY t._col0 DESC -- newest first");
        assertResult(List.of("_col0"), List.of("_col0"), "SELECT '_col0'");
        assertResult(List.of("id", "_col1", "_col2"), List.of("1", "5", "6"),
                "SELECT * FROM (SELECT 1 AS id, 5) a NATURAL JOIN (SELECT 1 AS id, 6) b");
    }

    private void assertResult(List<String> names, List<String> firstRow, String sql) {
        QueryExecution execution = athena.execute(sql, new QueryExecutionContext());
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        ResultSet results = athena.results(execution);
        assertEquals(names, results.getMetadata().getColumnInfo().stream()
                .map(ResultSet.ColumnInfo::getName).toList(), sql);
        assertEquals(names, values(results.getRows().getFirst()), sql);
        assertEquals(firstRow, values(results.getRows().get(1)), sql);
    }

    private static List<String> values(ResultSet.Row row) {
        return row.getData().stream().map(ResultSet.Datum::getVarCharValue).toList();
    }
}
