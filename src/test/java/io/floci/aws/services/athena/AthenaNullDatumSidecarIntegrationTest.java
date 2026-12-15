package io.floci.aws.services.athena;

import io.floci.aws.services.athena.model.QueryExecution;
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
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;

import static io.floci.aws.services.athena.AthenaResultSets.values;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A NULL and an empty string in one row, run through the real floci-duck sidecar and read back with
 * {@code GetQueryResults}. Athena (engine v3) returns the NULL as a datum without a value and the empty string as
 * {@code {"VarCharValue": ""}}; floci tells them apart by how the sidecar's result CSV quotes them. A value holding a
 * line break, which the CSV quotes too, comes back whole, in one row.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaNullDatumSidecarIntegrationTest {

    @Inject
    AthenaSidecarQueryRunner athena;

    @Inject
    ObjectMapper mapper;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createBucket() {
        athena.createBucket("athena-null");
    }

    @AfterEach
    void deleteBucket() {
        athena.deleteBucket();
    }

    @Test
    void aNullIsADatumWithoutAValueAndAnEmptyStringIsEmpty() {
        ResultSet results = results("SELECT CAST(NULL AS VARCHAR) AS n, '' AS e, CAST(NULL AS INTEGER) AS i, 'x' AS s");

        assertEquals(List.of(List.of("n", "e", "i", "s"), Arrays.asList(null, "", null, "x")), values(results));
        assertEquals("[{},{\"VarCharValue\":\"\"},{},{\"VarCharValue\":\"x\"}]",
                mapper.writeValueAsString(results.getRows().get(1).getData()));
    }

    /** A one-column row holding a NULL is an empty line of the result CSV, the last one included. */
    @Test
    void aNullInTheOnlyColumnIsADatumWithoutAValue() {
        ResultSet results = results("SELECT n FROM (VALUES (1, CAST(NULL AS VARCHAR)), (2, ''),"
                + " (3, CAST(NULL AS VARCHAR))) AS t (id, n) ORDER BY id");

        List<String> nullRow = Arrays.asList((String) null);
        assertEquals(List.of(List.of("n"), nullRow, List.of(""), nullRow), values(results));
    }

    @Test
    void aValueHoldingALineBreakStaysInOneRow() {
        assertEquals(List.of(List.of("t", "i"), List.of("a\nb", "1")),
                values(results("SELECT 'a' || chr(10) || 'b' AS t, 1 AS i")));
    }

    private ResultSet results(String sql) {
        QueryExecution execution = athena.execute(sql, null);
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        return athena.results(execution);
    }
}
