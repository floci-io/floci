package io.floci.aws.services.athena;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultConfiguration;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * A NULL and an empty string in one row, run through the real floci-duck sidecar and read back with
 * {@code GetQueryResults}. Athena (engine v3) returns the NULL as a datum without a value and the empty string as
 * {@code {"VarCharValue": ""}}; floci tells them apart by how the sidecar's result CSV quotes them.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaNullDatumSidecarIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    StorageFactory storageFactory;

    @Inject
    FlociDuckClient duck;

    @Inject
    GlueService glue;

    @Inject
    S3Service s3;

    @Inject
    Vertx vertx;

    @Inject
    GlueViewDdlBuilder ddlBuilder;

    @Inject
    RegionResolver regionResolver;

    @Inject
    AthenaIcebergStatements icebergStatements;

    @Inject
    ObjectMapper mapper;

    private AthenaService athena;
    private String bucket;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createBucket() {
        athena = new AthenaService(storageFactory, duck, glue, s3, AthenaTestConfigs.realQueries(), vertx, ddlBuilder,
                regionResolver, icebergStatements, mock(IamEnforcementFilter.class));
        bucket = "athena-null-" + System.nanoTime();
        s3.createBucket(bucket, REGION);
    }

    @AfterEach
    void deleteBucket() {
        TableLocation.of("s3://" + bucket + "/").forEachObject(s3, object -> s3.deleteObject(bucket, object.getKey()));
        s3.deleteBucket(bucket);
    }

    @Test
    void aNullIsADatumWithoutAValueAndAnEmptyStringIsEmpty() {
        ResultSet results = results("SELECT CAST(NULL AS VARCHAR) AS n, '' AS e, CAST(NULL AS INTEGER) AS i, 'x' AS s");

        assertEquals(List.of(List.of("n", "e", "i", "s"), Arrays.asList(null, "", null, "x")), values(results));
        assertEquals("[{},{\"VarCharValue\":\"\"},{},{\"VarCharValue\":\"x\"}]",
                mapper.writeValueAsString(results.getRows().get(1).getData()));
    }

    /** A one-column row holding a NULL is an empty line of the result CSV. */
    @Test
    void aNullInTheOnlyColumnIsADatumWithoutAValue() {
        ResultSet results = results(
                "SELECT n FROM (VALUES (1, CAST(NULL AS VARCHAR)), (2, '')) AS t (id, n) ORDER BY id");

        assertEquals(List.of(List.of("n"), Arrays.asList((String) null), List.of("")), values(results));
    }

    private ResultSet results(String sql) {
        String id = RequestScopes.callAs(ACCOUNT, REGION, () -> athena.startQueryExecution(sql, "primary", null,
                new ResultConfiguration("s3://" + bucket + "/results/"), List.of()));
        QueryExecution execution = await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100))
                .until(() -> RequestScopes.callAs(ACCOUNT, REGION, () -> athena.getQueryExecution(REGION, id)),
                        found -> found.getStatus().getState() != QueryExecutionState.RUNNING
                                && found.getStatus().getState() != QueryExecutionState.QUEUED);
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        return RequestScopes.callAs(ACCOUNT, REGION, () -> athena.getQueryResults(REGION, id));
    }

    private static List<List<String>> values(ResultSet results) {
        return results.getRows().stream()
                .map(row -> row.getData().stream().map(ResultSet.Datum::getVarCharValue).toList())
                .toList();
    }
}
