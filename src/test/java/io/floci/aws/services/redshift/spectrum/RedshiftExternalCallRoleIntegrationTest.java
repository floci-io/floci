package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The role of a Lambda UDF or a Redshift ML model is checked as COPY checks one: the first role of the chain attached
 * to the cluster and trusting Redshift, each role allowed to assume the next, and the last one allowed the permission
 * the vendored sources give the role of the command creating it, {@code CREATE EXTERNAL FUNCTION} or
 * {@code CREATE MODEL}, on the function or the endpoint. The function and endpoint do not exist, so an authorized call
 * gets as far as Lambda or SageMaker and fails there with {@code XX000}, where a refused one fails with {@code 42501}.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftExternalCallRoleIntegrationTest {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "000000000973";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    LambdaUdfInvoker invoker;

    @Inject
    RedshiftMlInvoker mlInvoker;

    @Test
    void aChainEndingInAnotherAccountMayInvokeWhatItsLastRoleMay() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String functionName = "missing-" + suffix;
        String functionArn = "arn:aws:lambda:" + REGION + ":" + OTHER_ACCOUNT + ":function:" + functionName;
        String lastName = "udf-last-" + suffix;
        String lastArn = "arn:aws:iam::" + OTHER_ACCOUNT + ":role/" + lastName;
        String first = redshiftRole("udf-first-" + suffix, "sts:AssumeRole", lastArn);
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), OTHER_ACCOUNT, "/", lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":[\"" + first + "\"]}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "lambda:InvokeFunction", functionArn)));
        SpectrumSession session = session(first);

        SpectrumSqlException reachedByArn = udfFailure(session, first + "," + lastArn, functionArn);
        assertThat(reachedByArn.getMessage(), reachedByArn.sqlState(), equalTo("XX000"));

        SpectrumSqlException reachedByBareName = udfFailure(session, first + "," + lastArn, functionName);
        assertThat(reachedByBareName.getMessage(), reachedByBareName.sqlState(), equalTo("XX000"));

        assertRefused("lambda:InvokeFunction", udfFailure(session, first + "," + lastArn, functionName + "-other"));
        assertRefused("lambda:InvokeFunction", udfFailure(session, first + "," + lastArn, functionArn + "-other"));
    }

    @Test
    void aRoleThatMayNotAssumeTheNextRefusesTheChain() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String functionArn = "arn:aws:lambda:" + REGION + ":" + OTHER_ACCOUNT + ":function:missing-" + suffix;
        String lastName = "udf-last-" + suffix;
        String lastArn = "arn:aws:iam::" + OTHER_ACCOUNT + ":role/" + lastName;
        String first = redshiftRole("udf-first-" + suffix, "sts:AssumeRole", lastArn + "-other");
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), OTHER_ACCOUNT, "/", lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":[\"" + first + "\"]}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "lambda:InvokeFunction", functionArn)));

        assertRefused("could not be assumed by '" + first + "'",
                udfFailure(session(first), first + "," + lastArn, functionArn));
    }

    @Test
    void aRoleTheClusterDoesNotHaveIsRefused() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String functionArn = "arn:aws:lambda:" + REGION + ":" + CLUSTER_ACCOUNT + ":function:missing-" + suffix;
        String role = redshiftRole("udf-" + suffix, "lambda:InvokeFunction", functionArn);

        assertRefused("not associated", udfFailure(session(), role, functionArn));
        SpectrumSqlException reached = udfFailure(session(role), role, functionArn);
        assertThat(reached.getMessage(), reached.sqlState(), equalTo("XX000"));
    }

    @Test
    void aModelsRoleMayPredictWithTheEndpointItMayInvoke() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String endpointName = "missing-" + suffix;
        String endpointArn = "arn:aws:sagemaker:" + REGION + ":" + CLUSTER_ACCOUNT + ":endpoint/" + endpointName;
        String role = redshiftRole("ml-" + suffix, "sagemaker:InvokeEndpoint", endpointArn);

        SpectrumSqlException reached = mlFailure(session(role), role, endpointName);
        assertThat(reached.getMessage(), reached.sqlState(), equalTo("XX000"));

        assertRefused("sagemaker:InvokeEndpoint", mlFailure(session(role), role, endpointName + "-other"));
        assertRefused("not associated", mlFailure(session(), role, endpointName));
    }

    private String redshiftRole(String name, String action, String resource) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CLUSTER_ACCOUNT, "/", name,
                EnforcementFixtures.serviceTrust("redshift.amazonaws.com"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", action, resource)));
    }

    /** A session of a cluster with {@code associated} attached to it. */
    private static SpectrumSession session(String... associated) {
        return new SpectrumSession(CLUSTER_ACCOUNT, CLUSTER_ACCOUNT + ":cluster-1", "dev", List.of(associated),
                false);
    }

    private static void assertRefused(String message, SpectrumSqlException refused) {
        assertThat(refused.getMessage(), refused.sqlState(), equalTo("42501"));
        assertThat(refused.getMessage(), containsString(message));
    }

    private SpectrumSqlException udfFailure(SpectrumSession session, String iamRole, String functionArn) {
        ExternalFunctionBinding function = new ExternalFunctionBinding(CLUSTER_ACCOUNT, session.clusterKey(), "dev",
                "public", "f", List.of("integer"), "integer", "STABLE", functionArn, iamRole, 0, 10, 1024);
        return assertThrows(SpectrumSqlException.class, () -> RequestScopes.runAs(CLUSTER_ACCOUNT,
                () -> {
                    invoker.invoke(function, session, REGION, "u", 1, List.of(List.of("1")));
                }));
    }

    private SpectrumSqlException mlFailure(SpectrumSession session, String iamRole, String endpointName) {
        ModelBinding model = new ModelBinding(CLUSTER_ACCOUNT, session.clusterKey(), "dev", "public", "m", "predict",
                List.of("integer"), "integer", endpointName, null, iamRole, Integer.MAX_VALUE, "awsuser",
                "2026-12-29T00:00:00Z");
        return assertThrows(SpectrumSqlException.class, () -> RequestScopes.runAs(CLUSTER_ACCOUNT,
                () -> {
                    mlInvoker.invoke(model, session, REGION, List.of(List.of("1")));
                }));
    }
}
