package io.floci.aws.services.athena;

import io.floci.aws.services.athena.TrinoSqlCompatibility.CastPath;
import io.floci.aws.services.athena.TrinoSqlCompatibility.Translation;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Trino's cast types, run on the real floci-duck sidecar, with how {@link TrinoSqlCompatibility} wrote each. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaCastTypesSidecarIntegrationTest {

    @Inject
    FlociDuckClient duck;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @Test
    void castsToNestedTypesRun() {
        assertRow(CastPath.TREE, Map.of("a", "[1, 2]", "m", "MAP(VARCHAR, BIGINT[])", "r", "x"),
                "SELECT CAST(CAST(json_parse('[1, 2]') AS ARRAY<BIGINT>) AS VARCHAR) AS a, "
                        + "typeof(CAST(NULL AS MAP<VARCHAR, ARRAY(BIGINT)>)) AS m, "
                        + "CAST(ROW(1, 'x') AS ROW(n BIGINT, \"b c\" VARCHAR)).\"b c\" AS r");
    }

    @Test
    void aCastToAnArrayWithASizeHoldsTheValueToIt() {
        String query = "SELECT typeof(CAST(ARRAY[1, 2] AS INTEGER ARRAY[2])) AS fits, "
                + "CAST(TRY_CAST(ARRAY[1, 2] AS INTEGER ARRAY[1]) IS NULL AS VARCHAR) AS refused";
        Map<String, Object> row = Map.of("fits", "INTEGER[2]", "refused", "true");

        assertRow(CastPath.TREE, row, query);
        assertRow(CastPath.UNREADABLE, row, query + " WHERE 1::INT = 1");
    }

    @Test
    void aDeepOrLongStatementRunsFromItsTree() {
        assertRow(CastPath.TREE, Map.of("v", "1"),
                "SELECT " + "(".repeat(400) + "CAST(1 AS VARCHAR)" + ")".repeat(400) + " AS v");
        assertRow(CastPath.TREE, Map.of("v", "1"), "SELECT CAST(1 AS VARCHAR) AS v WHERE "
                + String.join(" OR ", Collections.nCopies(1000, "1 = 1")));
    }

    @Test
    void aStatementPastTheNestingLimitRunsAsOneWithinIt() {
        int limit = TrinoStatementParser.MAX_NESTING;
        assertRow(CastPath.TREE, Map.of("v", "[1]"), nested(limit));
        assertRow(CastPath.TOO_DEEP, Map.of("v", "[1]"), nested(limit + 1));
    }

    /** A query whose brackets nest {@code depth} deep, those of the subquery, the cast and the array included. */
    private static String nested(int depth) {
        String open = "(".repeat(depth - 3);
        String close = ")".repeat(depth - 3);
        return "SELECT CAST(x AS VARCHAR) AS v FROM (SELECT " + open + "CAST(ARRAY[1] AS ARRAY<BIGINT>)" + close + " AS x)";
    }

    @Test
    void aStatementTrinoDoesNotReadRuns() {
        assertRow(CastPath.UNREADABLE, Map.of("v", "[1]", "w", "2"),
                "SELECT CAST(CAST(ARRAY[1] AS ARRAY<BIGINT>) AS VARCHAR) AS v, 2::VARCHAR AS w");
    }

    private void assertRow(CastPath path, Map<String, Object> row, String trinoSql) {
        Translation translation = TrinoSqlCompatibility.translation(trinoSql);

        assertEquals(path, translation.castPath());
        assertEquals(row, duck.query(translation.sql(), TrinoSqlCompatibility.FUNCTION_MACROS).getFirst());
    }
}
