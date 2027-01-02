package io.floci.aws.services.athena;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.CreateWorkGroupConfigurationRequest;
import io.floci.aws.services.athena.model.CreateWorkGroupRequest;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultConfiguration;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.athena.model.WorkGroupEngineVersionRequest;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.s3.S3Service;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * An {@link AthenaService} that runs its queries on the real floci-duck sidecar, for the Athena sidecar tests that
 * go through {@code StartQueryExecution} end to end. Each test creates the results bucket with
 * {@link #createBucket(String)} and deletes it with {@link #deleteBucket()}.
 */
@Dependent
class AthenaSidecarQueryRunner {

    static final String ACCOUNT = "000000000000";
    static final String REGION = "us-east-1";

    private final S3Service s3;
    private final AthenaService athena;
    private String bucket;

    @Inject
    AthenaSidecarQueryRunner(StorageFactory storageFactory, FlociDuckClient duck, GlueService glue, S3Service s3,
                             Vertx vertx, GlueViewDdlBuilder ddlBuilder, RegionResolver regionResolver,
                             AthenaIcebergStatements icebergStatements) {
        this.s3 = s3;
        this.athena = new AthenaService(storageFactory, duck, glue, s3, AthenaTestConfigs.realQueries(), vertx,
                ddlBuilder, regionResolver, icebergStatements, mock(IamEnforcementFilter.class),
                mock(AthenaPreparedStatements.class));
    }

    /** Creates a bucket named {@code prefix} and a unique suffix, where queries write their results. */
    String createBucket(String prefix) {
        bucket = prefix + "-" + System.nanoTime();
        s3.createBucket(bucket, REGION);
        return bucket;
    }

    /** Deletes every object in the bucket, then the bucket. */
    void deleteBucket() {
        TableLocation.of("s3://" + bucket + "/").forEachObject(s3, object -> s3.deleteObject(bucket, object.getKey()));
        s3.deleteBucket(bucket);
    }

    /** Starts {@code sql} in {@code context} and waits for it to leave the queue and finish running. */
    QueryExecution execute(String sql, QueryExecutionContext context) {
        return execute(sql, context, List.of());
    }

    QueryExecution execute(String sql, QueryExecutionContext context, List<String> parameters) {
        return execute(REGION, sql, context, parameters);
    }

    /** As {@link #execute(String, QueryExecutionContext, List)}, for a caller in {@code region}. */
    QueryExecution execute(String region, String sql, QueryExecutionContext context, List<String> parameters) {
        return execute(region, "primary", sql, context, parameters);
    }

    /** As {@link #execute(String, QueryExecutionContext)}, in {@code workGroup}. */
    QueryExecution executeIn(String workGroup, String sql, QueryExecutionContext context) {
        return execute(REGION, workGroup, sql, context, List.of());
    }

    static WorkGroupEngineVersionRequest engineVersion(String selected) {
        WorkGroupEngineVersionRequest engineVersion = new WorkGroupEngineVersionRequest();
        engineVersion.setSelectedEngineVersion(selected);
        return engineVersion;
    }

    /** The request for a work group that selects {@code engineVersion}. */
    static CreateWorkGroupRequest workGroupRequest(String name, String engineVersion) {
        CreateWorkGroupConfigurationRequest configuration = new CreateWorkGroupConfigurationRequest();
        configuration.setEngineVersion(engineVersion(engineVersion));
        CreateWorkGroupRequest request = new CreateWorkGroupRequest();
        request.setName(name);
        request.setConfiguration(configuration);
        return request;
    }

    /** Creates a work group that selects {@code engineVersion} and has a unique name, which it returns. */
    String createWorkGroup(String engineVersion) {
        CreateWorkGroupRequest request = workGroupRequest("engine-" + System.nanoTime(), engineVersion);
        RequestScopes.runAs(ACCOUNT, REGION, () -> athena.createWorkGroup(request, REGION));
        return request.getName();
    }

    void deleteWorkGroup(String name) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> athena.removeWorkGroup(name, REGION));
    }

    private QueryExecution execute(String region, String workGroup, String sql, QueryExecutionContext context,
                                   List<String> parameters) {
        String id = RequestScopes.callAs(ACCOUNT, region, () -> athena.startQueryExecution(sql, workGroup, context,
                new ResultConfiguration("s3://" + bucket + "/results/"), parameters));
        return await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100))
                .until(() -> RequestScopes.callAs(ACCOUNT, region, () -> athena.getQueryExecution(region, id)),
                        found -> found.getStatus().getState() != QueryExecutionState.RUNNING
                                && found.getStatus().getState() != QueryExecutionState.QUEUED);
    }

    /** The first page of the results of {@code sql}, which has to succeed. */
    ResultSet results(String sql) {
        QueryExecution execution = execute(sql, null);
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        return results(execution);
    }

    /** The first page of {@code execution}'s results, as {@code GetQueryResults} returns it. */
    ResultSet results(QueryExecution execution) {
        return results(REGION, execution);
    }

    ResultSet results(String region, QueryExecution execution) {
        return RequestScopes.callAs(ACCOUNT, region,
                () -> athena.getQueryResults(region, execution.getQueryExecutionId()));
    }
}
